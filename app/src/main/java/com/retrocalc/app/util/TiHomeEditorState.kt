package com.retrocalc.app.util

import android.util.Log
import com.retrocalc.app.jni.TilemJniBridge

/**
 * A small READ-ONLY snapshot of TI-OS's own HOME line editor, as it exists in
 * calculator RAM right now. Nothing here writes RAM or keeps its own idea of
 * what the user typed - it is re-read live each time (see native
 * `readTiHomeEditorState()`).
 *
 * Verified for TI84Psev2_55mp.rom / OS 2.55MP (model 'n'); on any other model
 * [available] is false and callers fall back to the legacy copy path.
 *
 * The editor is a gap buffer:
 *   logical token stream = [editTop, editCursor) ++ [editTail, editBtm)
 *   cursorOffset         = editCursor - editTop
 *   empty                = editCursor == editTop && editTail == editBtm
 * [tokens] is that whole logical stream as raw bytes (multi-byte tokens like
 * `L1` = 5D 00, `randInt(` = BB 0A, and the MathPrint `EF` templates included).
 * Detokenise with [TiTokens]; linearise 2D MathPrint with [MathPrint].
 */
data class TiHomeEditorState(
    val available: Boolean,   // model is the verified 'n' profile and the blob parsed
    val homeOk: Boolean,      // the built-in HOME line editor is active with a sane buffer
    val empty: Boolean,       // editCursor == editTop && editTail == editBtm
    val insertMode: Boolean,  // textFlags 0x89F5 bit4: true = insert, false = overwrite
    val cursorOffset: Int,    // editCursor - editTop  (byte offset into [tokens])
    val length: Int,          // total logical byte length
    val tokens: ByteArray,    // [editTop,editCursor) ++ [editTail,editBtm)
) {
    companion object {
        private const val TAG = "RetroCalc TiHomeEditorState"
        val UNAVAILABLE = TiHomeEditorState(false, false, false, false, 0, 0, ByteArray(0))

        /** Live read. Never throws - any JNI/parse failure -> [UNAVAILABLE]. */
        fun read(): TiHomeEditorState {
            val raw = try {
                TilemJniBridge.readTiHomeEditorState()
            } catch (t: Throwable) {
                Log.e(TAG, "readTiHomeEditorState threw", t)
                return UNAVAILABLE
            }
            if (raw.size < 8 || (raw[0].toInt() and 0xFF) != 1) return UNAVAILABLE
            fun u8(i: Int) = raw[i].toInt() and 0xFF
            fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
            val flags = u8(1)
            val available = (flags and 0x01) != 0
            if (!available) return UNAVAILABLE
            val homeOk = (flags and 0x02) != 0
            val empty = (flags and 0x04) != 0
            val insertMode = (flags and 0x08) != 0
            val cursorOffset = u16(2)
            val length = u16(4)
            val tokenLen = u16(6)
            val tokens =
                if (tokenLen in 1..(raw.size - 8)) raw.copyOfRange(8, 8 + tokenLen)
                else ByteArray(0)
            return TiHomeEditorState(available, homeOk, empty, insertMode, cursorOffset, length, tokens)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TiHomeEditorState) return false
        return available == other.available && homeOk == other.homeOk && empty == other.empty &&
            insertMode == other.insertMode && cursorOffset == other.cursorOffset &&
            length == other.length && tokens.contentEquals(other.tokens)
    }

    override fun hashCode(): Int {
        var r = available.hashCode()
        r = 31 * r + homeOk.hashCode(); r = 31 * r + empty.hashCode()
        r = 31 * r + insertMode.hashCode(); r = 31 * r + cursorOffset
        r = 31 * r + length; r = 31 * r + tokens.contentHashCode()
        return r
    }
}
