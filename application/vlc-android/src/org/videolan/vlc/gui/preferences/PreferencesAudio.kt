/*
 * *************************************************************************
 *  PreferencesAudio.java
 * **************************************************************************
 *  Copyright © 2016 VLC authors and VideoLAN
 *
 *  This program is free software; you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation; either version 2 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program; if not, write to the Free Software
 *  Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 *  ***************************************************************************
 */

package org.videolan.vlc.gui.preferences

import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SeekBarPreference
import androidx.preference.TwoStatePreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.resources.FrostSoulXManager
import org.videolan.resources.VLCInstance
import org.videolan.tools.KEY_AUDIO_DIGITAL_OUTPUT
import org.videolan.tools.KEY_AUDIO_PREFERRED_LANGUAGE
import org.videolan.tools.KEY_AUDIO_REPLAY_GAIN_DEFAULT
import org.videolan.tools.KEY_AUDIO_REPLAY_GAIN_ENABLE
import org.videolan.tools.KEY_AUDIO_REPLAY_GAIN_MODE
import org.videolan.tools.KEY_AUDIO_REPLAY_GAIN_PEAK_PROTECTION
import org.videolan.tools.KEY_AUDIO_REPLAY_GAIN_PREAMP
import org.videolan.tools.KEY_ENABLE_HEADSET_DETECTION
import org.videolan.tools.KEY_FROSTSOULX_ATMOS_ENABLE
import org.videolan.tools.KEY_FROSTSOULX_ATMOS_HEADTRACK
import org.videolan.tools.KEY_FROSTSOULX_ATMOS_LFE_GAIN
import org.videolan.tools.KEY_FROSTSOULX_ATMOS_ORDER
import org.videolan.tools.KEY_FROSTSOULX_CUSTOM_IR_NAME
import org.videolan.tools.KEY_FROSTSOULX_CUSTOM_IR_PATH
import org.videolan.tools.KEY_FROSTSOULX_IR_WET
import org.videolan.tools.KEY_FROSTSOULX_SOUNDSCAPE
import org.videolan.tools.LocaleUtils
import org.videolan.tools.LocaleUtils.getLocales
import org.videolan.tools.Settings
import org.videolan.vlc.BuildConfig
import org.videolan.vlc.R
import org.videolan.vlc.gui.browser.EXTRA_MRL
import org.videolan.vlc.gui.browser.FilePickerActivity
import org.videolan.vlc.gui.browser.KEY_PICKER_TYPE
import org.videolan.vlc.gui.helpers.UiTools
import org.videolan.vlc.gui.helpers.restartMediaPlayer
import org.videolan.vlc.media.MediaUtils
import org.videolan.vlc.providers.PickerType
import org.videolan.vlc.util.LocaleUtil
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

private const val TAG = "VLC/PreferencesAudio"
private const val FILE_PICKER_RESULT_CODE = 10000

