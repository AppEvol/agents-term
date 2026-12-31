package com.appevol.agentsterm.ui.theme

import androidx.compose.ui.graphics.Color

// AgentsTerm Obsidian-Slate + Electric Cobalt & Emerald Palette
internal val AgentsTermBlue = Color(0xFF4F8CFF)
internal val AgentsTermBlueSoft = Color(0xFF8AB4F8)
internal val AgentsTermPurple = Color(0xFF9E7BFF)
internal val AgentsTermAmber = Color(0xFFF5A623)
internal val AgentsTermEmerald = Color(0xFF34D399)
internal val AgentsTermRed = Color(0xFFEF5350)
internal val AgentsTermIdleSlate = Color(0xFF7B8794)

// Dark surfaces
internal val DarkBackground = Color(0xFF0B0F17)
internal val DarkSurface = Color(0xFF111722)
internal val DarkSurfaceVariant = Color(0xFF1B2333)
internal val DarkSurfaceContainerLowest = Color(0xFF070A10)
internal val DarkSurfaceContainerLow = Color(0xFF141C2A)
internal val DarkSurfaceContainer = Color(0xFF1B2538)
internal val DarkSurfaceContainerHigh = Color(0xFF243048)
internal val DarkSurfaceContainerHighest = Color(0xFF2E3C58)
internal val DarkOnSurface = Color(0xFFE8EEF8)
internal val DarkOnSurfaceVariant = Color(0xFFA5B3CC)
internal val DarkOutline = Color(0xFF4D608A)
internal val DarkOutlineVariant = Color(0xFF34435F)
internal val MidnightActionStart = Color(0xFF2F6FEB)
internal val MidnightActionEnd = Color(0xFF2563EB)
internal val MidnightActionBorder = Color(0xFF60A5FA)
internal val MidnightInkDisabled = Color(0xFF8D9BB6)
internal val DarkPrimaryContainer = Color(0xFF1A3358)
internal val DarkOnPrimaryContainer = Color(0xFFD6E6FF)
internal val DarkSecondaryContainer = Color(0xFF2A1F4A)
internal val DarkOnSecondaryContainer = Color(0xFFE7DEFF)

// Light surfaces
internal val LightPrimary = Color(0xFF1D4ED8)
internal val LightPrimaryContainer = Color(0xFFDBEAFE)
internal val LightOnPrimaryContainer = Color(0xFF1E3A8A)
internal val LightSecondary = Color(0xFF6D28D9)
internal val LightSecondaryContainer = Color(0xFFEDE9FE)
internal val LightOnSecondaryContainer = Color(0xFF4C1D95)
internal val LightTertiary = Color(0xFF059669)
internal val LightBackground = Color(0xFFF6F8FC)
internal val LightSurface = Color(0xFFFFFFFF)
internal val LightSurfaceVariant = Color(0xFFEEF2F8)
internal val LightSurfaceContainerLowest = Color(0xFFF1F5F9)
internal val LightSurfaceContainerLow = Color(0xFFF3F6FB)
internal val LightSurfaceContainer = Color(0xFFFFFFFF)
internal val LightSurfaceContainerHigh = Color(0xFFE6ECF4)
internal val LightSurfaceContainerHighest = Color(0xFFD5DFEC)
internal val LightOnSurface = Color(0xFF0F172A)
internal val LightOnSurfaceVariant = Color(0xFF475569)
internal val LightOutline = Color(0xFF94A3B8)
internal val LightOutlineVariant = Color(0xFFD2DBE6)
internal val LightError = Color(0xFFDC2626)
internal val DaylightInkDisabled = Color(0xFF5B6A80)
internal val DaylightShadow = Color(0xFF3B5B92)

// The drawer's header card fades from white to a wash of the accent.
internal val DaylightHeaderTop = Color(0xFFFFFFFF)
internal val DaylightHeaderBottom = Color(0xFFEAF2FF)
internal val DaylightHeaderEdge = Color(0xFFBFD3F5)

// Connect hero: a glass hex core and circuit traces on a pale ground.
internal val DaylightHeroGround = Color(0xFFF7FAFF)
internal val DaylightHeroGroundBlue = Color(0xFFE4EEFF)
internal val DaylightHeroGroundMint = Color(0xFFDDF5EC)
internal val DaylightHeroBlue = Color(0xFF3B74E8)
internal val DaylightHeroEmerald = Color(0xFF10A574)

// Semantic colors tuned for the light palette, where the dark palette's pastels wash out.
internal val LightInfo = Color(0xFF1D4ED8)
internal val LightSuccess = Color(0xFF047857)
internal val LightWarning = Color(0xFFB45309)
internal val LightAccent = Color(0xFF6D28D9)
internal val LightIdle = Color(0xFF64748B)

// Retro Desktop palette: blue title bars over beige window chrome.
internal val RetroBlue = Color(0xFF0054E3)
internal val RetroNavy = Color(0xFF0A246A)
internal val RetroSelection = Color(0xFF316AC5)
internal val RetroSelectionSoft = Color(0xFFC1D2EE)
internal val RetroSelectionEdge = Color(0xFF7DA2CE)
internal val RetroBeige = Color(0xFFECE9D8)
internal val RetroBeigeLight = Color(0xFFF7F5EC)
internal val RetroBeigeDeep = Color(0xFFE2DEC9)
internal val RetroBeigeDeeper = Color(0xFFD6D1BA)
internal val RetroBeigeShadow = Color(0xFFACA899)
internal val RetroGroupBorder = Color(0xFFD0D0BF)
internal val RetroInputBorder = Color(0xFF7F9DB9)
internal val RetroInk = Color(0xFF000000)
internal val RetroInkMuted = Color(0xFF4A473A)
internal val RetroInkDisabled = Color(0xFF6E6A5C)
internal val RetroGroupTitle = Color(0xFF0046D5)
internal val RetroGreen = Color(0xFF1F7A16)
internal val RetroOrange = Color(0xFFA85400)
internal val RetroRed = Color(0xFFC4210F)
internal val RetroPurple = Color(0xFF6B3FA0)
internal val RetroIdle = Color(0xFF7A7868)
internal val RetroTooltip = Color(0xFFFFFFE1)

// The Retro title bar: a bright highlight along the top edge, a long mid-blue body, and a dark lip
// along the bottom edge.
internal val RetroTitleBarBands =
    BandedGradient(
        0.00f to Color(0xFF0997FF),
        0.08f to Color(0xFF0053EE),
        0.40f to Color(0xFF0050EE),
        0.88f to Color(0xFF0060F5),
        0.93f to Color(0xFF0060F5),
        0.95f to Color(0xFF0057F0),
        0.96f to Color(0xFF003DD7),
        1.00f to Color(0xFF003DD7),
    )

// For thumbnails too small to show the bands.
internal val RetroTitleBarFallbackColors = listOf(Color(0xFF0053EE), Color(0xFF0060F5))
internal val RetroTitleTextShadow = Color(0xFF0F1089)
internal val RetroOnTitleBarMuted = Color(0xFFEAF1FF)

