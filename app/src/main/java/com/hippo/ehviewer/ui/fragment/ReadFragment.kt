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

import android.os.Bundle
import android.text.InputType
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.translate.TranslationApiClient
import com.hippo.ehviewer.translate.TranslationDiskCache
import com.hippo.ehviewer.ui.scene.BaseScene
import com.hippo.util.launchIO
import com.hippo.util.withUIContext
import java.util.Locale

class ReadFragment : BasePreferenceFragment() {
    private val apiClient = TranslationApiClient()
    private var clearCachePreference: Preference? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.read_settings)

        findPreference<EditTextPreference>(Settings.KEY_TRANSLATION_SERVER_URL)?.apply {
            setOnBindEditTextListener { editText ->
                editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                editText.hint = "http://192.168.1.100:8000"
            }
        }

        findPreference<EditTextPreference>(Settings.KEY_TRANSLATION_SERVER_TOKEN)?.apply {
            setOnBindEditTextListener { editText ->
                editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                editText.hint = getString(R.string.settings_read_translation_token_unset)
            }
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { pref ->
                if (pref.text.isNullOrBlank()) {
                    getString(R.string.settings_read_translation_token_unset)
                } else {
                    getString(R.string.settings_read_translation_token_set)
                }
            }
        }

        findPreference<Preference>(KEY_TRANSLATION_TEST_CONNECTION)?.setOnPreferenceClickListener {
            testTranslationConnection()
            true
        }

        clearCachePreference = findPreference<Preference>(KEY_TRANSLATION_CLEAR_CACHE)?.apply {
            setOnPreferenceClickListener {
                clearTranslationCache()
                true
            }
        }
        updateCacheSizeSummary()
    }

    override fun onResume() {
        super.onResume()
        updateCacheSizeSummary()
    }

    private fun testTranslationConnection() {
        val serverUrl = Settings.translationServerUrl
        if (serverUrl.isBlank()) {
            showTip(R.string.settings_read_translation_url_empty, BaseScene.LENGTH_SHORT)
            return
        }
        val token = Settings.translationServerToken
        showTip(R.string.settings_read_translation_testing, BaseScene.LENGTH_SHORT)
        lifecycleScope.launchIO {
            val result = apiClient.checkHealth(serverUrl, token)
            withUIContext {
                if (!isAdded) return@withUIContext
                val message = if (result.ok) {
                    getString(
                        R.string.settings_read_translation_test_ok,
                        result.gpuName.ifBlank { "Unknown" },
                        result.vramUsedMb,
                        result.vramTotalMb,
                        result.engine.ifBlank { "Unknown" },
                        result.queueDepth,
                        result.cacheEntries,
                    )
                } else {
                    getString(
                        R.string.settings_read_translation_test_fail,
                        result.rawError ?: "Unknown error",
                    )
                }
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.settings_read_translation_test)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    private fun clearTranslationCache() {
        val context = context ?: return
        val cache = TranslationDiskCache.create(context.applicationContext)
        lifecycleScope.launchIO {
            cache.clearAll()
            withUIContext {
                if (!isAdded) return@withUIContext
                showTip(R.string.settings_read_translation_cache_cleared, BaseScene.LENGTH_SHORT)
                updateCacheSizeSummary()
            }
        }
    }

    private fun updateCacheSizeSummary() {
        val pref = clearCachePreference ?: return
        val context = context ?: return
        val cache = TranslationDiskCache.create(context.applicationContext)
        lifecycleScope.launchIO {
            val sizeMb = cache.totalSizeBytes() / (1024.0 * 1024.0)
            withUIContext {
                if (!isAdded) return@withUIContext
                pref.summary = getString(
                    R.string.settings_read_translation_cache_size,
                    String.format(Locale.US, "%.1f", sizeMb),
                )
            }
        }
    }

    @get:StringRes
    override val fragmentTitle: Int
        get() = R.string.settings_read

    companion object {
        private const val KEY_TRANSLATION_TEST_CONNECTION = "translation_test_connection"
        private const val KEY_TRANSLATION_CLEAR_CACHE = "translation_clear_cache"
    }
}
