package com.hippo.ehviewer.tags

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhTagDatabase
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
        val tags = initialTags.toMutableList()
        val density = context.resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = TagAutoCompleteTextView(context).apply {
            hint = context.getString(R.string.local_edit_tags_hint)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isSingleLine = true
            setAdapter(TagSuggestionAdapter(context))
        }
        val addBtn = Button(context).apply {
            text = context.getString(R.string.search_tag_blocklist_add)
        }
        inputRow.addView(input)
        inputRow.addView(addBtn)
        root.addView(inputRow)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (260 * density).toInt(),
            )
        }
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        root.addView(scroll)

        fun parseTag(rawText: String): GalleryTag? {
            val cleaned = rawText.trim()
                .removePrefix("-")
                .removePrefix("~")
                .replace("\"", "")
                .removeSuffix("$")
                .trim()
            if (cleaned.isEmpty()) return null
            val colonIdx = cleaned.indexOf(':')
            val (ns, name) = if (colonIdx > 0) {
                val prefix = cleaned.substring(0, colonIdx).trim()
                val canonical = TagQuery.canonicalNamespace(prefix)
                canonical to cleaned.substring(colonIdx + 1).trim().lowercase()
            } else {
                "misc" to cleaned.lowercase()
            }
            if (name.isEmpty()) return null
            return GalleryTag(info.gid, ns, name)
        }

        fun formatTagLabel(tag: GalleryTag): String {
            val raw = "${tag.namespace}:${tag.name}"
            if (Settings.showTagTranslations && EhTagDatabase.isInitialized()) {
                val prefix = EhTagDatabase.namespaceToPrefix(tag.namespace)
                val trans = EhTagDatabase.getTranslation(prefix = prefix, tag = tag.name)
                if (!trans.isNullOrBlank()) {
                    return "$raw ($trans)"
                }
            }
            return raw
        }

        fun rebuildRows() {
            listContainer.removeAllViews()
            tags.forEachIndexed { idx, tag ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
                }
                val label = TextView(context).apply {
                    text = formatTagLabel(tag)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val del = TextView(context).apply {
                    text = "✕"
                    setPadding((12 * density).toInt(), (6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt())
                    setOnClickListener {
                        tags.removeAt(idx)
                        rebuildRows()
                    }
                }
                row.addView(label)
                row.addView(del)
                listContainer.addView(row)
            }
        }

        fun addFromInput() {
            val parsed = parseTag(input.text.toString()) ?: return
            if (tags.none { it.namespace == parsed.namespace && it.name == parsed.name }) {
                tags.add(parsed)
                rebuildRows()
            }
            input.setText("")
        }

        input.setOnItemClickListener { _, _, _, _ -> addFromInput() }
        addBtn.setOnClickListener { addFromInput() }
        rebuildRows()

        AlertDialog.Builder(context)
            .setTitle(R.string.local_edit_tags)
            .setView(root)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val pending = parseTag(input.text.toString())
                if (pending != null && tags.none { it.namespace == pending.namespace && it.name == pending.name }) {
                    tags.add(pending)
                }
                val finalTags = tags.toList()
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