// Caption buttons (minimize, maximize) on the title bar.
internal val RetroCaptionButtonColors =
    listOf(Color(0xFF6BA5FF), Color(0xFF2A6CEC), Color(0xFF1A4BC4))

// The red close button, and the frame around a window.
internal val RetroCloseButtonColors =
    listOf(Color(0xFFF1A689), Color(0xFFD5462A), Color(0xFFB02A12))
internal val RetroWindowFrame = Color(0xFF0855DD)
internal val RetroWindowFrameEdge = Color(0xFF001EA0)

// The light and shaded sides of the bevel just inside a raised control's border, and the shade
// along
// the top of a sunken one.
internal val RetroBevelLight = Color.White
internal val RetroBevelShade = Color(0xFFC9C3B2)
internal val RetroStartBevelLight = Color(0xFF9AD694)
internal val RetroStartBevelShade = Color(0xFF184A15)
internal val RetroSunkenShade = Color(0xFF93AEDC)
internal val RetroFieldShade = Color(0xFFD9E0E8)

// Push buttons: a white-to-warm-grey face inside a navy border.
internal val RetroButtonBorder = Color(0xFF003C74)
internal val RetroButtonBorderDisabled = Color(0xFFC9C7BA)
internal val RetroButtonFaceBands =
    BandedGradient(0.00f to Color.White, 0.86f to Color(0xFFECEBE5), 1.00f to Color(0xFFD8D0C4))
internal val RetroButtonPressedBands =
    BandedGradient(
        0.00f to Color(0xFFCDCAC3),
        0.08f to Color(0xFFE3E3DB),
        0.94f to Color(0xFFE5E5DE),
        1.00f to Color(0xFFF2F2F1),
    )
internal val RetroButtonFaceDisabled = Color(0xFFF5F4EA)

// The ring inside the default button of a dialog.
internal val RetroDefaultRingColors =
    listOf(Color(0xFFCEE7FF), Color(0xFFBCD4F6), Color(0xFF89ADE4))

// Check boxes and radio buttons.
internal val RetroCheckBorder = Color(0xFF1D5281)
internal val RetroCheckBorderDisabled = Color(0xFFCAC8BB)
internal val RetroCheckFaceColors = listOf(Color(0xFFDCDCD7), Color.White)
internal val RetroCheckMark = Color(0xFF21A121)

// The Start button.
internal val RetroStartGreen = Color(0xFF32822F)
internal val RetroStartBands =
    BandedGradient(
        0.00f to Color(0xFF66B362),
        0.08f to Color(0xFF348731),
        0.50f to Color(0xFF2E7D2C),
        0.90f to Color(0xFF266D24),
        1.00f to Color(0xFF1E571B),
    )
internal val RetroStartBorder = Color(0xFF1E5A1A)
internal val RetroStartTextShadow = Color(0xFF1B4D16)

// Tab controls: the selected tab wears an orange cap.
internal val RetroTabBorder = Color(0xFF91A7B4)
internal val RetroTabPageBorder = Color(0xFF919B9C)
internal val RetroTabPage = Color(0xFFFCFCFE)
internal val RetroTabFaceBands =
    BandedGradient(
        0.00f to Color.White,
        0.26f to Color(0xFFFAFAF9),
        0.95f to Color(0xFFF0F0EA),
        1.00f to Color(0xFFECEBE5),
    )
internal val RetroTabCapEdge = Color(0xFFE68B2C)
internal val RetroTabCap = Color(0xFFFFC73C)

// The drawer's header card, after the Explorer task pane: a pale blue panel with navy lettering, so
// only the title bar is saturated blue. Its status colors are a shade deeper than on white.
internal val RetroTaskHeaderColors = listOf(Color.White, Color(0xFFC6D3F7))
internal val RetroTaskHeaderBands =
    BandedGradient(
        0.00f to RetroTaskHeaderColors.first(),
        0.36f to Color(0xFFE6ECFC),
        1.00f to RetroTaskHeaderColors.last(),
    )
internal val RetroTaskHeaderMuted = Color(0xFF3A4C80)
internal val RetroTaskInfo = Color(0xFF0046C0)
internal val RetroTaskSuccess = Color(0xFF17610F)
internal val RetroTaskWarning = Color(0xFF8A4300)
internal val RetroTaskDanger = Color(0xFFA81B0C)
internal val RetroTaskIdle = Color(0xFF5F6480)

// The sky and hills of the retro backdrop.
internal val RetroSkyColors = listOf(Color(0xFF1D58C6), Color(0xFF4A90EA), Color(0xFFC4E2FB))
internal val RetroRidgeColors = listOf(Color(0xFF6D9CCB), Color(0xFF7FB08F))
internal val RetroFarHillColors = listOf(Color(0xFF7DBB4A), Color(0xFF3E8A1E))
internal val RetroNearHillColors = listOf(Color(0xFF93D04C), Color(0xFF3F8F1D))
internal val RetroHillSunlight = Color(0xFFDDF08A)
internal val RetroHillShadow = Color(0xFF1F5E1A)

// The marquee progress bar's green blocks.
internal val RetroProgressBorder = Color(0xFF686868)
internal val RetroProgressBands =
    BandedGradient(
        0.00f to Color(0xFFACEDAD),
        0.14f to Color(0xFF7BE47D),
        0.28f to Color(0xFF4CDA50),
        0.42f to Color(0xFF2ED330),
        0.57f to Color(0xFF42D845),
        0.71f to Color(0xFF76E275),
        0.85f to Color(0xFF8FE791),
        1.00f to Color.White,
    )

// The tab drawer: white cards with a warm edge on the beige pane, pale green once finished, and a
// deep selection-blue bar under the selected one, calmer than the title bar.
internal val RetroCardBorder = Color(0xFFC3BEA6)
internal val RetroCardFinished = Color(0xFFE5F1DA)
internal val RetroCardFinishedBorder = Color(0xFFA6C996)
internal val RetroSelectedRow = Color(0xFF2655A4)
internal val RetroSelectedRowBands =
    BandedGradient(
        0.00f to Color(0xFF3566B5),
        0.12f to RetroSelectedRow,
        1.00f to Color(0xFF1C4388),
    )
internal val RetroSelectedRowBevelLight = Color(0xFF86AEEA)
internal val RetroSelectedRowBevelShade = Color(0xFF173A78)

// Status colors that stay readable on the blue title bar.
internal val RetroTitleInfo = Color(0xFFBFDCFF)
internal val RetroTitleSuccess = Color(0xFF9BF57A)
internal val RetroTitleWarning = Color(0xFFFFD75E)
internal val RetroTitleDanger = Color(0xFFFFB3A8)
internal val RetroTitleAccent = Color(0xFFE0CCFF)
internal val RetroTitleIdle = Color(0xFFC9D8F5)

// 90s Hacking: a green phosphor screen. Fully saturated green on pure black glows and blurs when
// read at length, so the accent is a softer green, text is a pale mint, and secondary text a
// grey-green.
internal val Hacking90sGreen = Color(0xFF3FE06C)
internal val Hacking90sPhosphor = Color(0xFFD3F5DA)
internal val Hacking90sPhosphorMuted = Color(0xFF86A891)
internal val Hacking90sPhosphorDim = Color(0xFF5C7A66)

