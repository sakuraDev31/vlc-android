package org.videolan.resources

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.edit
import org.videolan.tools.AppDiagnostics
import org.videolan.tools.KEY_FROSTSOULX_ATMOS_ENABLE
import org.videolan.tools.KEY_FROSTSOULX_ATMOS_HEADTRACK
import org.videolan.tools.KEY_FROSTSOULX_ATMOS_LFE_GAIN
import org.videolan.tools.KEY_FROSTSOULX_ATMOS_ORDER
import org.videolan.tools.KEY_FROSTSOULX_CUSTOM_IR_NAME
import org.videolan.tools.KEY_FROSTSOULX_CUSTOM_IR_PATH
import org.videolan.tools.KEY_FROSTSOULX_IR_WET
import org.videolan.tools.KEY_FROSTSOULX_SOUNDSCAPE
import org.videolan.tools.Settings
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Manages bundled FrostSoulX IR asset extraction, SAF custom .wav IR validation/import,
 * and atomic live-config updates polled by the native `frostsoulx_atmos` VLC plugin
 * without custom JNI or playback restarts.
 */
object FrostSoulXManager {

    private const val TAG = "VLC/FrostSoulXManager"
    private const val IR_ASSET_DIR = "ir"
    private const val IR_STORAGE_DIR = "frostsoulx_ir"
    private const val CUSTOM_IR_SUBDIR = "custom"
    private const val LIVE_CONFIG_FILENAME = "frostsoulx_live.cfg"
    private const val MAX_CUSTOM_WAV_BYTES = 64L * 1024L * 1024L

    private val BUNDLED_IR_FILES = arrayOf("cinema_hall.wav", "home_hall.wav")

    const val SOUNDSCAPE_OFF = "off"
    const val SOUNDSCAPE_CINEMA = "cinema"
    const val SOUNDSCAPE_HOME = "home"
    const val SOUNDSCAPE_CUSTOM = "custom"

    fun irDir(context: Context): File = File(context.filesDir, IR_STORAGE_DIR).apply { mkdirs() }
    fun customIrDir(context: Context): File = File(irDir(context), CUSTOM_IR_SUBDIR).apply { mkdirs() }
    fun liveConfigFile(context: Context): File = File(context.filesDir, LIVE_CONFIG_FILENAME)

    /**
     * Safely extracts bundled IR files from `assets/ir/` into internal app storage
     * if present. If placeholder assets are not yet dropped in, silently skips.
     */
    fun ensureBundledIrsExtracted(context: Context) {
        val assetManager = context.assets
        val available = try {
            assetManager.list(IR_ASSET_DIR)?.toSet() ?: emptySet()
        } catch (e: IOException) {
            Log.d(TAG, "No bundled IR assets folder yet")
            return
        }
        val targetDir = irDir(context)
        for (fileName in BUNDLED_IR_FILES) {
            if (!available.contains(fileName)) continue
            val dst = File(targetDir, fileName)
            if (dst.exists() && dst.length() > 44L) continue
            try {
                val tmp = File(targetDir, "$fileName.tmp")
                assetManager.open("$IR_ASSET_DIR/$fileName").use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                if (!tmp.renameTo(dst)) {
                    tmp.copyTo(dst, overwrite = true)
                    tmp.delete()
                }
            } catch (e: IOException) {
                Log.w(TAG, "Failed extracting bundled IR $fileName", e)
            }
        }
    }

    fun getSoundscape(prefs: SharedPreferences): String {
        val raw = prefs.getString(KEY_FROSTSOULX_SOUNDSCAPE, SOUNDSCAPE_OFF) ?: SOUNDSCAPE_OFF
        return when (raw.lowercase(Locale.ENGLISH)) {
            SOUNDSCAPE_CINEMA, SOUNDSCAPE_HOME, SOUNDSCAPE_CUSTOM -> raw.lowercase(Locale.ENGLISH)
            else -> SOUNDSCAPE_OFF
        }
    }

    fun getWetMixFloat(prefs: SharedPreferences): Float {
        val pct = prefs.getInt(KEY_FROSTSOULX_IR_WET, 25).coerceIn(0, 60)
        return pct / 100f
    }

    fun resolveActiveIrPath(context: Context, prefs: SharedPreferences, soundscape: String = getSoundscape(prefs)): String {
        return when (soundscape) {
            SOUNDSCAPE_CUSTOM -> {
                val path = prefs.getString(KEY_FROSTSOULX_CUSTOM_IR_PATH, "") ?: ""
                if (path.isNotBlank() && File(path).isFile) path else ""
            }
            SOUNDSCAPE_CINEMA -> {
                val bundled = File(irDir(context), "cinema_hall.wav")
                if (bundled.isFile && bundled.length() > 44L) bundled.absolutePath else ""
            }
            SOUNDSCAPE_HOME -> {
                val bundled = File(irDir(context), "home_hall.wav")
                if (bundled.isFile && bundled.length() > 44L) bundled.absolutePath else ""
            }
            else -> ""
        }
    }

    fun soundscapeLabel(soundscape: String): String = when (soundscape) {
        SOUNDSCAPE_CINEMA -> "Cinema Hall"
        SOUNDSCAPE_HOME -> "Home Hall"
        SOUNDSCAPE_CUSTOM -> "Custom IR"
        else -> "Off"
    }

