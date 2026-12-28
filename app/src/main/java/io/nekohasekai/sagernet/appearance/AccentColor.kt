package io.nekohasekai.sagernet.appearance

import java.util.Locale

internal object AccentColor {
    private val hex = Regex("#[0-9a-fA-F]{6}")

    fun parse(input: String): Int? =
        input.trim().takeIf(hex::matches)?.drop(1)?.toInt(16)?.or(0xFF shl 24)

    fun format(color: Int): String = String.format(Locale.ROOT, "#%06X", color and 0xFFFFFF)
}