// The white-hot leading glyph of a falling column.
internal val Hacking90sGlint = Color(0xFFEAFFEF)
internal val Hacking90sGreenLight = Color(0xFF86EFA5)
internal val Hacking90sOnGreen = Color(0xFF00210B)
internal val Hacking90sBackground = Color(0xFF050B07)
internal val Hacking90sSurface = Color(0xFF080F0A)
internal val Hacking90sSurfaceContainerLow = Color(0xFF0A130D)
internal val Hacking90sSurfaceContainer = Color(0xFF0D1811)
internal val Hacking90sSurfaceContainerHigh = Color(0xFF112017)
internal val Hacking90sSurfaceContainerHighest = Color(0xFF162A1D)
internal val Hacking90sOutline = Color(0xFF2C6B40)
internal val Hacking90sOutlineVariant = Color(0xFF1C3A26)
internal val Hacking90sGreenContainer = Color(0xFF0F4423)
internal val Hacking90sGreenContainerDim = Color(0xFF143320)
internal val Hacking90sOnGreenContainer = Color(0xFFC9F7D3)
internal val Hacking90sOnGreenContainerMuted = Color(0xFFA3C7AE)
internal val Hacking90sGreenDeep = Color(0xFF1B8A3E)

// "New tab" is a dark key with a lit green edge rather than a solid green block.
internal val Hacking90sActionFace = Color(0xFF0C2A17)

// Statuses keep their own hues, so a blocked or failed tab still stands out on a green screen.
internal val Hacking90sTeal = Color(0xFF2EE6C8)
internal val Hacking90sAmber = Color(0xFFFFB000)
internal val Hacking90sRed = Color(0xFFFF4D4D)
internal val Hacking90sLime = Color(0xFFB8FF3C)

// Comic: a bright page of a comic. Warm cream paper, black ink for every outline, and flat, sunny
// inks: mustard, sky teal, caption-box blue and a warm red.
internal val ComicPaper = Color(0xFFFAEFD8)
internal val ComicPaperLight = Color(0xFFFDF6E6)
internal val ComicPaperDeep = Color(0xFFEFDDB9)
internal val ComicPaperDeeper = Color(0xFFE0C898)
internal val ComicInk = Color(0xFF1C1A17)
internal val ComicInkMuted = Color(0xFF4F4A40)
internal val ComicInkFaint = Color(0xFF8A8170)
internal val ComicMustard = Color(0xFFF6BB3C)
internal val ComicMustardDeep = Color(0xFFDD8E1F)
internal val ComicTeal = Color(0xFF8FCFC4)
internal val ComicTealPale = Color(0xFFC4E4DA)
internal val ComicTealDeep = Color(0xFF1F6B5C)
internal val ComicRed = Color(0xFFC0392B)
internal val ComicBlue = Color(0xFF2456C4)
internal val ComicOrange = Color(0xFFE8892B)

/** Warnings are lettered in this: [ComicOrange] is too pale to read on the paper. */
internal val ComicAmberInk = Color(0xFFA84C08)
internal val ComicPurple = Color(0xFF6B4BA3)
internal val ComicGreen = Color(0xFF23783F)

// The sky behind the title bars, and the clouds in it.
internal val ComicSky = Color(0xFF9AD6CF)
internal val ComicCloud = Color(0xFFFFFBF0)

// Steampunk: a brass workshop under an open sky. Parchment panels in riveted brass frames, walnut
// ink, amber for the things you press and verdigris for the things that are selected.
internal val SteamParchment = Color(0xFFF1DDB0)
internal val SteamParchmentLight = Color(0xFFFAEBCB)
internal val SteamParchmentDeep = Color(0xFFE3C68E)
internal val SteamParchmentDeeper = Color(0xFFD0AC6C)
internal val SteamInk = Color(0xFF2B1A0E)
internal val SteamInkMuted = Color(0xFF4E3826)
internal val SteamInkFaint = Color(0xFF8C7355)
internal val SteamBrassLight = Color(0xFFF7D98A)
internal val SteamBrass = Color(0xFFC8922E)
internal val SteamBrassDeep = Color(0xFF7A4F16)
internal val SteamAmber = Color(0xFFF2B33A)
internal val SteamAmberDeep = Color(0xFFC97A14)
internal val SteamCopper = Color(0xFFB5622E)
internal val SteamVerdigris = Color(0xFF5FB3A8)
internal val SteamVerdigrisPale = Color(0xFFBFE0D2)
internal val SteamVerdigrisDeep = Color(0xFF165A56)
internal val SteamRed = Color(0xFFA32E1C)
internal val SteamBlue = Color(0xFF2459B8)
internal val SteamOrange = Color(0xFFD9772A)

/** Warnings are lettered in this: [SteamOrange] is too pale to read on the parchment. */
internal val SteamAmberInk = Color(0xFF984808)
internal val SteamPurple = Color(0xFF6A4A9C)
internal val SteamGreen = Color(0xFF246E3D)

// The evening sky behind the title bars and the workshop's window, and the clouds in it.
internal val SteamSky = Color(0xFFEBC27E)
internal val SteamSkyDeep = Color(0xFFD29556)
internal val SteamCloud = Color(0xFFFFF6E3)

// Cyberpunk: Neo-Tokyo obsidian night with chamfered slate-violet panels, electric cyan primary
// highlights, hot neon magenta calls to action, and crisp ice-white lettering.
internal val CyberpunkObsidian = Color(0xFF080914)
internal val CyberpunkSurface = Color(0xFF0C0E1E)
internal val CyberpunkSurfaceLowest = Color(0xFF05060E)
internal val CyberpunkSurfaceLow = Color(0xFF0E1022)
internal val CyberpunkSurfaceContainer = Color(0xFF12152B)
internal val CyberpunkSurfaceContainerHigh = Color(0xFF171B36)
internal val CyberpunkSurfaceContainerHighest = Color(0xFF1F2445)
internal val CyberpunkOutline = Color(0xFF4C5985)
internal val CyberpunkOutlineVariant = Color(0xFF2B3257)
internal val CyberpunkInk = Color(0xFFF0F6FF)
internal val CyberpunkInkMuted = Color(0xFFA5B2D4)
internal val CyberpunkInkFaint = Color(0xFF7B88AD)

internal val CyberpunkCyan = Color(0xFF2AEFFF)
internal val CyberpunkOnCyan = Color(0xFF04141D)
internal val CyberpunkPrimaryContainer = Color(0xFF132C42)
internal val CyberpunkOnPrimaryContainer = Color(0xFFE3FAFF)
internal val CyberpunkMagenta = Color(0xFFFF63AB)
internal val CyberpunkOnMagenta = Color(0xFF12000A)
internal val CyberpunkSecondaryContainer = Color(0xFF3A1230)
internal val CyberpunkOnSecondaryContainer = Color(0xFFFFE6F2)
internal val CyberpunkMint = Color(0xFF1EF5A0)
internal val CyberpunkOnMint = Color(0xFF022114)
internal val CyberpunkYellow = Color(0xFFFFD32A)
internal val CyberpunkOnYellow = Color(0xFF1F1600)
internal val CyberpunkCrimson = Color(0xFFFF4D6D)
internal val CyberpunkOnCrimson = Color(0xFF2A040C)
internal val CyberpunkInverseSurface = Color(0xFFE6EEFF)
internal val CyberpunkOnInverseSurface = Color(0xFF0E1022)

