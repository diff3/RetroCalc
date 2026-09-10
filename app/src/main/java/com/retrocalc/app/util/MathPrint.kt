package com.retrocalc.app.util

/**
 * Read-only lineariser for MathPrint 2D templates on TI-84+ SE OS 2.55MP.
 *
 * Scope (only): exponent `EF 2A`, radical `EF 27`, the implicit-base powers
 * `EF 25` (`e^`) and `EF 26` (`10^`), shared close `EF 2D`, and these nested
 * recursively. Fractions (`EF 1E` / `EF 20`) and every other `EF` template are
 * unsupported -> [linearize] returns null (strict fail).
 *
 * `EF 25` / `EF 26` share the exact node layout of `EF 2A`; only the rendered
 * base differs (`e` / `10`, implicit - not a token before the template).
 *
 * Node format (RE-verified, 2 boots byte-identical):
 * ```
 *   id   : u16 @ +0   = ref + 1
 *   clen : u16 @ +17
 *   data : @ +19, clen bytes   (classic tokens, may hold nested EF templates)
 *   stride = 19 + clen          (nodes contiguous from editCursor, depth-first)
 * ```
 * `<ref>` is a serial id (not an address); resolved by scanning the blob for the
 * node whose `id == ref + 1`.
 */
object MathPrint {

    private const val MAX_DEPTH = 12
    private const val MAX_NODES = 64
    private const val MAX_OUT = 512
    private const val NODE_HDR = 19
    private const val MAX_CLEN = 300

    private class Fail(val why: String) : Exception(why)

    private fun hex(b: ByteArray, from: Int = 0, to: Int = b.size): String =
        (from until minOf(to, b.size)).joinToString(" ") { "%02X".format(b[it].toInt() and 0xFF) }

    /** Linearised text, or null if unsupported/malformed. */
    fun linearize(editBytes: ByteArray, gapBytes: ByteArray): String? {
        return try {
            val sb = StringBuilder()
            render(editBytes, gapBytes, 0, HashSet(), sb)
            val s = sb.toString()
            when {
                s.isBlank() -> null
                s.contains("[$") -> null
                else -> s
            }
        } catch (e: Fail) {
            null
        }
    }

