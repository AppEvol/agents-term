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

    /** Neo-Tokyo obsidian panels with chamfered neon cyan and magenta HUD framing. */
    CYBERPUNK("cyberpunk"),

    /** Evergreen winter night with holly crimson, candlelight gold, fairy lights and snow. */
    CHRISTMAS("christmas"),

    /** Sunlit English garden afternoon tea: porcelain cream, sage green, dusty rose and gilt. */
    GARDEN_TEA("garden_tea"),

    /** Sun-baked resort plaster, deep peacock emerald, terracotta, antique gold and white lotus. */
    VACATION("vacation"),

    /**
     * Moody chiaroscuro Renaissance gallery: smoked umber, oxblood velvet, vermilion and antique
     * gold.
     */
    FEVER_MUSEUM("fever_museum"),

    /**
     * Haussmann limestone, Parisian Plaque-de-Rue enamel navy, café bordeaux-rouge, bouquiniste
     * green and champagne brass.
     */
    PARIS("paris"),

    /** Abyssal indigo and wisteria halftone jellyfish with glowing square tiles. */
    HALFTONE_JELLYFISH_DARK("halftone_jellyfish_dark"),

    /** Porcelain white and deep violet halftone jellyfish with crisp square tiles. */
    HALFTONE_JELLYFISH_LIGHT("halftone_jellyfish_light"),

    /** [DAYLIGHT] or [MIDNIGHT], following the phone's dark mode setting. */
    SYSTEM("system");

    companion object {
        private const val LEGACY_NIGHT_GLASS_KEY = "night_glass"

        val Default = RETRO_DESKTOP

        fun fromStorageKey(key: String?): AppThemeId =
            when (key) {
                LEGACY_NIGHT_GLASS_KEY -> CYBERPUNK
                else -> entries.firstOrNull { it.storageKey == key } ?: Default
            }
    }
}