// Hot neon magenta-to-electric-violet CTA gradient, dark enough for crisp white text (>= 4.5:1).
internal val CyberpunkActionStart = Color(0xFFD81B73)
internal val CyberpunkActionEnd = Color(0xFF6B2CF5)
internal val CyberpunkNeonCyan = Color(0xFF00F0FF)
internal val CyberpunkNeonMagenta = Color(0xFFFF2A85)

// Title bar, drawer header, circuit traces, and Neo-Tokyo skyline hero palette.
internal val CyberpunkBarTop = Color(0xFF0D1024)
internal val CyberpunkBarBottom = Color(0xFF080A17)
internal val CyberpunkHeaderTop = Color(0xFF11152E)
internal val CyberpunkHeaderBottom = Color(0xFF0B0E20)
internal val CyberpunkTrace = Color(0xFF3C4B80)
internal val CyberpunkSkyTop = Color(0xFF060818)
internal val CyberpunkSkyMid = Color(0xFF17164A)
internal val CyberpunkSkyHorizon = Color(0xFF6A2478)
internal val CyberpunkSignAmber = Color(0xFFFFB830)
internal val CyberpunkHeroBadgeBg = Color(0xFF291433)
internal val CyberpunkHeroBadgeBorder = Color(0xFFFF2A85)

// Quiet HUD lines: panels, controls and fields that should not compete with the neon frames.
internal val CyberpunkQuietLine = Color(0xFF3D4873)
internal val CyberpunkQuietCyan = Color(0xFF17798F)
internal val CyberpunkActionEdge = Color(0x99F0A8FF)
internal val CyberpunkSwitchTrackOn = Color(0xFF0C3D50)
internal val CyberpunkSelectedRowStart = Color(0xFF47153B)
internal val CyberpunkSelectedRowEnd = Color(0xFF1A2550)

// Christmas: an evergreen winter night lit by candlelight gold, holly crimson, and soft snow.
internal val ChristmasNight = Color(0xFF06140E)
internal val ChristmasSurface = Color(0xFF0B1C13)
internal val ChristmasSurfaceLowest = Color(0xFF040D08)
internal val ChristmasSurfaceLow = Color(0xFF0F2319)
internal val ChristmasSurfaceContainer = Color(0xFF173526)
internal val ChristmasSurfaceContainerHigh = Color(0xFF1F4331)
internal val ChristmasSurfaceContainerHighest = Color(0xFF29523E)
internal val ChristmasOutline = Color(0xFF537B63)
internal val ChristmasOutlineVariant = Color(0xFF346049)
internal val ChristmasSnow = Color(0xFFF6F1E3)
internal val ChristmasSnowMuted = Color(0xFFBBD0C1)
internal val ChristmasSnowFaint = Color(0xFF8FAD9A)
internal val ChristmasGold = Color(0xFFF5C85B)
internal val ChristmasOnGold = Color(0xFF241600)
internal val ChristmasCrimsonContainer = Color(0xFF5C1922)
internal val ChristmasOnCrimsonContainer = Color(0xFFFFE6E9)
internal val ChristmasHollyRed = Color(0xFFF27980)
internal val ChristmasOnHollyRed = Color(0xFF3B080D)
internal val ChristmasPineContainer = Color(0xFF1B4532)
internal val ChristmasOnPineContainer = Color(0xFFD6F7E2)
internal val ChristmasPineGreen = Color(0xFF5CE08B)
internal val ChristmasOnPineGreen = Color(0xFF042614)
internal val ChristmasInverseSurface = Color(0xFFF0EAD9)
internal val ChristmasOnInverseSurface = Color(0xFF0F2319)

// Holiday ribbon crimson gradient for the primary call to action, dark enough for white text.
internal val ChristmasRibbonRed = Color(0xFFC0242A)
internal val ChristmasRibbonDeep = Color(0xFF8B1620)

internal val ChristmasIceBlue = Color(0xFF7CC8FF)
internal val ChristmasBerryRed = Color(0xFFFF7A82)
internal val ChristmasPlum = Color(0xFFD7A6FF)

// Title bar, drawer header, ambient lights, and fairy-light garland.
internal val ChristmasBarTop = Color(0xFF1B432E)
internal val ChristmasBarBottom = Color(0xFF0C2015)
internal val ChristmasHeaderTop = Color(0xFF1D442F)
internal val ChristmasHeaderBottom = Color(0xFF11281C)
internal val ChristmasGlowGold = Color(0xFFE8A838)
internal val ChristmasGlowPine = Color(0xFF1F6E52)
internal val ChristmasBulbGold = Color(0xFFFFDA6B)
internal val ChristmasBulbRed = Color(0xFFFF5C66)
internal val ChristmasBulbGreen = Color(0xFF5CE68F)
internal val ChristmasBulbIce = Color(0xFF80D6FF)
internal val ChristmasGarlandGreen = Color(0xFF2C7A4B)
internal val ChristmasHollyLeaf = Color(0xFF1F6B3F)
internal val ChristmasHollyEdge = Color(0xFF6DB585)
internal val ChristmasBerry = Color(0xFFE5323E)
internal val ChristmasGiltDeep = Color(0xFF9A7430)

// Connect hero: a moonlit cabin and Christmas tree in the snow.
internal val ChristmasSkyTop = Color(0xFF061226)
internal val ChristmasSkyMid = Color(0xFF0E2B42)
internal val ChristmasSkyLow = Color(0xFF2B5A6B)
internal val ChristmasMoon = Color(0xFFFFF0C9)
internal val ChristmasMoonShade = Color(0xFFD9BF8C)
internal val ChristmasForestFar = Color(0xFF1C4656)
internal val ChristmasForestNear = Color(0xFF0E2F38)
internal val ChristmasSnowLit = Color(0xFFE4EEF8)
internal val ChristmasSnowShade = Color(0xFFA3BFD6)
internal val ChristmasSnowNight = Color(0xFF12304A)
internal val ChristmasSnowDeep = Color(0xFF5F84A1)
internal val ChristmasTreeDark = Color(0xFF0B3320)
internal val ChristmasTreeMid = Color(0xFF175233)
internal val ChristmasTreeLight = Color(0xFF257348)
internal val ChristmasTreeNeedle = Color(0xFF4FA36D)
internal val ChristmasTreeTrunk = Color(0xFF4A2E1C)
internal val ChristmasCabinDark = Color(0xFF33190F)
internal val ChristmasCabinLight = Color(0xFF7A4526)
internal val ChristmasBrick = Color(0xFF7E3A2E)
internal val ChristmasWindowLight = Color(0xFFFFF0B0)
internal val ChristmasIceWrap = Color(0xFF3E7FB0)