class PreferencesAudio : BasePreferenceFragment(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var preferredAudioTrack: ListPreference

    private val customIrPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                FrostSoulXManager.importCustomIrWav(requireContext(), uri)
            }
            result.onSuccess { fileName ->
                findPreference<Preference>("frostsoulx-import-ir")?.summary = "Imported: $fileName"
                findPreference<ListPreference>(KEY_FROSTSOULX_SOUNDSCAPE)?.value = FrostSoulXManager.SOUNDSCAPE_CUSTOM
                activity?.let { UiTools.snacker(it, "Imported IR: $fileName") }
            }.onFailure { err ->
                activity?.let { UiTools.snacker(it, err.message ?: "Invalid WAV IR file") }
            }
        }
    }

    override fun getXml() = R.xml.preferences_audio

    override fun getTitleId() = R.string.audio_prefs_category

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        updatePassThroughSummary()
        for (key in arrayOf(KEY_AUDIO_REPLAY_GAIN_DEFAULT, KEY_AUDIO_REPLAY_GAIN_PREAMP, KEY_FROSTSOULX_ATMOS_LFE_GAIN)) {
            findPreference<EditTextPreference>(key)?.setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                it.filters = arrayOf<InputFilter>(InputFilter.LengthFilter(6))
                it.setSelection(it.editableText.length)
            }
        }
        preferredAudioTrack = findPreference(KEY_AUDIO_PREFERRED_LANGUAGE)!!
        updatePreferredAudioTrack()
        updateFrostSoulXSummaries()
        prepareLocaleList()
    }

    private fun updateFrostSoulXSummaries() {
        val prefs = preferenceManager.sharedPreferences ?: return
        val customName = prefs.getString(KEY_FROSTSOULX_CUSTOM_IR_NAME, null)
        val customPath = prefs.getString(KEY_FROSTSOULX_CUSTOM_IR_PATH, null)
        val importPref = findPreference<Preference>("frostsoulx-import-ir")
        if (!customName.isNullOrBlank() && !customPath.isNullOrBlank()) {
            importPref?.summary = "Imported: $customName"
        } else {
            importPref?.summary = getString(R.string.frostsoulx_import_ir_summary)
        }
        val wetPct = prefs.getInt(KEY_FROSTSOULX_IR_WET, 25).coerceIn(0, 60)
        findPreference<SeekBarPreference>(KEY_FROSTSOULX_IR_WET)?.summary = "Blend level: $wetPct% (0%–60%)"
    }

    private fun updatePreferredAudioTrack() {
        val value = Settings.getInstance(requireActivity()).getString(KEY_AUDIO_PREFERRED_LANGUAGE, null)
        if (value.isNullOrEmpty())
            preferredAudioTrack.summary = getString(R.string.no_track_preference)
         else
            preferredAudioTrack.summary = getString(R.string.track_preference, LocaleUtil.getLocaleName(value))
    }

    private fun updatePassThroughSummary() {
        val pt = preferenceManager.sharedPreferences!!.getBoolean(KEY_AUDIO_DIGITAL_OUTPUT, false)
        findPreference<Preference>(KEY_AUDIO_DIGITAL_OUTPUT)?.setSummary(if (pt) R.string.audio_digital_output_enabled else R.string.audio_digital_output_disabled)
    }

    override fun onStart() {
        super.onStart()
        preferenceScreen.sharedPreferences!!.registerOnSharedPreferenceChangeListener(this)
    }

    override fun onStop() {
        super.onStop()
        preferenceScreen.sharedPreferences!!.unregisterOnSharedPreferenceChangeListener(this)
    }

    override fun onPreferenceTreeClick(preference: Preference): Boolean {
        if (preference.key == null) return false
        when (preference.key) {
            KEY_ENABLE_HEADSET_DETECTION -> {
                (requireActivity() as PreferencesActivity).detectHeadset((preference as TwoStatePreference).isChecked)
                return true
            }
            "soundfont" -> {
                val filePickerIntent = Intent(requireContext(), FilePickerActivity::class.java)
                filePickerIntent.putExtra(KEY_PICKER_TYPE, PickerType.SOUNDFONT.ordinal)
                startActivityForResult(filePickerIntent, FILE_PICKER_RESULT_CODE)
            }
            "frostsoulx-import-ir" -> {
                customIrPicker.launch(arrayOf("audio/wav", "audio/x-wav", "application/octet-stream"))
                return true
            }
        }
        return super.onPreferenceTreeClick(preference)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (data == null) return
        if (requestCode == FILE_PICKER_RESULT_CODE) {
            if (data.hasExtra(EXTRA_MRL)) {
                lifecycleScope.launch {
                    MediaUtils.useAsSoundFont(requireActivity(), data.getStringExtra(EXTRA_MRL)!!.toUri())
                    VLCInstance.restart()
                }
                UiTools.restartDialog(requireActivity())
            }
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (sharedPreferences == null || key == null || activity == null) return

        when (key) {
            KEY_AUDIO_DIGITAL_OUTPUT -> updatePassThroughSummary()
            KEY_AUDIO_PREFERRED_LANGUAGE -> updatePreferredAudioTrack()
            KEY_AUDIO_REPLAY_GAIN_ENABLE, KEY_AUDIO_REPLAY_GAIN_MODE, KEY_AUDIO_REPLAY_GAIN_PEAK_PROTECTION,
            KEY_FROSTSOULX_ATMOS_ENABLE, KEY_FROSTSOULX_ATMOS_ORDER -> {
                FrostSoulXManager.writeLiveConfig(requireContext(), sharedPreferences)
                lifecycleScope.launch { restartLibVLC(key) }
            }
            KEY_FROSTSOULX_SOUNDSCAPE, KEY_FROSTSOULX_IR_WET, KEY_FROSTSOULX_ATMOS_HEADTRACK -> {
                updateFrostSoulXSummaries()
                FrostSoulXManager.writeLiveConfig(requireContext(), sharedPreferences)
            }
            KEY_AUDIO_REPLAY_GAIN_DEFAULT, KEY_AUDIO_REPLAY_GAIN_PREAMP, KEY_FROSTSOULX_ATMOS_LFE_GAIN -> {
                val defValue = when (key) {
                    KEY_AUDIO_REPLAY_GAIN_DEFAULT -> "-7.0"
                    KEY_FROSTSOULX_ATMOS_LFE_GAIN -> "0.707"
                    else -> "0.0"
                }
                val newValue = sharedPreferences.getString(key, defValue)
                var fmtValue = defValue
                try {
                    val parsed = newValue?.replace(',', '.')?.toDouble()
                    val clamped = if (key == KEY_FROSTSOULX_ATMOS_LFE_GAIN && parsed != null) parsed.coerceIn(0.0, 2.0) else parsed
                    fmtValue = DecimalFormat("###0.0###", DecimalFormatSymbols(Locale.ENGLISH)).format(clamped)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Could not parse value: $newValue. Setting $key to $fmtValue", e)
                } finally {
                    if (fmtValue != newValue) {
                        sharedPreferences?.edit {
                            // putString will trigger another preference change event. Restart libVLC when it settles.
                            putString(key, fmtValue)
                            findPreference<EditTextPreference>(key)?.let { it.text = fmtValue }
                        }
                    } else if (key == KEY_FROSTSOULX_ATMOS_LFE_GAIN) {
                        FrostSoulXManager.writeLiveConfig(requireContext(), sharedPreferences)
                    } else lifecycleScope.launch { restartLibVLC(key) }
                }
            }
        }
    }

    private suspend fun restartLibVLC(changedKey: String? = null) {
        try {
            VLCInstance.restart()
            if (isAdded && activity != null) restartMediaPlayer()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restart LibVLC for $changedKey", e)
            val prefs = preferenceManager.sharedPreferences
            if ((changedKey == KEY_FROSTSOULX_ATMOS_ENABLE ||
                changedKey == KEY_FROSTSOULX_ATMOS_ORDER ||
                changedKey == KEY_FROSTSOULX_ATMOS_LFE_GAIN ||
                changedKey == KEY_FROSTSOULX_ATMOS_HEADTRACK) &&
                prefs?.getBoolean(KEY_FROSTSOULX_ATMOS_ENABLE, false) == true) {
                prefs.edit { putBoolean(KEY_FROSTSOULX_ATMOS_ENABLE, false) }
                findPreference<TwoStatePreference>(KEY_FROSTSOULX_ATMOS_ENABLE)?.isChecked = false
            }
            activity?.let { UiTools.snacker(it, e.message ?: getString(R.string.custom_libvlc_options_invalid)) }
        }
    }

    private fun prepareLocaleList() {
        val localePair = LocaleUtils.getLocalesUsedInProject(BuildConfig.TRANSLATION_ARRAY, getString(R.string.no_track_preference), requireActivity().getLocales())
        preferredAudioTrack.entries = localePair.localeEntries
        preferredAudioTrack.entryValues = localePair.localeEntryValues
    }
}
