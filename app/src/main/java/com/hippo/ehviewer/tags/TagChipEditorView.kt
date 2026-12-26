package com.hippo.ehviewer.tags

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhTagDatabase

class TagChipEditorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {
    private val density = context.resources.displayMetrics.density
    private val selectedTags = mutableListOf<Pair<String, String>>()
    private val emptyView: TextView
    private val chipsScrollView: ScrollView
    private val chipGroup: ChipGroup
    private val input: AutoCompleteTextView
    private val tagAdapter: TagSuggestionAdapter
    private var suppressTextWatcher = false

    init {
        orientation = VERTICAL

        emptyView = TextView(context).apply {
            setText(R.string.tag_editor_empty)
            textSize = 12f
            alpha = 0.65f
            setPadding(0, dp(4), 0, dp(6))
        }
        addView(emptyView)

        val maxChipsHeight = dp(160)
        chipsScrollView = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxSpec = MeasureSpec.makeMeasureSpec(maxChipsHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, maxSpec)
            }
        }.apply {
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            isVerticalScrollBarEnabled = true
        }
        chipGroup = ChipGroup(context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            chipSpacingHorizontal = dp(6)
            chipSpacingVertical = dp(4)
        }
        chipsScrollView.addView(chipGroup)
        addView(chipsScrollView)

        val inputRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        tagAdapter = TagSuggestionAdapter(
            context = context,
            excludedKeys = { selectedKeys() },
            allowCustomEntry = true,
        )
        input = AutoCompleteTextView(context).apply {
            hint = context.getString(R.string.tag_editor_hint)
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isSingleLine = true
            threshold = 1
            imeOptions = EditorInfo.IME_ACTION_DONE
            setAdapter(tagAdapter)
        }
        val addBtn = Button(context).apply {
            text = context.getString(R.string.search_tag_blocklist_add)
        }
        inputRow.addView(input)
        inputRow.addView(addBtn)
        addView(inputRow)

        val prefixScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(4), 0, 0)
        }
        val prefixGroup = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        QUICK_PREFIXES.forEach { prefix ->
            val pill = Chip(context).apply {
                text = prefix
                isCheckable = false
                isCloseIconVisible = false
                setEnsureMinTouchTargetSize(false)
                textSize = 11f
                setOnClickListener { applyQuickPrefix(prefix) }
            }
            val lp = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
            prefixGroup.addView(pill, lp)
        }
        prefixScroll.addView(prefixGroup)
        addView(prefixScroll)

        input.setOnItemClickListener { _, _, position, _ ->
            val replacement = tagAdapter.getSuggestionReplacement(position) ?: input.text.toString()
            TagInputParser.parseWithAppDb(replacement)?.let { addTag(it) }
            clearInput()
            input.dismissDropDown()
            input.requestFocus()
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_NEXT) {
                commitPendingInput()
                true
            } else {
                false
            }
        }
        input.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP) {
                commitPendingInput()
                true
            } else {
                false
            }
        }
        input.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (suppressTextWatcher || s == null) return
                    val raw = s.toString()
                    if (raw.contains(',') || raw.contains('，')) {
                        TagInputParser.parseMultipleWithAppDb(raw).forEach { addTag(it) }
                        clearInput()
                    }
                }
            },
        )
        addBtn.setOnClickListener {
            commitPendingInput()
            input.requestFocus()
        }

        rebuildChips()
    }

    fun setTags(initial: List<Pair<String, String>>) {
        selectedTags.clear()
        val seen = HashSet<String>()
        initial.forEach { (ns, name) ->
            val cleanNs = TagQuery.canonicalNamespace(ns)
            val cleanName = name.trim().lowercase()
            if (cleanName.isNotEmpty()) {
                val key = TagInputParser.canonicalKey(cleanNs, cleanName)
                if (seen.add(key)) {
                    selectedTags.add(cleanNs to cleanName)
                }
            }
        }
        rebuildChips()
    }

    fun commitPendingInput() {
        val raw = input.text.toString()
        if (raw.isNotBlank()) {
            TagInputParser.parseMultipleWithAppDb(raw).forEach { addTag(it) }
            clearInput()
        }
    }

    fun getTags(): List<Pair<String, String>> = selectedTags.toList()

    private fun selectedKeys(): Set<String> = selectedTags.mapTo(HashSet()) { TagInputParser.canonicalKey(it.first, it.second) }

    private fun addTag(tag: Pair<String, String>) {
        val key = TagInputParser.canonicalKey(tag.first, tag.second)
        if (selectedTags.none { TagInputParser.canonicalKey(it.first, it.second) == key }) {
            selectedTags.add(tag.first to tag.second)
            rebuildChips()
        }
    }

    private fun clearInput() {
        suppressTextWatcher = true
        input.setText("")
        suppressTextWatcher = false
    }

    private fun applyQuickPrefix(prefix: String) {
        val current = input.text.toString()
        val colonIdx = current.indexOf(':')
        val body = if (colonIdx >= 0) current.substring(colonIdx + 1) else current
        val updated = prefix + body
        suppressTextWatcher = true
        input.setText(updated)
        input.setSelection(updated.length)
        suppressTextWatcher = false
        input.requestFocus()
    }

    private fun formatTagLabel(ns: String, name: String): String {
        val raw = "$ns:$name"
        if (Settings.showTagTranslations && EhTagDatabase.isInitialized()) {
            val prefix = EhTagDatabase.namespaceToPrefix(ns)
            val trans = EhTagDatabase.getTranslation(prefix = prefix, tag = name)
            if (!trans.isNullOrBlank()) {
                return "$raw · $trans"
            }
        }
        return raw
    }

    private fun rebuildChips() {
        chipGroup.removeAllViews()
        if (selectedTags.isEmpty()) {
            emptyView.visibility = View.VISIBLE
            chipsScrollView.visibility = View.GONE
            return
        }
        emptyView.visibility = View.GONE
        chipsScrollView.visibility = View.VISIBLE
        selectedTags.forEachIndexed { index, (ns, name) ->
            val chip = Chip(context).apply {
                text = formatTagLabel(ns, name)
                isCheckable = false
                isClickable = false
                isCloseIconVisible = true
                setEnsureMinTouchTargetSize(false)
                setOnCloseIconClickListener {
                    if (index in selectedTags.indices) {
                        selectedTags.removeAt(index)
                        rebuildChips()
                    }
                }
            }
            chipGroup.addView(chip)
        }
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    companion object {
        private val QUICK_PREFIXES = listOf(
            "artist:",
            "group:",
            "female:",
            "male:",
            "character:",
            "parody:",
            "misc:",
        )
    }
}