// Garden Tea: sunlit English garden afternoon tea — warm clotted-cream linen, fine bone-china
// porcelain cards, botanical sage, dusty English rose, rosewood berry, and burnished teacup gold.
internal val GardenTeaLinen = Color(0xFFF7F1E3)
internal val GardenTeaSurface = Color(0xFFFAF5E8)
internal val GardenTeaPorcelainLowest = Color(0xFFFFFDF8)
internal val GardenTeaPorcelainLow = Color(0xFFF4EDE0)
internal val GardenTeaPorcelain = Color(0xFFFBF8F0)
internal val GardenTeaBiscuit = Color(0xFFEFE7D6)
internal val GardenTeaLinenDeep = Color(0xFFE4DAC4)
internal val GardenTeaOutline = Color(0xFF9C8452)
internal val GardenTeaOutlineVariant = Color(0xFFCBBFA2)
internal val GardenTeaInk = Color(0xFF222A1F)
internal val GardenTeaInkMuted = Color(0xFF4B5546)
internal val GardenTeaInkFaint = Color(0xFF6E7768)

internal val GardenTeaSage = Color(0xFF4E664B)
internal val GardenTeaOnSage = Color(0xFFFFFDF8)
internal val GardenTeaRoseBlush = Color(0xFFE9CED0)
internal val GardenTeaOnRoseBlush = Color(0xFF3A1B20)
internal val GardenTeaOnRoseBlushMuted = Color(0xFF58363C)
internal val GardenTeaRosewood = Color(0xFF8C464F)
internal val GardenTeaOnRosewood = Color(0xFFFFFDF8)
internal val GardenTeaRoseBlushChip = Color(0xFFEBD1D3)
internal val GardenTeaSageWash = Color(0xFFD9E4D3)
internal val GardenTeaGold = Color(0xFF7D5B1C)
internal val GardenTeaOnGold = Color(0xFFFFFDF8)
internal val GardenTeaInverseSurface = Color(0xFF2C3528)
internal val GardenTeaInverseOnSurface = Color(0xFFF7F1E3)

// Rosewood-berry horizontal gradient with gilt trim for primary calls to action.
internal val GardenTeaActionStart = Color(0xFF924D56)
internal val GardenTeaActionEnd = Color(0xFF753A42)
internal val GardenTeaGilt = Color(0xFFC4A265)
internal val GardenTeaGiltLight = Color(0xFFE7D09B)
internal val GardenTeaGiltEdge = Color(0xFFB39458)

// Semantic status colors tuned for warm porcelain surfaces.
internal val GardenTeaDelphinium = Color(0xFF2F5E8A)
internal val GardenTeaBotanicalGreen = Color(0xFF3A6B3E)
internal val GardenTeaEarlGreyAmber = Color(0xFF9A6314)
internal val GardenTeaRosehipRed = Color(0xFFA5333A)
internal val GardenTeaLavenderPlum = Color(0xFF6E4D82)

// Title bar (botanical sage gradient with warm ivory lettering), drawer header, and hero scene.
internal val GardenTeaBarTop = Color(0xFF567353)
internal val GardenTeaBarBottom = Color(0xFF4E664B)
internal val GardenTeaOnBar = Color(0xFFFFFDF8)
internal val GardenTeaOnBarMuted = Color(0xFFEDF2E9)
internal val GardenTeaBarInfo = Color(0xFFB9DDFB)
internal val GardenTeaBarSuccess = Color(0xFFB9EDB5)
internal val GardenTeaBarWarning = Color(0xFFF7D47A)
internal val GardenTeaBarDanger = Color(0xFFFFB8BC)
internal val GardenTeaBarAccent = Color(0xFFE1C7F5)
internal val GardenTeaHeaderWash = Color(0xFFD5DFCD)
internal val GardenTeaFrameSage = Color(0xFF7A8F73)
internal val GardenTeaFrameSageLight = Color(0xFF9DB094)

// Botanical watermarks and English garden afternoon tea hero illustration colors.
internal val GardenTeaWatermarkLeaf = Color(0xFF83967A)
internal val GardenTeaWatermarkRose = Color(0xFFC98B92)
internal val GardenTeaSunlight = Color(0xFFF2D694)
internal val GardenTeaSageMist = Color(0xFF9EB393)
internal val GardenTeaVineLeaf = Color(0xFFA4BA96)
internal val GardenTeaRosebud = Color(0xFFD88D96)
internal val GardenTeaRosebudCream = Color(0xFFF7E7C8)
internal val GardenTeaHeroBadgeBg = Color(0xFF8A4D54)
internal val GardenTeaHeroBadgeText = Color(0xFFFFF8EC)
internal val GardenTeaHeroArchIron = Color(0xFFA9BB9B)
internal val GardenTeaHeroArchShade = Color(0xFF6F8866)
internal val GardenTeaHeroFoliageDark = Color(0xFF5F7F58)
internal val GardenTeaHeroFoliageMid = Color(0xFF86A377)
internal val GardenTeaHeroFoliageLight = Color(0xFFB4C48A)
internal val GardenTeaHeroFoliageLine = Color(0xFF48633F)
internal val GardenTeaHeroSky = Color(0xFFFBF3C4)
internal val GardenTeaHeroTree = Color(0xFFC3D29B)
internal val GardenTeaHeroRoseDeep = Color(0xFFDB7480)
internal val GardenTeaHeroRoseSoft = Color(0xFFF7C6C6)
internal val GardenTeaHeroRoseLine = Color(0xFFA9505C)
internal val GardenTeaHeroCreamDeep = Color(0xFFEDC08C)
internal val GardenTeaHeroCreamSoft = Color(0xFFFFF1DA)
internal val GardenTeaHeroCreamLine = Color(0xFFB08355)
internal val GardenTeaHeroBlushDeep = Color(0xFFEFAFA2)
internal val GardenTeaHeroBlushSoft = Color(0xFFFDE5DD)
internal val GardenTeaHeroTeaAmber = Color(0xFFC47A3A)
internal val GardenTeaHeroScone = Color(0xFFF8DFB0)
internal val GardenTeaHeroSconeCrust = Color(0xFFDD9A4C)
internal val GardenTeaHeroSconeLine = Color(0xFF9C6330)
internal val GardenTeaHeroJam = Color(0xFFA02C44)
internal val GardenTeaHeroChinaShade = Color(0xFFE6DDD2)
internal val GardenTeaHeroChinaTrim = Color(0xFF9A7B62)

// Vacation: sunlit Mediterranean resort plaster, deep peacock emerald, burnished Venetian
// terracotta, antique sunlit gold-leaf, and creamy white lotus blossoms.
internal val VacationPlaster = Color(0xFFF5ECD8)
internal val VacationSurface = Color(0xFFF8F1E1)
internal val VacationAlabasterLowest = Color(0xFFFFFCF4)
internal val VacationAlabaster = Color(0xFFFBF6EA)
internal val VacationSandLow = Color(0xFFF3E9D4)
internal val VacationSand = Color(0xFFEFE5D0)
internal val VacationSandDeep = Color(0xFFE5D8BD)
internal val VacationInk = Color(0xFF1A2421)
internal val VacationInkMuted = Color(0xFF4A5650)
internal val VacationInkFaint = Color(0xFF55615B)

