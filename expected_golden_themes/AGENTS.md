# Expected Golden Themes (`expected_golden_themes/`)

This directory stores **aspirational visual design targets** produced with **Nano Banana Pro** (`gemini-3-pro-image`) representing the best-looking version of each AgentsTerm app theme we want to achieve.

Unlike `android/app/src/test/snapshots/chrome/` (which are pixel-exact Roborazzi regression goldens of the live Compose implementation), images here are **design north stars** used when creating a new theme or polishing an existing one in `android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/`.

---

## Directory Layout

Group each theme under a subdirectory named after its stable `AppThemeId.storageKey` (see `android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/AppThemeId.kt`):

```text
expected_golden_themes/
├── AGENTS.md
└── garden_tea/
    ├── 01_connect.jpg
    ├── 02_drawer.jpg
    ├── 03_workspace_chat.jpg
    └── 04_controls.jpg
```

Keep the standard 4-screen set per theme (`.jpg` or `.png`):

1. `01_connect` — Connect screen (title bar, illustrated Connect hero banner, Tailscale status, segmented toggle, setup card, text inputs, auth chips).
2. `02_drawer` — Navigation drawer (VM header card with CPU/RAM strip, section header & badges, pinned/selected/active/finished tab cards, bottom utility rows, primary `+ New Tab` CTA).
3. `03_workspace_chat` — Full workspace chat view (top bar with badge/subtitle, Task Summary card, assistant Markdown reply + inline code/code block, skill chip, composer pill + send button, bottom quick-tab strip).
4. `04_controls` — Themed controls sheet (`Default` / `Plain` / disabled buttons, `Outlined` / `Text` / `Confirm`, selected/unselected filter chips, full-width `New tab` CTA, switches, radio buttons, normal & error text fields, section title).

---

## Generating or Updating Theme Images

### 1. Reuse Existing Golden Screenshots as Structural Inputs

Do not invent screen layouts from scratch. Feed our checked-in Daylight (or Midnight, for dark themes) Roborazzi golden screenshots as layout references so the generated mockups stay aligned with real app chrome:

- Connect: `android/app/src/test/snapshots/chrome/connect__daylight.png` (or `connect__midnight.png`)
- Drawer: `android/app/src/test/snapshots/chrome/drawer__daylight.png`
- Workspace chat (pass all 3 together to compose one portrait chat screen):
  - `android/app/src/test/snapshots/chrome/workspace_bar__daylight.png`
  - `android/app/src/test/snapshots/chrome/composer_idle__daylight.png`
  - `android/ui/markdown/src/test/snapshots/markdown/chat_reply__pixel_412_light.png`
- Controls: `android/app/src/test/snapshots/chrome/controls__daylight.png`

If the app's chrome layout changes significantly (e.g., new bars or controls), regenerate affected theme images using the updated baseline goldens so this folder stays current.

### 2. Model & Endpoint

- **Default model:** `gemini-3-pro-image` (*Gemini 3 Pro Image / Nano Banana Pro*).
- **Endpoint:**
  ```text
  POST https://generativelanguage.googleapis.com/v1beta/models/gemini-3-pro-image:generateContent
  ```
- **Auth header:** `x-goog-api-key: $GEMINI_API_KEY` (always pass via environment variable; **never** write API keys into files inside the repository, git history, or PR descriptions).
- **Recommended `generationConfig`:**
  ```json
  {
    "responseModalities": ["TEXT", "IMAGE"],
    "imageConfig": {
      "imageSize": "1K",
      "aspectRatio": "9:16"
    }
  }
  ```
  Use `"aspectRatio": "9:16"` for `01_connect`, `02_drawer`, and `03_workspace_chat`, and `"3:4"` for `04_controls`.
- If the user explicitly asks for `gemini-nano-banana-3` instead, confirm and note the model used in your report.

### 3. Two-Stage Style-Anchoring Workflow