    private fun u16(b: ByteArray, i: Int): Int {
        if (i < 0 || i + 1 >= b.size) throw Fail("u16 OOB at $i (size ${b.size})")
        return (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    }

    /** Content bytes of the node whose id == ref+1. */
    private fun nodeContent(
        gap: ByteArray, ref: Int, visitedIds: HashSet<Int>,
    ): ByteArray {
        val wantId = (ref + 1) and 0xFFFF
        var p = 0
        var scanned = 0
        var found: ByteArray? = null
        val seenOffsets = HashSet<Int>()
        while (p + NODE_HDR <= gap.size && scanned < MAX_NODES) {
            if (!seenOffsets.add(p)) break
            val id = u16(gap, p)
            if (id == 0) break
            val clen = u16(gap, p + 17)
            if (clen <= 0 || clen > MAX_CLEN) break
            val end = p + NODE_HDR + clen
            if (end > gap.size) break
            if (id == wantId) {
                if (found != null) throw Fail("ref 0x${"%04X".format(ref)} matched >1 node")
                if (!visitedIds.add(id)) throw Fail("node-id cycle 0x${"%04X".format(id)}")
                found = gap.copyOfRange(p + NODE_HDR, end)
            }
            p = end
            scanned++
        }
        return found ?: throw Fail("ref 0x${"%04X".format(ref)} (wantId 0x${"%04X".format(wantId)}) matched no node (scanned $scanned)")
    }

    private fun render(
        toks: ByteArray, gap: ByteArray, depth: Int,
        visitedIds: HashSet<Int>, sb: StringBuilder,
    ) {
        if (depth > MAX_DEPTH) throw Fail("recursion depth > $MAX_DEPTH")
        if (sb.length > MAX_OUT) throw Fail("output > $MAX_OUT")

        val plain = ArrayList<Byte>()
        fun flushPlain() {
            if (plain.isEmpty()) return
            val res = TiTokens.decode(plain.toByteArray())
            if (res.unknown.isNotEmpty())
                throw Fail("plain token(s) ${res.unknown} in [${hex(plain.toByteArray())}]")
            sb.append(res.text)
            plain.clear()
        }

        var i = 0
        while (i < toks.size) {
            val b = toks[i].toInt() and 0xFF
            if (b == 0xEF) {
                if (i + 5 >= toks.size) throw Fail("truncated EF template at $i (len ${toks.size})")
                val kind = toks[i + 1].toInt() and 0xFF
                if (kind == 0x2D) { i += 2; continue }
                val close = toks[i + 4].toInt() and 0xFF
                val end = toks[i + 5].toInt() and 0xFF
                // Supported kinds: 2A exponent, 27 radical, 25 e^, 26 10^.
                // Everything else (fractions, logBASE, summation, ...) -> strict
                // fail so the caller uses the LCD fallback rather than guessing.
                val supported = kind == 0x2A || kind == 0x27 || kind == 0x25 || kind == 0x26
                if (!supported || close != 0xEF || end != 0x2D)
                    throw Fail("unsupported/malformed EF template: EF ${"%02X".format(kind)} .. " +
                            "${"%02X".format(close)} ${"%02X".format(end)} at $i")

                flushPlain()
                val ref = (toks[i + 2].toInt() and 0xFF) or ((toks[i + 3].toInt() and 0xFF) shl 8)
                val content = nodeContent(gap, ref, visitedIds)
                val inner = StringBuilder()
                render(content, gap, depth + 1, visitedIds, inner)
                val innerS = inner.toString()
                when (kind) {
                    0x27 -> {
                        // Radical: emit exactly one pair of parens. A recalled
                        // MathPrint history entry stores the radicand already
                        // "(...)"-wrapped ([10 .. 11]); the live edit buffer
                        // stores it bare. Strip one enclosing pair if present so
                        // both give √(25), not √((25)).
                        sb.append('√').append('(').append(stripOuterParens(innerS)).append(')')
                    }
                    else -> {
                        // Exponent (2A) and the implicit-base powers e^ (25) /
                        // 10^ (26). 25/26 prepend their implicit base; 2A's base
                        // is the plain token(s) already emitted before this
                        // template. All three share the exponent-parens rule.
                        if (kind == 0x25) sb.append('e')
                        else if (kind == 0x26) sb.append("10")
                        sb.append('^')
                        if (needsParens(innerS)) sb.append('(').append(innerS).append(')')
                        else sb.append(innerS)
                    }
                }
                i += 6
            } else {
                plain.add(toks[i])
                i++
            }
        }
        flushPlain()
    }

    /** Remove one fully-enclosing `(` .. `)` pair (the `(` at index 0 matching
     *  the `)` at the end): `"(25)"` -> `"25"`, `"(X^2+1)"` -> `"X^2+1"`.
     *  `"(a)(b)"` and `"(a)+(b)"` are left untouched. Radical branch only. */
    private fun stripOuterParens(s: String): String {
        if (s.length < 2 || s.first() != '(' || s.last() != ')') return s
        var depth = 0
        for (i in s.indices) {
            when (s[i]) { '(' -> depth++; ')' -> depth-- }
            if (depth == 0 && i < s.length - 1) return s   // pair closed early
        }
        return s.substring(1, s.length - 1)
    }

    /** True if an exponent body needs its own parentheses: a binary operator at
     *  paren-depth 0 (`X^2+1` -> `X^(2+1)`). `(2+Y)` keeps its own parens;
     *  `2` / `Y` get none. */
    private fun needsParens(s: String): Boolean {
        var depth = 0
        for (c in s) when (c) {
            '(' -> depth++
            ')' -> depth--
            '+', '-', '*', '/', '^' -> if (depth == 0) return true
        }
        return false
    }
}