internal val VacationEmeraldBarTop = Color(0xFF1A5C56)
internal val VacationEmeraldBarBottom = Color(0xFF144A47)
internal val VacationEmeraldBarDeep = Color(0xFF0E3937)
internal val VacationEmeraldBarLift = Color(0xFF236C64)
internal val VacationEmerald = Color(0xFF1B5E58)
internal val VacationOnEmerald = Color(0xFFFDF8EC)
internal val VacationOnEmeraldMuted = Color(0xFFD9E6DF)

internal val VacationTerracotta = Color(0xFFB84A2F)
internal val VacationTerracottaText = Color(0xFFA23E24)
internal val VacationTerracottaDeep = Color(0xFF963822)
internal val VacationTerracottaBlush = Color(0xFFF2DFCE)
internal val VacationTerracottaBlushDisabled = Color(0xFFEBC3B3)
internal val VacationOnTerracottaBlush = Color(0xFF3E1910)
internal val VacationOnTerracottaBlushMuted = Color(0xFF5D3327)
internal val VacationTerracottaRim = Color(0xFFBB6247)

internal val VacationGold = Color(0xFFC6923A)
internal val VacationGoldLight = Color(0xFFDFB664)
internal val VacationGoldDeep = Color(0xFF8C641D)
internal val VacationGoldHairline = Color(0xFFD5BE8E)
internal val VacationOutline = Color(0xFFB3863C)
internal val VacationOutlineVariant = Color(0xFFD5BE8E)

internal val VacationLotusJade = Color(0xFFE3EFEA)
internal val VacationLotusJadeBorder = Color(0xFF7FA697)
internal val VacationLotusIvory = Color(0xFFFAF3E0)
internal val VacationLotusCream = Color(0xFFFFFCF3)
internal val VacationLotusShade = Color(0xFFE2C9A6)

internal val VacationInfo = Color(0xFF1F637A)
internal val VacationSuccess = Color(0xFF1B644D)
internal val VacationWarning = Color(0xFF966114)
internal val VacationDanger = Color(0xFFB33225)
internal val VacationAccent = Color(0xFF7A4B63)
internal val VacationInverseSurface = Color(0xFF18302C)
internal val VacationInverseOnSurface = Color(0xFFF5ECD8)

internal val VacationBarInfo = Color(0xFF8CDDF0)
internal val VacationBarSuccess = Color(0xFF4BE08B)
internal val VacationBarWarning = Color(0xFFF2C86B)
internal val VacationBarDanger = Color(0xFFFFA59A)
internal val VacationBarAccent = Color(0xFFE0C5F2)

internal val VacationWallpaperLeaf = Color(0xFF9E9472)
internal val VacationWallpaperLotus = Color(0xFFD9C6A0)
internal val VacationPlasterGlow = Color(0xFFFFF5DC)
internal val VacationPlasterShadow = Color(0xFFE8DAC0)
internal val VacationHeroBadgeBg = Color(0xFF144A47)
internal val VacationHeroBadgeText = Color(0xFFE8CFA0)

// Fever Museum: moody chiaroscuro Renaissance gallery walls, Venetian oxblood-burgundy velvet
// bars, burnished vermilion crimson CTAs, tarnished antique gold-leaf museum frames, copper
// verdigris accents, and high-contrast candlelit parchment ink.
internal val FeverMuseumObsidian = Color(0xFF15110E)
internal val FeverMuseumSurface = Color(0xFF1A1411)
internal val FeverMuseumSurfaceLowest = Color(0xFF120E0C)
internal val FeverMuseumSurfaceLow = Color(0xFF1D1714)
internal val FeverMuseumSurfaceContainer = Color(0xFF221B17)
internal val FeverMuseumSurfaceContainerHigh = Color(0xFF2B221D)
internal val FeverMuseumSurfaceContainerHighest = Color(0xFF352A24)
internal val FeverMuseumParchment = Color(0xFFF5E9D3)
internal val FeverMuseumParchmentMuted = Color(0xFFC8B296)
internal val FeverMuseumParchmentFaint = Color(0xFFAD967A)

internal val FeverMuseumOxbloodTop = Color(0xFF4D161C)
internal val FeverMuseumOxbloodBottom = Color(0xFF2E0C10)
internal val FeverMuseumOxbloodDeep = Color(0xFF21080B)
internal val FeverMuseumOnOxblood = Color(0xFFF7ECDA)
internal val FeverMuseumOnOxbloodMuted = Color(0xFFDBBFA5)

internal val FeverMuseumCrimson = Color(0xFFB63526)
internal val FeverMuseumCrimsonDeep = Color(0xFF8E251A)
internal val FeverMuseumOnCrimson = Color(0xFFFAF0DC)
internal val FeverMuseumCrimsonContainer = Color(0xFF521916)
internal val FeverMuseumOnCrimsonContainer = Color(0xFFF8ECD6)
internal val FeverMuseumOnCrimsonMuted = Color(0xFFDFC2A8)
internal val FeverMuseumVermilion = Color(0xFFDE6D5A)
internal val FeverMuseumErrorFieldContainer = Color(0xFF291614)

internal val FeverMuseumGold = Color(0xFFD8A94F)
internal val FeverMuseumGoldLight = Color(0xFFEBC87A)
internal val FeverMuseumGoldDeep = Color(0xFF9C722B)
internal val FeverMuseumGoldHairline = Color(0xFF7D5C28)
internal val FeverMuseumOnGold = Color(0xFF1E1308)
internal val FeverMuseumOutline = Color(0xFFB88C3E)
internal val FeverMuseumOutlineVariant = Color(0xFF5D4627)

internal val FeverMuseumVerdigris = Color(0xFF72B380)
internal val FeverMuseumVerdigrisContainer = Color(0xFF1A3324)
internal val FeverMuseumVerdigrisBorder = Color(0xFF4F825C)
internal val FeverMuseumUltramarine = Color(0xFF7CA4E6)
internal val FeverMuseumOchre = Color(0xFFE5B24C)
internal val FeverMuseumScarlet = Color(0xFFEA6A56)
internal val FeverMuseumMulberry = Color(0xFFC68CB8)

internal val FeverMuseumBarInfo = Color(0xFF9AC0FF)
internal val FeverMuseumBarSuccess = Color(0xFF83D196)
internal val FeverMuseumBarWarning = Color(0xFFF3C669)
internal val FeverMuseumBarDanger = Color(0xFFFF8F7D)
internal val FeverMuseumBarAccent = Color(0xFFE0B1D6)

internal val FeverMuseumInverseSurface = Color(0xFFF2E4CB)
internal val FeverMuseumInverseOnSurface = Color(0xFF1B1410)
internal val FeverMuseumFiligree = Color(0xFF8F7248)
internal val FeverMuseumCraquelure = Color(0xFF6B5335)
internal val FeverMuseumCandleGlow = Color(0xFF7D5124)
internal val FeverMuseumHeroBadgeBg = Color(0xFF3B2B18)
internal val FeverMuseumHeroBadgeText = Color(0xFFF2D8A3)
internal val FeverMuseumPlaqueBg = Color(0xFF2B2016)
internal val FeverMuseumPlaqueText = Color(0xFFE7C582)

