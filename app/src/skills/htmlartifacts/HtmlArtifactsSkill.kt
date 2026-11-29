package com.appevol.agentsterm.skills.htmlartifacts

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.ui.graphics.vector.ImageVector
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.skills.BuiltInSkill

/**
 * Built-in skill #1: instructs the agent to fulfill the user's request by building a
 * self-contained, mobile-friendly HTML page and registering it as an AgentsTerm HTML artifact.
 */
object HtmlArtifactsSkill : BuiltInSkill {
    override val id: String = "html-artifacts"
    override val name: String = "HTML Artifacts"
    override val subtitle: String = "Create an interactive web page you can preview and share"
    override val icon: ImageVector = Icons.Rounded.Code
    override val unavailableHint: String = "Update daemon to use"

    override fun isAvailable(serverInfo: ServerInfo?): Boolean =
        serverInfo?.supportsSkills == true && serverInfo.supportsArtifacts

    override val instructions: String =
        """
        The user enabled the HTML Artifacts skill for this message. Fulfill their request by building
        a polished, self-contained HTML artifact and registering it with the AgentsTerm daemon so it
        appears as an interactive preview card in this chat.

        Requirements:
        - Build a single self-contained UTF-8 `.html` file with inline `<style>` CSS and inline `<script>` JS (no external CDN scripts, stylesheets, or network dependencies required to work).
        - Design for mobile screens first: include `<meta name="viewport" content="width=device-width, initial-scale=1">`, responsive layout, readable typography, and touch-friendly controls. The user opens it in an Android WebView on a phone.
        - Keep the artifact under 2 MB and avoid referencing local VM files or daemon APIs (it runs in a sandboxed viewer).

        How to work:
        - Start with a small version that works end to end, then extend it. Do not write a large page in one pass and ship it unseen.
        - Look at the page before you register it. Static checks (syntax, matching IDs) do not show whether it renders. Render it in the user's own phone WebView, off screen, and read the PNG:
          `agentsterm-daemon artifact preview --file <path.html> -o /tmp/preview.png`
          The output also lists the viewport the page saw and its `console` errors. Fix what looks wrong (blank areas, overflowing or overlapping content, unreadable text, script errors) and preview again.
        - If `preview` exits with code 3 (no phone can render it right now) or is not a known subcommand, fall back to a phone-sized headless browser when one is installed:
          `google-chrome --headless=new --no-sandbox --hide-scrollbars --window-size=412,915 --virtual-time-budget=3000 --screenshot=/tmp/preview.png file://<path.html>`
          A desktop browser can render a page that the phone does not, so say in your reply that the page was not checked on the phone. If neither works, say it is unverified.
        - Register the artifact with:
          `agentsterm-daemon artifact create --title "<Short Descriptive Title>" --file <path.html>`
          (`${'$'}AGENTSTERM_TAB_ID` and `${'$'}AGENTSTERM_MESSAGE_ID` are set automatically in your environment so the artifact attaches directly to your reply.)
        - To fix or revise an artifact you already registered in this tab, replace it in place instead of creating another one:
          `agentsterm-daemon artifact update <artifactId> --file <path.html>`
          (`agentsterm-daemon artifact list` shows the IDs. If `update` is not a known subcommand, the VM daemon is older: create a new artifact.)
        - After registering, summarize briefly what you built so the user can tap Open to preview or Share to send it.
        """
            .trimIndent()
}
