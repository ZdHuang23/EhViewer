package com.hippo.ehviewer.ads

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.hippo.unifile.UniFile
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

object DownloadStorage {
    data class Usage(val bytes: Long, val unknown: Int)

    private const val MAX_CONCURRENCY = 8

    suspend fun measure(root: UniFile, context: Context? = null): Usage = withContext(Dispatchers.IO) {
        val uri = root.uri
        val localFile = if (uri.scheme == "file") uri.path?.let { File(it) }?.takeIf { it.exists() } else null
        if (localFile != null) {
            return@withContext measureLocalFile(localFile)
        }
        if (context != null && runCatching { DocumentsContract.isTreeUri(uri) }.getOrDefault(false)) {
            return@withContext measureSafTree(context, uri)
        }
        measureUniFileParallel(root)
    }

    private suspend fun measureLocalFile(root: File): Usage = coroutineScope {
        val bytes = AtomicLong(0L)
        val unknown = AtomicInteger(0)
        val semaphore = Semaphore(MAX_CONCURRENCY)

        suspend fun walk(dir: File) {
            currentCoroutineContext().ensureActive()
            val children = semaphore.withPermit {
                withContext(Dispatchers.IO) { dir.listFiles() }
            }
            if (children == null) {
                unknown.incrementAndGet()
                return
            }
            val subDirs = ArrayList<File>()
            for (child in children) {
                if (child.isDirectory) {
                    subDirs.add(child)
                } else {
                    val len = child.length()
                    if (len < 0L) unknown.incrementAndGet() else bytes.addAndGet(len)
                }
            }
            subDirs.map { sub -> async(Dispatchers.IO) { walk(sub) } }.awaitAll()
        }

        if (root.isDirectory) {
            walk(root)
        } else {
            val len = root.length()
            if (len < 0L) unknown.incrementAndGet() else bytes.addAndGet(len)
        }
        Usage(bytes.get(), unknown.get())
    }

    private suspend fun measureSafTree(context: Context, treeUri: Uri): Usage = coroutineScope {
        val bytes = AtomicLong(0L)
        val unknown = AtomicInteger(0)
        val semaphore = Semaphore(MAX_CONCURRENCY)
        val resolver = context.contentResolver
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val rootDocId = if (DocumentsContract.isDocumentUri(context, treeUri)) {
            DocumentsContract.getDocumentId(treeUri)
        } else {
            DocumentsContract.getTreeDocumentId(treeUri)
        }

        suspend fun walkDoc(docId: String) {
            currentCoroutineContext().ensureActive()
            val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            val subDocIds = ArrayList<String>()
            val ok = semaphore.withPermit {
                runCatching {
                    resolver.query(childUri, projection, null, null, null)?.use { cursor ->
                        while (cursor.moveToNext()) {
                            val id = cursor.getString(0) ?: continue
                            val mime = cursor.getString(1)
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                                subDocIds.add(id)
                            } else {
                                val size = if (cursor.isNull(2)) -1L else cursor.getLong(2)
                                if (size < 0L) unknown.incrementAndGet() else bytes.addAndGet(size)
                            }
                        }
                        true
                    } ?: false
                }.getOrDefault(false)
            }
            if (!ok) {
                unknown.incrementAndGet()
                return
            }
            subDocIds.map { subId -> async(Dispatchers.IO) { walkDoc(subId) } }.awaitAll()
        }

        walkDoc(rootDocId)
        Usage(bytes.get(), unknown.get())
    }

    private suspend fun measureUniFileParallel(root: UniFile): Usage = coroutineScope {
        val bytes = AtomicLong(0L)
        val unknown = AtomicInteger(0)
        val semaphore = Semaphore(MAX_CONCURRENCY)

        suspend fun walk(file: UniFile) {
            currentCoroutineContext().ensureActive()
            try {
                if (file.isDirectory) {
                    val files = semaphore.withPermit { file.listFiles() }
                    if (files == null) {
                        unknown.incrementAndGet()
                    } else {
                        val subDirs = ArrayList<UniFile>()
                        for (child in files) {
                            if (child.isDirectory) {
                                subDirs.add(child)
                            } else {
                                val size = child.length()
                                if (size < 0) unknown.incrementAndGet() else bytes.addAndGet(size)
                            }
                        }
                        subDirs.map { sub -> async(Dispatchers.IO) { walk(sub) } }.awaitAll()
                    }
                } else {
                    val size = file.length()
                    if (size < 0) unknown.incrementAndGet() else bytes.addAndGet(size)
                }
            } catch (_: SecurityException) {
                unknown.incrementAndGet()
            }
        }

        walk(root)
        Usage(bytes.get(), unknown.get())
    }
}