// Paris: Haussmann limestone architecture, Plaque-de-Rue enamel slate-navy bars, Left Bank café
// awning bordeaux-rouge accents, Seine bouquiniste green, and brushed champagne brass trim.
internal val ParisLimestone = Color(0xFFF3F0E9)
internal val ParisSurface = Color(0xFFF6F3EC)
internal val ParisIvoryLowest = Color(0xFFFCFBF8)
internal val ParisIvory = Color(0xFFFAF8F3)
internal val ParisStoneLow = Color(0xFFEFECE3)
internal val ParisStone = Color(0xFFEAE6DC)
internal val ParisStoneDeep = Color(0xFFE0DBD0)
internal val ParisInk = Color(0xFF17202A)
internal val ParisInkMuted = Color(0xFF4A5664)
internal val ParisInkFaint = Color(0xFF525D6A)

internal val ParisEnamelTop = Color(0xFF1E3754)
internal val ParisEnamelBottom = Color(0xFF162B43)
internal val ParisEnamelDeep = Color(0xFF102033)
internal val ParisEnamelLift = Color(0xFF29486B)
internal val ParisNavy = Color(0xFF1B324D)
internal val ParisOnNavy = Color(0xFFFAF8F3)
internal val ParisOnNavyMuted = Color(0xFFD4DEE8)
internal val ParisNavyContainer = Color(0xFFE2EAF2)
internal val ParisOnNavyContainer = Color(0xFF14273D)
internal val ParisZincSlate = Color(0xFF3E5A78)
internal val ParisZincSlateSoft = Color(0xFF8EA2B5)

internal val ParisRouge = Color(0xFFA62B3D)
internal val ParisRougeText = Color(0xFF962335)
internal val ParisRougeDeep = Color(0xFF871F30)
internal val ParisRoseBlush = Color(0xFFF7E8EA)
internal val ParisRoseBlushDisabled = Color(0xFFECC8CE)
internal val ParisOnRoseBlush = Color(0xFF3A1219)
internal val ParisOnRoseBlushMuted = Color(0xFF5D2B33)
internal val ParisRougeRim = Color(0xFFB24656)

internal val ParisBrass = Color(0xFFB6914E)
internal val ParisBrassLight = Color(0xFFD4B475)
internal val ParisBrassDeep = Color(0xFF8A6A2E)
internal val ParisBrassHairline = Color(0xFFCBB585)
internal val ParisOutline = Color(0xFF5A7087)
internal val ParisOutlineVariant = Color(0xFFC9C1B0)

internal val ParisBouquinisteMint = Color(0xFFE4F0EC)
internal val ParisBouquinisteBorder = Color(0xFF2E6D5B)
internal val ParisBouquinisteBorderSoft = Color(0xFF7FA89B)

internal val ParisInfo = Color(0xFF275B82)
internal val ParisSuccess = Color(0xFF22614F)
internal val ParisWarning = Color(0xFF8E5D12)
internal val ParisDanger = Color(0xFFA82436)
internal val ParisAccent = Color(0xFF6B4573)
internal val ParisInverseSurface = Color(0xFF18293D)
internal val ParisInverseOnSurface = Color(0xFFF3F0E9)

internal val ParisBarInfo = Color(0xFF8CCEF5)
internal val ParisBarSuccess = Color(0xFF52DF9A)
internal val ParisBarWarning = Color(0xFFF2CA6E)
internal val ParisBarDanger = Color(0xFFFF9CA6)
internal val ParisBarAccent = Color(0xFFDFBFEF)

internal val ParisFiligreeLine = Color(0xFFB5A88F)
internal val ParisLimestoneGlow = Color(0xFFFFFDF8)
internal val ParisLimestoneShadow = Color(0xFFE6E0D3)
internal val ParisHeroBadgeBg = Color(0xFF1B324D)
internal val ParisHeroBadgeText = Color(0xFFF4EBD6)

// Halftone Jellyfish Dark & Light: adapted from artem-kaseka/halftone-nature-theme (MIT License).
// Dark ("Abyssal Indigo & Wisteria"): deep indigo abyss with luminous wisteria accents.
internal val HalftoneJellyfishDarkBg = Color(0xFF08071B)
internal val HalftoneJellyfishDarkSurface = Color(0xFF0B0924)
internal val HalftoneJellyfishDarkSurfaceLowest = Color(0xFF050413)
internal val HalftoneJellyfishDarkSurfaceLow = Color(0xFF110E30)
internal val HalftoneJellyfishDarkSurfaceContainer = Color(0xFF191543)
internal val HalftoneJellyfishDarkSurfaceContainerHigh = Color(0xFF221C56)
internal val HalftoneJellyfishDarkSurfaceContainerHighest = Color(0xFF2B2368)
internal val HalftoneJellyfishDarkInk = Color(0xFFF0ECFF)
internal val HalftoneJellyfishDarkInkMuted = Color(0xFFB3A6DC)
internal val HalftoneJellyfishDarkInkFaint = Color(0xFF8D80BA)

internal val HalftoneJellyfishDarkPrimary = Color(0xFFC6B2F5)
internal val HalftoneJellyfishDarkOnPrimary = Color(0xFF0D0624)
internal val HalftoneJellyfishDarkPrimaryContainer = Color(0xFF32246F)
internal val HalftoneJellyfishDarkOnPrimaryContainer = Color(0xFFEDE6FF)
internal val HalftoneJellyfishDarkSecondary = Color(0xFFB99EFF)
internal val HalftoneJellyfishDarkOnSecondary = Color(0xFF140933)
internal val HalftoneJellyfishDarkSecondaryContainer = Color(0xFF322063)
internal val HalftoneJellyfishDarkOnSecondaryContainer = Color(0xFFECE4FF)
internal val HalftoneJellyfishDarkTertiary = Color(0xFF5EEAD4)
internal val HalftoneJellyfishDarkOnTertiary = Color(0xFF042420)
internal val HalftoneJellyfishDarkOutline = Color(0xFF5B4C96)
internal val HalftoneJellyfishDarkOutlineVariant = Color(0xFF3A2F74)
internal val HalftoneJellyfishDarkInverseSurface = Color(0xFFECE6FF)
internal val HalftoneJellyfishDarkInverseOnSurface = Color(0xFF0D0624)

internal val HalftoneJellyfishDarkActionStart = Color(0xFF5B2FD6)
internal val HalftoneJellyfishDarkActionEnd = Color(0xFF4320B5)
internal val HalftoneJellyfishDarkActionBorder = Color(0xFFB99EFF)

internal val HalftoneJellyfishDarkInfo = Color(0xFF7DD3FC)
internal val HalftoneJellyfishDarkSuccess = Color(0xFF5EEAD4)
internal val HalftoneJellyfishDarkWarning = Color(0xFFF6CF78)
internal val HalftoneJellyfishDarkOnWarning = Color(0xFF0D0624)
internal val HalftoneJellyfishDarkDanger = Color(0xFFFFA3B0)
internal val HalftoneJellyfishDarkOnDanger = Color(0xFF2C050D)
internal val HalftoneJellyfishDarkAccent = Color(0xFFF0ABFC)