Always generate **`01_connect` first**, inspect it visually, and only proceed once its palette, borders, typography vibe, and backdrop feel cohesive and legible:

1. **Stage 1 (`01_connect`):** Pass the baseline Connect golden screenshot + a detailed theme art-direction prompt describing:
   - Overall mood and light/dark mode.
   - Surface hierarchy, accent colors, border/frame language, and high-contrast ink.
   - Signature top title bar treatment and Connect hero card illustration.
   - Whisper-soft page backdrop texture/motifs that stay out of the way of dense developer text.
   - Typography pairing (e.g., serif or display headings + crisp legible body text).
2. **Stage 2 (`02_drawer`, `03_workspace_chat`, `04_controls`):** Run these in parallel, passing **`01_connect` as the first input image (style reference)** followed by the target screen's baseline golden screenshot(s). Instruct the model to match the exact palette, borders, backdrop, typography, and accent roles established in `01_connect`.

### 4. Prompting Guidelines

- **Flat UI only:** Explicitly instruct *"Render ONLY the clean flat mobile app UI screenshot (no phone mockup frame, no bezel, no hand, no desk background)."*
- **Preserve real app structure:** Keep the real labels, hierarchy, badges, CPU/RAM graphs, and control states so every slot maps cleanly back to Compose tokens.
- **Compose-friendly craft:** Prefer clean vector-style hero illustrations, subtle procedural backdrop motifs, and crisp borders/gradients that can be drawn cleanly in Compose Canvas without heavy raster assets or visual clutter.
- **Readability first:** AgentsTerm is a dense coding-agent chat & terminal client. Keep text contrast high and decorative textures faint behind readable areas.

### 5. Cost Tracking & Hygiene

- Capture `usageMetadata` from every API response (`promptTokenCount`, `candidatesTokenCount`, `thoughtsTokenCount`, and `candidatesTokensDetails` image token count) in a scratch log outside the repository (never commit raw API keys or scratch scripts here).
- For `gemini-3-pro-image` (Standard tier), compute spend as:
  - Input tokens: `$2.00 / 1M`
  - Output text + thinking tokens (`(candidatesTokenCount - imageTokens) + thoughtsTokenCount`): `$12.00 / 1M`
  - Output image tokens: `$120.00 / 1M` (`1,120` tokens = `$0.1344` per 1K/2K image)
- A full 4-image theme set at `1K` typically costs **~$0.55–$0.60**. Report exact spend to the user when they provide a funded/prepaid API key.

---

## Implementing or Refining a Theme from These Images

When turning a folder under `expected_golden_themes/<theme>/` into (or polishing) a real app theme:

1. **Inspect all 4 images directly** and map each visual cue to AgentsTerm's theme primitives in `android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/`:
   - `Color.kt` + `Themes.kt` (`ColorScheme`, `SemanticColors`, `BarStyle`, `PrimaryActionStyle`)
   - `Type.kt` (`FontStyle` and Markdown font pairing)
   - Dedicated `<Theme>.kt` file for deterministic, seeded procedural Compose Canvas art (`Backdrop`, bar trim, hero scene, optional card frame modifiers)
   - `TerminalFrame.kt` for a matching `TerminalThemePalette`
2. **Do not copy AI layout glitches:** Image models occasionally misspell text or warp spacing. Match the *visual design language* (palette, contrast, framing, motifs, typography) while keeping real Compose layouts, spacing, and accessibility intact.
3. **Verify contrast and encapsulation:** Add/update WCAG contrast checks in `AppThemeTest.kt` (`>= 7:1` body text, `>= 4.5:1` muted text & primary controls, `>= 3:1` status indicators), keep internals encapsulated (`ThemeEncapsulationTest.kt`, `config/detekt/detekt.yml`), and record + visually inspect all 14 Roborazzi Chrome goldens (`gradle :app:testDebugUnitTest --tests '*ChromeGoldenTest*' -Pgoldens=record`) side-by-side against `expected_golden_themes/<theme>/`.
