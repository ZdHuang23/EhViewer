/*
 * Copyright 2016 Hippo Seven
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.hippo.ehviewer.gallery

import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.spider.SpiderQueen
import com.hippo.ehviewer.spider.SpiderQueen.Companion.obtainSpiderQueen
import com.hippo.ehviewer.spider.SpiderQueen.Companion.releaseSpiderQueen
import com.hippo.ehviewer.spider.SpiderQueen.OnSpiderListener
import com.hippo.ehviewer.translate.PageTranslationController
import com.hippo.ehviewer.translate.TranslationApiClient
import com.hippo.ehviewer.translate.TranslationDiskCache
import com.hippo.image.Image
import com.hippo.image.UniFileSource
import com.hippo.unifile.UniFile
import com.hippo.yorozuya.SimpleHandler
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class EhGalleryProvider(private val mGalleryInfo: GalleryInfo) :
    GalleryProvider2(),
    OnSpiderListener {
    private lateinit var mSpiderQueen: SpiderQueen
    private val providerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val translationController by lazy {
        PageTranslationController(
            galleryInfo = mGalleryInfo,
            cache = TranslationDiskCache.create(EhApplication.application),
            isAdPage = { isAd(it) },
            readOriginalBytes = { mSpiderQueen.readImageBytes(it) },
            onTranslatedReady = { index, file -> handleTranslatedReady(index, file) },
        )
    }

    @Volatile
    private var lastRequestedIndex = -1

    override fun start() {
        mSpiderQueen = obtainSpiderQueen(mGalleryInfo, SpiderQueen.MODE_READ)
        mSpiderQueen.addOnSpiderListener(this)
    }

    override fun stop() {
        super.stop()
        translationController.stop()
        providerScope.cancel()
        mSpiderQueen.removeOnSpiderListener(this)
        // Activity recreate may called, so wait 3000s
        SimpleHandler.getInstance().postDelayed(ReleaseTask(mSpiderQueen), 3000)
    }

    override val startPage
        get() = mSpiderQueen.startPage

    override fun getImageFilename(index: Int): String = String.format(
        Locale.US,
        "%d-%s-%08d",
        mGalleryInfo.gid,
        mGalleryInfo.token,
        index + 1,
    )

    override fun getImageFilenameWithExtension(index: Int): String {
        val extension = mSpiderQueen.getExtension(index)
        if (extension != null) {
            return String.format(
                Locale.US,
                "%d-%s-%08d.%s",
                mGalleryInfo.gid,
                mGalleryInfo.token,
                index + 1,
                extension,
            )
        }
        return String.format(
            Locale.US,
            "%d-%s-%08d",
            mGalleryInfo.gid,
            mGalleryInfo.token,
            index + 1,
        )
    }

    override fun save(index: Int, file: UniFile): Boolean = mSpiderQueen.save(index, file)

    override fun save(index: Int, dir: UniFile, filename: String): UniFile? = mSpiderQueen.save(index, dir, filename)

    override suspend fun downloadOriginal(index: Int, dir: UniFile, filename: String): UniFile? = mSpiderQueen.downloadOriginal(index, dir, filename)

    override fun putStartPage(page: Int) {
        mSpiderQueen.putStartPage(page)
    }

    override val size: Int
        get() = mSpiderQueen.size

    override fun onRequest(index: Int) {
        lastRequestedIndex = index
        notifyPageWait(index)
        mSpiderQueen.request(index)
    }

    override fun onForceRequest(index: Int) {
        lastRequestedIndex = index
        notifyPageWait(index)
        mSpiderQueen.forceRequest(index)
    }

    override suspend fun awaitReady(): Boolean = mSpiderQueen.awaitReady()

    override val isReady: Boolean
        get() = mSpiderQueen.isReady

    override fun onCancelRequest(index: Int) {
        translationController.cancel(index)
        mSpiderQueen.cancelRequest(index)
    }

    val canTranslate: Boolean
        get() = translationController.isConfigured
    val isShowingTranslated: Boolean
        get() = translationController.isShowingTranslated

    fun toggleTranslation(currentPage: Int): Boolean {
        val showing = translationController.toggleShowTranslated()
        val pageCount = if (mSpiderQueen.isReady) size else 0
        for (i in 0 until pageCount) {
            removeCache(i)
        }
        if (pageCount > 0) {
            val from = (currentPage - 2).coerceAtLeast(0)
            val to = (currentPage + 2).coerceAtMost(pageCount - 1)
            for (i in from..to) {
                notifyDataChanged(i)
            }
        }
        return showing
    }

    fun retranslatePage(index: Int) {
        translationController.retranslatePage(index)
    }

    suspend fun buildGalleryGlossary(currentPage: Int): TranslationApiClient.GlossaryBuildResult {
        val pageCount = if (mSpiderQueen.isReady) size else 0
        val result = translationController.buildGalleryGlossary(pageCount)
        if (result.ok) {
            for (i in 0 until pageCount) {
                removeCache(i)
            }
            if (pageCount > 0) {
                val from = (currentPage - 2).coerceAtLeast(0)
                val to = (currentPage + 2).coerceAtMost(pageCount - 1)
                for (i in from..to) {
                    notifyDataChanged(i)
                }
            }
        }
        return result
    }

    val adRecord get() = mSpiderQueen.adRecord
    val canScanAds get() = mSpiderQueen.canScanAds
    fun isAd(index: Int) = mSpiderQueen.isAd(index)
    suspend fun markAd(index: Int) = mSpiderQueen.markAd(index)
    suspend fun markAdComplete() = mSpiderQueen.markAdComplete()
    suspend fun scanAds(recheck: Boolean) = mSpiderQueen.scanAds(recheck)

    override fun onAdPageChanged(index: Int) {
        removeCache(index)
        notifyDataChanged(index)
    }

    override fun onGetPages(pages: Int) {}

    override fun onGet509(index: Int) {}

    override fun onPageDownload(
        index: Int,
        contentLength: Long,
        receivedSize: Long,
        bytesRead: Int,
    ) {
        if (contentLength > 0) {
            notifyPagePercent(index, receivedSize.toFloat() / contentLength)
        }
    }

    override fun onPageSuccess(index: Int, finished: Int, downloaded: Int, total: Int) {}

    override fun onPageFailure(
        index: Int,
        error: String?,
        finished: Int,
        downloaded: Int,
        total: Int,
    ) {
        notifyPageFailed(index, error)
    }

    override fun onFinish(finished: Int, downloaded: Int, total: Int) {}
    override fun onGetImageSuccess(index: Int, image: Image?) {
        val original = image ?: return
        if (!translationController.isShowingTranslated) {
            notifyPageSucceed(index, original)
            return
        }
        val cachedFile = translationController.onOriginalPageReady(
            index = index,
            isCurrent = index == lastRequestedIndex,
        )
        if (cachedFile == null) {
            notifyPageSucceed(index, original)
            return
        }
        providerScope.launch {
            var originalOwned = true
            try {
                val translated = decodeTranslatedFile(cachedFile)
                if (isActive && translationController.isShowingTranslated && translated != null) {
                    original.recycle()
                    originalOwned = false
                    removeCache(index)
                    notifyPageSucceed(index, translated)
                } else {
                    translated?.recycle()
                    if (isActive) {
                        originalOwned = false
                        notifyPageSucceed(index, original)
                    }
                }
            } finally {
                if (originalOwned) {
                    original.recycle()
                }
            }
        }
    }

    override fun onGetImageFailure(index: Int, error: String?) {
        notifyPageFailed(index, error)
    }

    override fun preloadPages(pages: List<Int>, pair: Pair<Int, Int>) {
        mSpiderQueen.preloadPages(pages, pair)
        if (translationController.isShowingTranslated) {
            val prefetchCount = Settings.translationPrefetchCount
            if (prefetchCount > 0) {
                translationController.prefetch(pages.take(prefetchCount))
            }
        }
    }

    private fun handleTranslatedReady(index: Int, file: File) {
        if (!translationController.isShowingTranslated) return
        providerScope.launch {
            val translated = decodeTranslatedFile(file) ?: return@launch
            if (!isActive || !translationController.isShowingTranslated) {
                translated.recycle()
                return@launch
            }
            removeCache(index)
            notifyPageSucceed(index, translated)
        }
    }

    private suspend fun decodeTranslatedFile(file: File): Image? {
        val uniFile = UniFile.fromFile(file) ?: return null
        val source = object : UniFileSource {
            override val source = uniFile
            override fun close() {}
        }
        return Image.decode(source)
    }

    private class ReleaseTask(private var mSpiderQueen: SpiderQueen?) : Runnable {
        override fun run() {
            mSpiderQueen?.let { releaseSpiderQueen(it, SpiderQueen.MODE_READ) }
            mSpiderQueen = null
        }
    }
}
