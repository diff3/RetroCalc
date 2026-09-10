package com.retrocalc.app.util

/**
 * TI-83+/84+ TI-BASIC **token** -> Unicode/plain-text detokeniser.
 *
 * Input is the raw token byte stream as it sits in the calculator's edit buffer
 * or in a program/expression variable (see
 * [com.retrocalc.app.jni.TilemJniBridge.readEditBuffer]). This is NOT the
 * large-font display character set that [LcdGlyphs] deals with - the two are
 * unrelated byte->glyph mappings. Tokens are 1 byte, except for a fixed set of
 * lead bytes that consume one more byte (matrices, lists, Y-vars, pics, GDBs,
 * strings, and the $BB / $EF function pages).
 *
 * Coverage is deliberately partial and honest: every byte we are not sure of is
 * emitted verbatim as a "bracket-dollar-XX" marker such as the literal text
 * `$XX` in square brackets (two hex digits become four for a two-byte token) and
 * also reported in Result.unknown, so a caller can log it and/or fall back to
 * the pixel decoder rather than paste something subtly wrong.
 *
 * Known gaps / approximations (2026-09-05):
 *  - MathPrint 2D templates (EF 2E n/d, EF 2F Un/d, summation/log-base
 *    templates, ...) are emitted as their flat token name only; the 2D operand
 *    layout is not reconstructed. A MathPrint fraction copies as "n/d", not
 *    "1/2". Needs dedicated template handling (a later step).
 *  - The graph/draw command block (84-92, 98-AA) is only partially filled;
 *    these almost never occur in a home-screen expression.
 *  - Statistics / window variables (62 xx, 63 xx) fall back to a marker.
 *  - 71 "-" (subtract) and B0 "(-)" (negate) both render as "-"; they are
 *    distinguished only by position on the calculator.
 *  - 3B renders as U+1D07 (small capital E, the scientific-notation E).
 *  - F1 (xth root) renders as U+02E3 U+221A ("x root").
 */
object TiTokens {

    class Result(
        // Detokenised text; unknown tokens appear as bracketed hex markers.
        val text: String,
        // Every distinct unknown-token marker encountered, e.g. the text [$EF9A].
        val unknown: List<String>,
        // Number of tokens consumed (1 per token, not per byte).
        val tokenCount: Int,
    )

    fun detokenize(bytes: ByteArray): String = decode(bytes).text

