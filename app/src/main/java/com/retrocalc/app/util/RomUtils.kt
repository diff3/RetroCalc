package com.retrocalc.app.util

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import com.retrocalc.app.jni.TilemJniBridge
import java.io.File
import java.io.FileOutputStream
import android.os.Handler
import android.os.Looper
import com.retrocalc.app.SettingsHelper
import com.retrocalc.app.util.LcdUtils

/**
 * Utility methods for working with ROMs and TI variable files.
 * Includes methods for copying, naming, validating and saving/loading emulator state.
 */
object RomUtils {

    private const val TAG = "RetroCalc RomUtils.kt"

private fun showToast(context: Context, message: String) {
    val looper = Looper.getMainLooper()
    if (looper == null) {
        Log.d(TAG, "Main looper is null. Skipping toast: $message")
        return
    }

    if (Looper.myLooper() == looper) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    } else {
        Handler(looper).post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
}

    // =========================
    // ROM Model Identification
    // =========================

    fun getCurrentRomModelName(context: Context): String? {
        val prefs = context.getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)
        val romPath = prefs.getString("current_rom", null) ?: return null
        val modelId = TilemJniBridge.getRomModelId(romPath)
        // Log.d(TAG, "getCurrentRomModelName ROM=$romPath, modelId=$modelId")

        return when (modelId) {
            '1' -> "TI-81"
            '2' -> "TI-82"
            '3' -> "TI-83"
            'p' -> "TI-83 Plus"
            's' -> "TI-83 Plus SE"
            '4' -> "TI-84 Plus"
            'z' -> "TI-84 Plus SE"
            'n' -> "TI-Nspire (84+ emu)"
            '5' -> "TI-85"
            '6' -> "TI-86"
            '7' -> "TI-73"
            'f' -> "TI-76.fr"
            else -> prefs.getString("rom_model_$romPath", null)
        }
    }

    // =========================
    // File Name Utilities
    // =========================

    fun getFileNameFromUri(context: Context, uri: Uri): String? {
        val resolver: ContentResolver = context.contentResolver
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIndex >= 0) {
                val name = cursor.getString(nameIndex)
                Log.d(TAG, "getFileNameFromUri: Resolved name: $name")
                return name
            }
        }
        val fallback = uri.lastPathSegment?.substringAfterLast('/')
        Log.d(TAG, "getFileNameFromUri: Fallback name: $fallback")
        return fallback
    }

    fun isLikelyTiVar(file: File): Boolean {
        val name = file.name.lowercase()
        val result = name.endsWith(".83p") || name.endsWith(".8xp") ||
                     name.endsWith(".82p") || name.endsWith(".86p")
        Log.d(TAG, "isLikelyTiVar: File=${file.name}, result=$result")
        return result
    }

    // =========================
    // Asset Copying
    // =========================

    fun copyAssetsToInternal(context: Context): Map<String, File> {
        val assetsToCopy = listOf("ti83.rom", "spaze.83p", "spaze.8xp")
        val result = mutableMapOf<String, File>()

        for (asset in assetsToCopy) {
            try {
                val dest = File(context.filesDir, asset)
                context.assets.open(asset).use { input ->
                    FileOutputStream(dest).use { output -> input.copyTo(output) }
                }
                result[asset] = dest
                Log.d(TAG, "copyAssetsToInternal: Copied: $asset to ${dest.absolutePath}")
            } catch (e: Exception) {
                Log.e(TAG, "copyAssetsToInternal: Failed to copy $asset: ${e.message}")
                e.printStackTrace()
            }
        }
        return result
    }

    fun copyAssetsToDownloads(context: Context): Map<String, File> {
        val assetsToCopy = listOf("ti83.rom", "spaze.83p", "spaze.8xp")
        val result = mutableMapOf<String, File>()
        val downloadDir = context.getExternalFilesDir(null) ?: context.filesDir

        for (asset in assetsToCopy) {
            try {
                val dest = File(downloadDir, asset)
                if (!dest.exists()) {
                    context.assets.open(asset).use { input ->
                        FileOutputStream(dest).use { output -> input.copyTo(output) }
                    }
                    Log.d(TAG, "copyAssetsToDownloads: Copied: $asset to ${dest.absolutePath}")
                }
                result[asset] = dest
            } catch (e: Exception) {
                Log.e(TAG, "copyAssetsToDownloads: Failed to copy $asset: ${e.message}")
                e.printStackTrace()
            }
        }
        return result
    }

    // =========================
    // Emulator State Handling
    // =========================

