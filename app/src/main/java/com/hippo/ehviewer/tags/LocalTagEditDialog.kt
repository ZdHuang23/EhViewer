package com.hippo.ehviewer.tags

import android.content.Context
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.hippo.ehviewer.R
import com.hippo.ehviewer.dao.DownloadInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LocalTagEditDialog(
    private val context: Context,
    private val info: DownloadInfo,
    private val scope: CoroutineScope,
    private val onSaved: () -> Unit,
) {
    fun show() {
        val appCtx = context.applicationContext
        scope.launch {
            val existing = withContext(Dispatchers.IO) {
                GalleryTagDatabase.get(appCtx).tags().tagsFor(info.gid)
            }
            showWithTags(appCtx, existing)
        }
    }

    private fun showWithTags(appCtx: Context, initialTags: List<GalleryTag>) {
        val density = context.resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val tagEditor = TagChipEditorView(context).apply {
            setTags(initialTags.map { it.namespace to it.name })
        }
        root.addView(tagEditor)

        AlertDialog.Builder(context)
            .setTitle(R.string.local_edit_tags)
            .setView(root)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                tagEditor.commitPendingInput()
                val finalTags = tagEditor.getTags().map { (ns, name) ->
                    GalleryTag(info.gid, ns, name)
                }
                scope.launch {
                    withContext(Dispatchers.IO) {
                        val dao = GalleryTagDatabase.get(appCtx).tags()
                        dao.save(TagSync(info.gid, info.token, complete = true, status = "ready"), finalTags)
                        AuthorIndex.onTagsSaved(appCtx, info.gid, finalTags)
                    }
                    onSaved()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