    /**
     * Atomically writes `frostsoulx_live.cfg` (write temp + rename) so the native
     * `frostsoulx_atmos` watcher thread reloads settings live with zero JNI.
     */
    fun writeLiveConfig(context: Context, prefs: SharedPreferences = Settings.getInstance(context)): Boolean {
        return try {
            ensureBundledIrsExtracted(context)
            val enabled = prefs.getBoolean(KEY_FROSTSOULX_ATMOS_ENABLE, false)
            val soundscape = getSoundscape(prefs)
            val irPath = resolveActiveIrPath(context, prefs, soundscape)
            val wetMix = getWetMixFloat(prefs)
            val order = prefs.getString(KEY_FROSTSOULX_ATMOS_ORDER, "2")?.toIntOrNull()?.coerceIn(1, 3) ?: 2
            val lfeGain = prefs.getString(KEY_FROSTSOULX_ATMOS_LFE_GAIN, "0.7071")
                ?.replace(',', '.')?.toFloatOrNull()?.coerceIn(0f, 2f) ?: 0.7071f
            val headTrack = prefs.getBoolean(KEY_FROSTSOULX_ATMOS_HEADTRACK, false)

            val content = buildString {
                appendLine("# Auto-generated by VLC Redefined FrostSoulXManager")
                appendLine("enabled=${if (enabled) "true" else "false"}")
                appendLine("soundscape=$soundscape")
                appendLine("ir_path=$irPath")
                appendLine(String.format(Locale.ENGLISH, "ir_wet=%.4f", wetMix))
                appendLine("hoa_order=$order")
                appendLine(String.format(Locale.ENGLISH, "lfe_gain=%.4f", lfeGain))
                appendLine("head_tracking=${if (headTrack) "true" else "false"}")
            }

            val target = liveConfigFile(context)
            val tmp = File(context.filesDir, "$LIVE_CONFIG_FILENAME.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            AppDiagnostics.logEvent(
                "AUDIO",
                "FrostSoulX live config written",
                "enabled=$enabled soundscape=$soundscape wet=$wetMix order=$order headTrack=$headTrack"
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing FrostSoulX live config", e)
            AppDiagnostics.logEvent("AUDIO", "FrostSoulX live config error", e.message.orEmpty(), AppDiagnostics.Level.ERROR)
            false
        }
    }

    /**
     * Validates a RIFF/WAVE header (PCM or IEEE float, including WAVE_FORMAT_EXTENSIBLE),
     * copies the file into `filesDir/frostsoulx_ir/custom/`, saves path & name in prefs,
     * switches soundscape to `custom`, and triggers `writeLiveConfig()`.
     */
    fun importCustomIrWav(context: Context, uri: Uri, prefs: SharedPreferences = Settings.getInstance(context)): Result<String> {
        return runCatching {
            val displayName = queryDisplayName(context, uri)
                ?.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                ?.takeIf { it.isNotBlank() }
                ?: "custom_ir_${System.currentTimeMillis()}.wav"
            val finalName = if (displayName.lowercase(Locale.ENGLISH).endsWith(".wav")) displayName else "$displayName.wav"

            val dir = customIrDir(context)
            val dst = File(dir, finalName)
            val tmp = File(dir, "$finalName.tmp")

            var totalBytes = 0L
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        totalBytes += read
                        if (totalBytes > MAX_CUSTOM_WAV_BYTES) {
                            tmp.delete()
                            throw IllegalArgumentException("WAV file exceeds 64 MB safety limit")
                        }
                        output.write(buf, 0, read)
                    }
                }
            } ?: throw IllegalStateException("Unable to open selected WAV file")

            if (!validateWavFileHeader(tmp)) {
                tmp.delete()
                throw IllegalArgumentException("Selected file is not a valid PCM/float WAV impulse response")
            }

            // Replace previous custom IR cleanly so internal storage stays compact.
            dir.listFiles()?.forEach { f -> if (f != tmp && f.isFile) f.delete() }
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }

            prefs.edit {
                putString(KEY_FROSTSOULX_CUSTOM_IR_PATH, dst.absolutePath)
                putString(KEY_FROSTSOULX_CUSTOM_IR_NAME, finalName)
                putString(KEY_FROSTSOULX_SOUNDSCAPE, SOUNDSCAPE_CUSTOM)
            }
            writeLiveConfig(context, prefs)
            AppDiagnostics.logEvent("AUDIO", "Custom WAV IR imported", "$finalName (${totalBytes / 1024} KB)")
            finalName
        }
    }

    private fun validateWavFileHeader(file: File): Boolean {
        if (!file.isFile || file.length() < 44L) return false
        return try {
            file.inputStream().use { input ->
                val header = ByteArray(64)
                val read = input.read(header)
                if (read < 36) return false
                val isRiff = header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
                    header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte()
                val isWave = header[8] == 'W'.code.toByte() && header[9] == 'A'.code.toByte() &&
                    header[10] == 'V'.code.toByte() && header[11] == 'E'.code.toByte()
                if (!isRiff || !isWave) return false

                // Walk minimal fmt check from offset 12 if within buffer
                var offset = 12
                while (offset + 8 <= read) {
                    val isFmt = header[offset] == 'f'.code.toByte() && header[offset + 1] == 'm'.code.toByte() &&
                        header[offset + 2] == 't'.code.toByte() && header[offset + 3] == ' '.code.toByte()
                    val size = readU32LE(header, offset + 4)
                    if (isFmt && size >= 16 && offset + 8 + 16 <= read) {
                        val fmtTag = readU16LE(header, offset + 8)
                        val channels = readU16LE(header, offset + 10)
                        val sampleRate = readU32LE(header, offset + 12)
                        val supportedFmt = fmtTag == 1 || fmtTag == 3 || fmtTag == 0xFFFE
                        return supportedFmt && channels > 0 && sampleRate >= 8000L
                    }
                    offset += 8 + size.toInt() + (size.toInt() and 1)
                }
                true
            }
        } catch (e: IOException) {
            false
        }
    }

    private fun readU16LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun readU32LE(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24)

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