/** Absolute path of the current ROM's ".state" file, or null if no ROM is set. */
private fun statePathFor(context: Context): String? {
    val prefs = context.getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)
    val romPath = prefs.getString("current_rom", null) ?: return null
    val fileName = File(romPath).name
    return File(context.filesDir, "$fileName.state").absolutePath
}

/**
 * Forced save. The native side writes "<state>.tmp", fsyncs and verifies it,
 * preserves the previous good file as "<state>.bak", then atomically renames
 * the verified file into place. An interrupted/failed save never damages the
 * last working state.
 */
fun saveEmulatorState(context: Context) {
    val statePath = statePathFor(context) ?: run {
        Log.e(TAG, "saveEmulatorState: No active ROM set")
        showToast(context, "No active ROM")
        return
    }
    val success = TilemJniBridge.saveState(statePath)
    Log.i(TAG, "saveEmulatorState: committed=$success ($statePath)")
}

/**
 * Autosave hook: only writes when the emulator state changed since the last
 * successful save (native dirty flag). Safe to call frequently. Returns true
 * when the on-disk state is up to date afterwards.
 */
fun autosaveEmulatorStateIfDirty(context: Context): Boolean {
    val statePath = statePathFor(context) ?: return false
    val ok = TilemJniBridge.autosaveIfDirty(statePath)
    Log.d(TAG, "autosaveEmulatorStateIfDirty: ok=$ok")
    return ok
}

/**
 * Load the saved state with automatic recovery: tries "<state>", then
 * "<state>.bak", then falls back to a clean controlled start. Returns true
 * only if a saved state was actually restored (false = clean start, still
 * usable — the user never has to manually clear app data).
 */
fun loadEmulatorStateWithRecovery(context: Context): Boolean {
    val statePath = statePathFor(context) ?: return false
    val restored = TilemJniBridge.loadState(statePath)
    Log.i(TAG, "loadEmulatorStateWithRecovery: restored=$restored")
    return restored
}

/** Backwards-compatible alias. */
fun loadEmulatorState(context: Context): Boolean = loadEmulatorStateWithRecovery(context)


    // =========================
    // Miscellaneous
    // =========================

    fun getCurrentModel(context: Context): String? {
        val model = context.getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)
            .getString("current_model", null)
        Log.d(TAG, "getCurrentModel: model=$model")
        return model
    }

    fun handleRomUri(context: Context, uri: Uri): File? {
        val fileName = getFileNameFromUri(context, uri) ?: "rom_${System.currentTimeMillis()}.rom"
        val lowerName = fileName.lowercase()
        if (!lowerName.endsWith(".rom") && !lowerName.endsWith(".bin")) {
            Log.w(TAG, "handleRomUri: Skipping unsupported file: $fileName")
            return null
        }

        val safeFileName = if (lowerName.endsWith(".rom") || lowerName.endsWith(".bin")) fileName else "$fileName.rom"
        val romFile = File(context.filesDir, safeFileName)

        context.contentResolver.openInputStream(uri)?.use { input ->
            romFile.outputStream().use { output -> input.copyTo(output) }
        }

        Log.i(TAG, "handleRomUri: ROM copied to ${romFile.absolutePath}")
        return romFile
    }

    fun handleVarUri(context: Context, uri: Uri): File? {
        val fileName = getFileNameFromUri(context, uri) ?: "prog_${System.currentTimeMillis()}.8xp"
        val dst = File(context.filesDir, fileName)

        context.contentResolver.openInputStream(uri)?.use { input ->
            dst.outputStream().use { output -> input.copyTo(output) }
        }

        Log.i(TAG, "handleVarUri: Variable/program copied to ${dst.absolutePath}")
        return dst
    }
}
