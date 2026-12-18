package com.appevol.agentsterm.ui.theme

/**
 * The app themes the user can pick in Settings. [storageKey] is what gets persisted, so keep it
 * stable.
 */
enum class AppThemeId(val storageKey: String) {
    /** Retro desktop look: blue gradient title bars, beige windows, squared-off controls. */
    RETRO_DESKTOP("retro_desktop"),

    /** The original dark palette. */
    MIDNIGHT("midnight"),

    /** The original light palette. */
    DAYLIGHT("daylight"),

    /** Green phosphor on black, set in a monospaced font, like an old CRT terminal. */
    HACKING_90S("hacking_90s"),

    /** An inked comic page: aged paper, bold black outlines, halftone dots and ink splatters. */
    COMIC("comic"),

    /** A brass workshop: parchment panels in riveted frames, gears, and an airship overhead. */
    STEAMPUNK("steampunk"),

    /** Frosted, see-through panels over a night sky lit by violet and blue lights. */
    NIGHT_GLASS("night_glass"),

    /** Evergreen winter night with holly crimson, candlelight gold, fairy lights and snow. */
    CHRISTMAS("christmas"),

    /** Sunlit English garden afternoon tea: porcelain cream, sage green, dusty rose and gilt. */
    GARDEN_TEA("garden_tea"),

    /** [DAYLIGHT] or [MIDNIGHT], following the phone's dark mode setting. */
    SYSTEM("system");

    companion object {
        val Default = RETRO_DESKTOP

        fun fromStorageKey(key: String?): AppThemeId =
            entries.firstOrNull { it.storageKey == key } ?: Default
    }
}
