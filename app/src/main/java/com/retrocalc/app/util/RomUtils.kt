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

    fun modelName(modelId: Char): String = when (modelId) {
        '1' -> "TI-81"
        '2' -> "TI-82"
        '3' -> "TI-83"
        'p' -> "TI-83 Plus"
        's' -> "TI-83 Plus Silver Edition"
        '4' -> "TI-84 Plus"
        'z' -> "TI-84 Plus Silver Edition"
        'n' -> "TI-84 Plus SE"   // TilEm internal model id 'n'/ti84pns unchanged - UI name only
        '5' -> "TI-85"
        '6' -> "TI-86"
        '7' -> "TI-73"
        'f' -> "TI-76.fr"
        else -> "Unknown model"
    }

    /** The five officially supported target models a user can pick manually,
     *  in display order. TI-84 Plus CE / color models are out of scope. */
    val OFFICIAL_MODELS: List<Pair<Char, String>> = listOf(
        '3' to modelName('3'),
        'p' to modelName('p'),
        's' to modelName('s'),
        '4' to modelName('4'),
        'z' to modelName('z'),
    )

    /** The model_id RetroCalc should actually run [romPath] as: a previously
     *  stored user choice/confirmation for this exact ROM path if one exists
     *  (see [setModelIdForRom]), otherwise a fresh tilem_guess_rom_type()
     *  auto-detect. Detection is a heuristic and can be wrong (e.g. an early
     *  TI-83 Plus ROM misdetected as TI-73) - once a user has confirmed or
     *  corrected it for a given ROM, that choice must stick without asking
     *  again or silently re-detecting. */
    fun getEffectiveModelId(context: Context, romPath: String): Char {
        val prefs = context.getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)
        val stored = prefs.getString("rom_model_$romPath", null)
        if (!stored.isNullOrEmpty()) return stored[0]
        return TilemJniBridge.getRomModelId(romPath)
    }

    fun setModelIdForRom(context: Context, romPath: String, modelId: Char) {
        context.getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("rom_model_$romPath", modelId.toString())
            .apply()
        Log.i(TAG, "setModelIdForRom: $romPath -> '$modelId' (${modelName(modelId)})")
    }

    fun getCurrentRomModelName(context: Context): String? {
        val prefs = context.getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)
        val romPath = prefs.getString("current_rom", null) ?: return null
        return modelName(getEffectiveModelId(context, romPath))
    }

    // =========================
    // Program Transfer Policy
    // =========================
    //
    // BASIC/ASM program import/export is only enabled for ROM images it has
    // actually been verified against. Other ROMs can share the same model_id
    // (e.g. another TI-84 Plus dump is still model_id='4'/'z'), so model_id is
    // NOT a safe way to gate this - identity must be the ROM file's own content.
    // This is a per-image allowlist, NOT per-model: adding a hash enables
    // exactly that one ROM.

    /** SHA-256 of every ROM image program transfer is verified/enabled for:
     *   - TI84Psev2_55mp.rom  (model 'n', TI-84 Plus / Nspire 84+ mode) - verified
     *   - TI83Psev1_19.rom    (model 's', TI-83 Plus Silver Edition)    - enabled
     *                          for Android verification (transport already
     *                          proven in the headless rig). */
    private val VERIFIED_ROM_SHA256 = setOf(
        "748c89336118e10c221fb5149b9a53ab2a7a828c504f6829f94926f353d1e491",
        "55c318616fad4fc32335c59f97fbca21f0a02424bece13b088cc11e0af73d993",
    )

    /** Filename fallback, used only if a ROM file can't be hashed (e.g. a
     *  transient I/O error) - not a security boundary, just keeps the UI from
     *  breaking open in that edge case. */
    private val REFERENCE_ROM_FILENAMES = setOf("TI84Psev2_55mp.rom", "TI83Psev1_19.rom")

    const val PROGRAM_TRANSFER_UNSUPPORTED_MESSAGE =
        "Program transfer is not verified for this ROM yet"

    // Only *positive* results are cached: a ROM whose hash matched can never
    // stop matching, so that answer is safe to reuse forever. A negative,
    // however, may be transient - the ROM file can be missing/half-written the
    // very first time this is queried (e.g. during Activity startup, before
    // startIfRomValid() has finished copying/registering it) - so a `false`
    // must NOT be memoised, or program transfer stays disabled for the whole
    // process even after the ROM is in place. See RetroCalcTransfer logging.
    private val transferPolicyCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** SHA-256 (hex) of the ROM most recently examined by [supportsProgramTransfer],
     *  or null if none succeeded. Diagnostic only - lets the transfer log show
     *  which image the policy decision was made against without re-hashing. */
    @Volatile var lastCheckedRomSha256: String? = null
        private set

    /** Single source of truth for "is program import/export available for this
     *  ROM?". All UI (SettingsDialog) and native entry points (via
     *  [com.retrocalc.app.jni.TilemJniBridge.setProgramTransferAllowed], kept in
     *  sync whenever the active ROM changes) must go through this - never
     *  re-derive the check elsewhere. */
    fun supportsProgramTransfer(romPath: String?): Boolean {
        if (romPath.isNullOrEmpty()) return false
        transferPolicyCache[romPath]?.let { return it }

        val result = try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            File(romPath).inputStream().use { input ->
                val buf = ByteArray(8192)
                var n: Int
                while (input.read(buf).also { n = it } > 0) digest.update(buf, 0, n)
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            lastCheckedRomSha256 = hex
            hex in VERIFIED_ROM_SHA256
        } catch (e: Exception) {
            Log.w(TAG, "supportsProgramTransfer: hash failed for $romPath, falling back to filename: ${e.message}")
            File(romPath).name in REFERENCE_ROM_FILENAMES
        }
        Log.i(TAG, "supportsProgramTransfer: ${File(romPath).name} -> $result")
        if (result) transferPolicyCache[romPath] = result   // cache positives only (see note above)
        return result
    }

    /** Convenience overload: checks the currently active ROM. */
    fun supportsProgramTransfer(context: Context): Boolean {
        val romPath = context.getSharedPreferences("tilem_prefs", Context.MODE_PRIVATE)
            .getString("current_rom", null)
        return supportsProgramTransfer(romPath)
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