internal val HalftoneJellyfishDarkBarTop = Color(0xFF0C0926)
internal val HalftoneJellyfishDarkBarBottom = Color(0xFF070618)
internal val HalftoneJellyfishDarkHeaderTop = Color(0xFF241C5A)
internal val HalftoneJellyfishDarkHeaderBottom = Color(0xFF17123E)
internal val HalftoneJellyfishDarkBorder = Color(0x668B63EC)
internal val HalftoneJellyfishDarkBorderStrong = Color(0x85B99EFF)
internal val HalftoneJellyfishDarkGlow = Color(0x487C4CE8)
internal val HalftoneJellyfishDarkSelectedChipBg = Color(0xFF3D2A8C)
internal val HalftoneJellyfishDarkSelectedChipContent = Color(0xFFEDE6FF)
internal val HalftoneJellyfishDarkHeroBadgeBg = Color(0xFF2B1E66)
internal val HalftoneJellyfishDarkHeroBadgeText = Color(0xFFEDE6FF)
internal val HalftoneJellyfishDarkHeroSubtitle = Color(0xFFC2B6EC)
internal val HalftoneJellyfishDarkNumeralOnDark = Color(0xFFDFD4FF)
internal val HalftoneJellyfishDarkNumeralOnLight = Color(0xFF0D0624)

// Low intensity (#1A1448 abyssal indigo) to high intensity (#C8B5F5 luminous wisteria).
internal val HalftoneJellyfishDarkTileRamp =
    listOf(
        Color(0xFF1A1448),
        Color(0xFF211857),
        Color(0xFF281C67),
        Color(0xFF2F2176),
        Color(0xFF3C288B),
        Color(0xFF4D32A4),
        Color(0xFF5F3CBE),
        Color(0xFF7045D7),
        Color(0xFF8254E9),
        Color(0xFF946DEC),
        Color(0xFFA585EF),
        Color(0xFFB79EF2),
        Color(0xFFC8B5F5),
    )

// Light ("Porcelain White & Deep Violet"): white porcelain panels on a pale lavender page, with
// deep ultraviolet ink.
internal val HalftoneJellyfishLightBg = Color(0xFFF5F2FC)
internal val HalftoneJellyfishLightSurface = Color(0xFFFFFFFF)
internal val HalftoneJellyfishLightSurfaceLowest = Color(0xFFFFFFFF)
internal val HalftoneJellyfishLightSurfaceLow = Color(0xFFFBFAFF)
internal val HalftoneJellyfishLightSurfaceContainer = Color(0xFFFFFFFF)
internal val HalftoneJellyfishLightSurfaceContainerHigh = Color(0xFFECE6FA)
internal val HalftoneJellyfishLightSurfaceContainerHighest = Color(0xFFE1D8F7)
internal val HalftoneJellyfishLightInk = Color(0xFF170C36)
internal val HalftoneJellyfishLightInkMuted = Color(0xFF4F426E)
internal val HalftoneJellyfishLightInkFaint = Color(0xFF665787)

internal val HalftoneJellyfishLightPrimary = Color(0xFF240B5C)
internal val HalftoneJellyfishLightOnPrimary = Color(0xFFFFFFFF)
internal val HalftoneJellyfishLightPrimaryContainer = Color(0xFFE8DFFC)
internal val HalftoneJellyfishLightOnPrimaryContainer = Color(0xFF240B5C)
internal val HalftoneJellyfishLightSecondary = Color(0xFF491FB0)
internal val HalftoneJellyfishLightOnSecondary = Color(0xFFFFFFFF)
internal val HalftoneJellyfishLightSecondaryContainer = Color(0xFFEFEAFC)
internal val HalftoneJellyfishLightOnSecondaryContainer = Color(0xFF2E126E)
internal val HalftoneJellyfishLightTertiary = Color(0xFF0E6248)
internal val HalftoneJellyfishLightOnTertiary = Color(0xFFFFFFFF)
internal val HalftoneJellyfishLightOutline = Color(0xFF8C78B8)
internal val HalftoneJellyfishLightOutlineVariant = Color(0xFFD6C8F2)
internal val HalftoneJellyfishLightInverseSurface = Color(0xFF240B5C)
internal val HalftoneJellyfishLightInverseOnSurface = Color(0xFFFFFFFF)

internal val HalftoneJellyfishLightActionStart = Color(0xFF240B5C)
internal val HalftoneJellyfishLightActionEnd = Color(0xFF491FB0)
internal val HalftoneJellyfishLightActionBorder = Color(0xFF7C4CE8)

internal val HalftoneJellyfishLightInfo = Color(0xFF0A5D7A)
internal val HalftoneJellyfishLightSuccess = Color(0xFF0E6248)
internal val HalftoneJellyfishLightWarning = Color(0xFF984B06)
internal val HalftoneJellyfishLightOnWarning = Color(0xFFFFFFFF)
internal val HalftoneJellyfishLightDanger = Color(0xFFB22B24)
internal val HalftoneJellyfishLightAccent = Color(0xFF8A1D70)

internal val HalftoneJellyfishLightBarTop = Color(0xFFFFFFFF)
internal val HalftoneJellyfishLightBarBottom = Color(0xFFF7F4FE)
internal val HalftoneJellyfishLightHeaderTop = Color(0xFFFFFFFF)
internal val HalftoneJellyfishLightHeaderBottom = Color(0xFFF0EAFD)
internal val HalftoneJellyfishLightBorder = Color(0xB8BCA6EE)
internal val HalftoneJellyfishLightBorderStrong = Color(0x6B491FB0)
internal val HalftoneJellyfishLightGlow = Color(0x287C4CE8)
internal val HalftoneJellyfishLightSelectedChipBg = Color(0xFFDDD0FA)
internal val HalftoneJellyfishLightSelectedChipContent = Color(0xFF240B5C)
internal val HalftoneJellyfishLightHeroBadgeBg = Color(0xFFEFEAFC)
internal val HalftoneJellyfishLightHeroBadgeText = Color(0xFF240B5C)
internal val HalftoneJellyfishLightNumeralOnDark = Color(0xFFFFFFFF)
internal val HalftoneJellyfishLightNumeralOnLight = Color(0xFF421B9E)

// Low intensity (#EFEAFC pale lavender) to high intensity (#240B5C deep ultraviolet).
internal val HalftoneJellyfishLightTileRamp =
    listOf(
        Color(0xFFEFEAFC),
        Color(0xFFE5DCFA),
        Color(0xFFD8CBF8),
        Color(0xFFC6B2F5),
        Color(0xFFB49AF2),
        Color(0xFFA281EF),
        Color(0xFF9169EC),
        Color(0xFF7F50E9),
        Color(0xFF6C3ED6),
        Color(0xFF592DC2),
        Color(0xFF471EAC),
        Color(0xFF341382),
        Color(0xFF240B5C),
    )