    fun decode(bytes: ByteArray): Result {
        val sb = StringBuilder()
        val unknown = LinkedHashSet<String>()
        var tokens = 0
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            // NUL padding around / after the real entry - skip, don't count.
            if (b == 0x00) { i++; continue }

            val lead = TWO[b]
            if (lead != null && i + 1 < bytes.size) {
                val b2 = bytes[i + 1].toInt() and 0xFF
                val s = lead(b2)
                tokens++
                if (s != null) sb.append(s)
                else "[\$%02X%02X]".format(b, b2).also { sb.append(it); unknown += it }
                i += 2
                continue
            }

            val one = ONE[b]
            tokens++
            if (one != null) sb.append(one)
            else "[\$%02X]".format(b).also { sb.append(it); unknown += it }
            i++
        }
        return Result(sb.toString(), unknown.toList(), tokens)
    }

    // --- one-byte tokens -----------------------------------------------------

    private val ONE: Map<Int, String> = buildMap<Int, String> {
        put(0x01, "▸DMS"); put(0x02, "▸Dec"); put(0x03, "▸Frac")
        put(0x04, "→")                                   // STO
        put(0x06, "["); put(0x07, "]"); put(0x08, "{"); put(0x09, "}")
        put(0x0B, "°")                                   // degree
        put(0x0C, "⁻¹")                             // ^-1
        put(0x0D, "²")                                   // squared
        put(0x0E, "ᵀ")                                   // transpose T
        put(0x0F, "³")                                   // cubed
        put(0x10, "("); put(0x11, ")")
        put(0x12, "round("); put(0x13, "pxl-Test(")
        put(0x14, "augment("); put(0x15, "rowSwap(")
        put(0x16, "row+("); put(0x17, "*row("); put(0x18, "*row+(")
        put(0x19, "max("); put(0x1A, "min(")
        put(0x1B, "R▸Pr("); put(0x1C, "R▸Pθ(")
        put(0x1D, "P▸Rx("); put(0x1E, "P▸Ry(")
        put(0x1F, "median("); put(0x20, "randM(")
        put(0x21, "mean("); put(0x22, "solve("); put(0x23, "seq(")
        put(0x24, "fnInt("); put(0x25, "nDeriv(")
        put(0x27, "fMin("); put(0x28, "fMax(")
        put(0x29, " "); put(0x2A, "\""); put(0x2B, ","); put(0x2C, "i"); put(0x2D, "!")
        put(0x3A, "."); put(0x3B, "ᴇ")                   // scientific E
        put(0x3C, " or "); put(0x3D, " xor "); put(0x3E, ":"); put(0x3F, "\n")
        put(0x40, " and ")
        put(0x5B, "θ")                                   // theta
        put(0x5F, "prgm")
        put(0x64, "Radian"); put(0x65, "Degree")
        put(0x66, "Normal"); put(0x67, "Sci"); put(0x68, "Eng"); put(0x69, "Float")
        put(0x6A, "="); put(0x6B, "<"); put(0x6C, ">")
        put(0x6D, "≤"); put(0x6E, "≥"); put(0x6F, "≠")
        put(0x70, "+"); put(0x71, "-"); put(0x72, "Ans")
        put(0x73, "Fix "); put(0x74, "Horiz "); put(0x75, "Full")
        put(0x76, "Func"); put(0x77, "Param"); put(0x78, "Polar"); put(0x79, "Seq")
        put(0x7A, "IndpntAuto"); put(0x7B, "IndpntAsk")
        put(0x7C, "DependAuto"); put(0x7D, "DependAsk")
        put(0x82, "*"); put(0x83, "/")
        put(0x84, "Trace"); put(0x85, "ClrDraw")
        put(0x86, "ZStandard"); put(0x87, "ZTrig"); put(0x88, "ZBox")
        put(0x89, "Zoom In"); put(0x8A, "Zoom Out"); put(0x8B, "ZSquare")
        put(0x8C, "ZInteger"); put(0x8D, "ZPrevious"); put(0x8E, "ZDecimal")
        put(0x8F, "ZoomStat"); put(0x90, "ZoomRcl"); put(0x91, "PrintScreen")
        put(0x92, "ZoomSto"); put(0x93, "Text(")
        put(0x94, " nPr "); put(0x95, " nCr ")
        put(0x96, "FnOn "); put(0x97, "FnOff ")
        put(0x98, "StorePic "); put(0x99, "RecallPic ")
        put(0x9A, "StoreGDB "); put(0x9B, "RecallGDB ")
        put(0x9C, "Line("); put(0x9D, "Vertical ")
        put(0x9E, "Pt-On("); put(0x9F, "Pt-Off("); put(0xA0, "Pt-Change(")
        put(0xA1, "Pxl-On("); put(0xA2, "Pxl-Off("); put(0xA3, "Pxl-Change(")
        put(0xA4, "Shade("); put(0xA5, "Circle("); put(0xA6, "Horizontal ")
        put(0xA7, "Tangent("); put(0xA8, "DrawInv "); put(0xA9, "DrawF ")
        put(0xAB, "rand"); put(0xAC, "π"); put(0xAD, "getKey")
        put(0xAE, "'"); put(0xAF, "?")
        put(0xB0, "-")                                        // (-) negate
        put(0xB1, "int("); put(0xB2, "abs("); put(0xB3, "det(")
        put(0xB4, "identity("); put(0xB5, "dim("); put(0xB6, "sum(")
        put(0xB7, "prod("); put(0xB8, "not("); put(0xB9, "iPart("); put(0xBA, "fPart(")
        put(0xBC, "√(")                                  // sqrt(
        put(0xBD, "³√(")                            // cube root(
        put(0xBE, "ln("); put(0xBF, "e^(")
        put(0xC0, "log("); put(0xC1, "10^(")
        put(0xC2, "sin("); put(0xC3, "sin⁻¹(")
        put(0xC4, "cos("); put(0xC5, "cos⁻¹(")
        put(0xC6, "tan("); put(0xC7, "tan⁻¹(")
        put(0xC8, "sinh("); put(0xC9, "sinh⁻¹(")
        put(0xCA, "cosh("); put(0xCB, "cosh⁻¹(")
        put(0xCC, "tanh("); put(0xCD, "tanh⁻¹(")
        put(0xCE, "If "); put(0xCF, "Then"); put(0xD0, "Else")
        put(0xD1, "While "); put(0xD2, "Repeat "); put(0xD3, "For(")
        put(0xD4, "End"); put(0xD5, "Return"); put(0xD6, "Lbl "); put(0xD7, "Goto ")
        put(0xD8, "Pause "); put(0xD9, "Stop"); put(0xDA, "IS>("); put(0xDB, "DS<(")
        put(0xDC, "Input "); put(0xDD, "Prompt "); put(0xDE, "Disp ")
        put(0xDF, "DispGraph"); put(0xE0, "Output("); put(0xE1, "ClrHome")
        put(0xE2, "Fill("); put(0xE3, "SortA("); put(0xE4, "SortD(")
        put(0xE5, "DispTable"); put(0xE6, "Menu("); put(0xE7, "Send("); put(0xE8, "Get(")
        put(0xE9, "PlotsOn "); put(0xEA, "PlotsOff ")
        put(0xEB, "ℓ")                                   // list mark
        put(0xEC, "Plot1("); put(0xED, "Plot2("); put(0xEE, "Plot3(")
        put(0xF0, "^")
        put(0xF1, "ˣ√")                             // xth root
        put(0xF2, "1-Var Stats "); put(0xF3, "2-Var Stats ")
        put(0xF4, "LinReg(a+bx) "); put(0xF5, "ExpReg "); put(0xF6, "LnReg ")
        put(0xF7, "PwrReg "); put(0xF8, "Med-Med "); put(0xF9, "QuadReg ")
        put(0xFA, "ClrList "); put(0xFB, "ClrTable"); put(0xFC, "Histogram")
        put(0xFD, "xyLine"); put(0xFE, "Scatter"); put(0xFF, "LinReg(ax+b) ")
        // digits and capital letters are their own literal characters
        for (d in 0x30..0x39) put(d, ('0' + (d - 0x30)).toString())
        for (c in 0x41..0x5A) put(c, ('A' + (c - 0x41)).toString())
    }

    // --- two-byte tokens (lead byte -> second byte resolver) ----------------

    private val TWO: Map<Int, (Int) -> String?> = buildMap<Int, (Int) -> String?> {
        put(0x5C) { b2 -> if (b2 in 0x00..0x09) "[${('A' + b2)}]" else null }        // matrices
        put(0x5D) { b2 ->                                                             // lists
            when (b2) {
                in 0x00..0x05 -> "L${b2 + 1}"
                0x09 -> "L0"
                0x40 -> "IDList"
                else -> null
            }
        }
        put(0x5E) { b2 -> when (b2) {                                                 // Y=, param, polar, seq
            in 0x10..0x18 -> "Y${b2 - 0x10 + 1}"
            0x19 -> "Y0"
            in 0x40..0x45 -> "r${b2 - 0x40 + 1}"
            0x80 -> "u"; 0x81 -> "v"; 0x82 -> "w"
            else -> null
        } }
        put(0x60) { b2 -> if (b2 == 0x09) "Pic0" else if (b2 in 0x00..0x08) "Pic${b2 + 1}" else null }
        put(0x61) { b2 -> if (b2 == 0x09) "GDB0" else if (b2 in 0x00..0x08) "GDB${b2 + 1}" else null }
        put(0xAA) { b2 -> if (b2 == 0x09) "Str0" else if (b2 in 0x00..0x08) "Str${b2 + 1}" else null }
        put(0xBB) { b2 -> when (b2) {
            in 0xB0..0xC9 -> ('a' + (b2 - 0xB0)).toString()                           // lowercase a..z
            0x31 -> "e"                                                               // Euler's number (BB 31)
            0x08 -> "lcm("; 0x09 -> "gcd("; 0x0C -> "sub("
            0x0D -> "stdDev("; 0x0E -> "variance("; 0x0F -> "inString("
            0x10 -> "normalcdf("; 0x11 -> "invNorm("; 0x12 -> "tcdf("
            0x1F -> "randInt("
            0x4A -> "conj("; 0x4B -> "real("; 0x4C -> "imag("; 0x4D -> "angle("
            0x4E -> "cumSum("; 0x4F -> "expr("; 0x50 -> "length("
            else -> null
        } }
        put(0xEF) { b2 -> when (b2) {                                                 // newer 84+ / MathPrint
            0x00 -> "setDate("; 0x01 -> "setTime("; 0x02 -> "checkTmr("
            0x03 -> "setDtFmt("; 0x04 -> "setTmFmt("; 0x05 -> "timeCnv("
            0x06 -> "dayOfWk("; 0x07 -> "getDtStr("; 0x08 -> "getTmStr("
            0x09 -> "getDate"; 0x0A -> "getTime"; 0x0B -> "startTmr"
            0x0C -> "getDtFmt"; 0x0D -> "getTmFmt"; 0x0E -> "isClockOn"
            0x0F -> "ClockOff"; 0x10 -> "ClockOn"
            0x13 -> "invT("; 0x17 -> "χ²GOF-Test("
            0x2E -> "n/d"; 0x2F -> "Un/d"                                             // MathPrint templates (flat)
            0x31 -> "▸F◄▸D"
            0x34 -> "logBASE("; 0x35 -> "logBASE("
            0x36 -> "∑("                                                         // summation template (flat)
            0x38 -> "randIntNoRep("
            0x3A -> "MATHPRINT "; 0x3B -> "CLASSIC "
            else -> null
        } }
    }
}
