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
package com.hippo.ehviewer.ui.fragment

import android.app.Activity
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhCookieStore
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhTagDatabase
import com.hippo.util.launchNonCancellable

class EhFragment : BasePreferenceFragment() {
    private lateinit var detailSize: Preference
    private lateinit var listThumbSize: Preference
    private lateinit var thumbSize: Preference
    private lateinit var thumbShowTitle: Preference

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.eh_settings)
        val account = findPreference<Preference>(Settings.KEY_ACCOUNT)
        val gallerySite = findPreference<Preference>(Settings.KEY_GALLERY_SITE)
        val theme = findPreference<Preference>(Settings.KEY_THEME)
        val blackDarkTheme = findPreference<Preference>(Settings.KEY_BLACK_DARK_THEME)
        val listMode = findPreference<Preference>(Settings.KEY_LIST_MODE)
        val showTagTranslations = findPreference<Preference>(Settings.KEY_SHOW_TAG_TRANSLATIONS)
        val tagTranslationsSource = findPreference<Preference>(Settings.KEY_TAG_TRANSLATIONS_SOURCE)
        detailSize = findPreference(Settings.KEY_DETAIL_SIZE)!!
        listThumbSize = findPreference(Settings.KEY_LIST_THUMB_SIZE)!!
        thumbSize = findPreference(Settings.KEY_THUMB_SIZE)!!
        thumbShowTitle = findPreference(Settings.KEY_THUMB_SHOW_TITLE)!!

        gallerySite!!.onPreferenceChangeListener = this
        theme!!.onPreferenceChangeListener = this
        blackDarkTheme!!.onPreferenceChangeListener = this
        listMode!!.onPreferenceChangeListener = this
        showTagTranslations!!.onPreferenceChangeListener = this
        detailSize.onPreferenceChangeListener = this
        listThumbSize.onPreferenceChangeListener = this
        thumbSize.onPreferenceChangeListener = this
        thumbShowTitle.onPreferenceChangeListener = this
        Settings.displayName?.let { account?.summary = it }
        if (!EhTagDatabase.isTranslatable(requireActivity())) {
            if (!Settings.showTagTranslations) {
                preferenceScreen.removePreference(showTagTranslations)
            }
            preferenceScreen.removePreference(tagTranslationsSource!!)
        }
        if (!EhCookieStore.hasSignedIn()) {
            Settings.SIGN_IN_REQUIRED.forEach {
                val preference = findPreference<Preference>(it)
                preferenceScreen.removePreference(preference!!)
            }
        }
        updateListPreference(Settings.listMode)
        findPreference<Preference>("search_tag_blocklist")?.setOnPreferenceClickListener {
            showRuleSelectorDialog(
                titleRes = R.string.search_tag_blocklist,
                hintRes = R.string.search_tag_blocklist_hint,
                initial = Settings.getSearchBlockRules(),
                onSave = Settings::putSearchBlockRules,
            )
            true
        }
        findPreference<Preference>("followed_uploaders")?.setOnPreferenceClickListener {
            showRuleSelectorDialog(
                titleRes = R.string.followed_uploaders,
                hintRes = R.string.followed_uploaders_hint,
                initial = Settings.getFollowedUploaders(),
                onSave = Settings::putFollowedUploaders,
            )
            true
        }
    }

    private fun showRuleSelectorDialog(
        @StringRes titleRes: Int,
        @StringRes hintRes: Int,
        initial: List<Pair<String, Boolean>>,
        onSave: (List<Pair<String, Boolean>>) -> Unit,
    ) {
        val ctx = requireContext()
        val rules = initial.toMutableList()
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val root = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val inputRow = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val input = android.widget.EditText(ctx).apply {
            hint = getString(hintRes)
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isSingleLine = true
        }
        val addBtn = android.widget.Button(ctx).apply {
            text = getString(R.string.search_tag_blocklist_add)
        }
        inputRow.addView(input)
        inputRow.addView(addBtn)
        root.addView(inputRow)

        val scroll = android.widget.ScrollView(ctx).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                (260 * density).toInt(),
            )
        }
        val listContainer = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        root.addView(scroll)

        fun rebuildRows() {
            listContainer.removeAllViews()
            rules.forEachIndexed { idx, (term, enabled) ->
                val row = android.widget.LinearLayout(ctx).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val cb = android.widget.CheckBox(ctx).apply {
                    text = term
                    isChecked = enabled
                    layoutParams = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnCheckedChangeListener { _, checked ->
                        rules[idx] = term to checked
                    }
                }
                val del = android.widget.TextView(ctx).apply {
                    text = "✕"
                    setPadding((12 * density).toInt(), (8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt())
                    setOnClickListener {
                        rules.removeAt(idx)
                        rebuildRows()
                    }
                }
                row.addView(cb)
                row.addView(del)
                listContainer.addView(row)
            }
        }

        addBtn.setOnClickListener {
            val term = input.text.toString().trim()
            if (term.isNotEmpty() && rules.none { it.first.equals(term, ignoreCase = true) }) {
                rules.add(0, term to true)
                input.text = null
                rebuildRows()
            }
        }
        rebuildRows()

        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle(titleRes)
            .setView(root)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val pending = input.text.toString().trim()
                if (pending.isNotEmpty() && rules.none { it.first.equals(pending, ignoreCase = true) }) {
                    rules.add(0, pending to true)
                }
                onSave(rules)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any): Boolean {
        val key = preference.key
        if (Settings.KEY_THEME == key) {
            AppCompatDelegate.setDefaultNightMode((newValue as String).toInt())
            requireActivity().recreate()
        } else if (Settings.KEY_BLACK_DARK_THEME == key) {
            if (requireActivity().resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_YES > 0) {
                EhApplication.application.recreateAllActivity()
            }
        } else if (Settings.KEY_GALLERY_SITE == key) {
            requireActivity().setResult(Activity.RESULT_OK)
            lifecycleScope.launchNonCancellable {
                runCatching {
                    EhEngine.getUConfig()
                }.onFailure {
                    Log.e("EhFragment", "Error", it)
                }
            }
        } else if (Settings.KEY_LIST_MODE == key) {
            updateListPreference((newValue as String).toInt())
            requireActivity().setResult(Activity.RESULT_OK)
        } else if (Settings.KEY_DETAIL_SIZE == key) {
            requireActivity().setResult(Activity.RESULT_OK)
        } else if (Settings.KEY_LIST_THUMB_SIZE == key) {
            requireActivity().setResult(Activity.RESULT_OK)
        } else if (Settings.KEY_THUMB_SIZE == key) {
            requireActivity().setResult(Activity.RESULT_OK)
        } else if (Settings.KEY_THUMB_SHOW_TITLE == key) {
            requireActivity().setResult(Activity.RESULT_OK)
        } else if (Settings.KEY_SHOW_TAG_TRANSLATIONS == key) {
            if (java.lang.Boolean.TRUE == newValue) {
                lifecycleScope.launchNonCancellable { EhTagDatabase.update(true) }
            }
        }
        return true
    }

    @get:StringRes
    override val fragmentTitle: Int
        get() = R.string.settings_eh

    private fun updateListPreference(newValue: Int) {
        val isDetailMode = newValue == 0
        detailSize.isVisible = isDetailMode
        listThumbSize.isVisible = isDetailMode
        thumbSize.isVisible = !isDetailMode
        thumbShowTitle.isVisible = !isDetailMode
    }
}
