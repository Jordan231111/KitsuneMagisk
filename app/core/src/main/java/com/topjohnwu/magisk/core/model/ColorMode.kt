package com.topjohnwu.magisk.core.model

enum class ColorMode(val value: Int) {
    MONET_SYSTEM(0),
    MONET_LIGHT(1),
    MONET_DARK(2),
    SYSTEM(3),
    LIGHT(4),
    DARK(5);

    val isMonet: Boolean
        get() = value in 0..2

    fun isDark(systemDark: Boolean): Boolean = when (this) {
        MONET_LIGHT, LIGHT -> false
        MONET_DARK, DARK -> true
        MONET_SYSTEM, SYSTEM -> systemDark
    }

    val appearanceIndex: Int
        get() = when (this) {
            MONET_SYSTEM, SYSTEM -> 0
            MONET_LIGHT, LIGHT -> 1
            MONET_DARK, DARK -> 2
        }

    companion object {
        fun fromValue(value: Int): ColorMode {
            return entries.firstOrNull { it.value == value } ?: MONET_SYSTEM
        }

        fun forAppearance(index: Int, monet: Boolean): ColorMode = when (index) {
            1 -> if (monet) MONET_LIGHT else LIGHT
            2 -> if (monet) MONET_DARK else DARK
            else -> if (monet) MONET_SYSTEM else SYSTEM
        }
    }
}
