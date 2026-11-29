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

    override fun isAvailable(serverInfo: ServerInfo?): Boolean = serverInfo?.supportsSkills == true && serverInfo.supportsArtifacts

    override val instructions: String = """
        The user enabled the HTML Artifacts skill for this message. Fulfill their request by building
        a polished, self-contained HTML artifact and registering it with the AgentsTerm daemon so it
        appears as an interactive preview card in this chat.

        Requirements:
        - Build a single self-contained UTF-8 `.html` file with inline `<style>` CSS and inline `<script>` JS (no external CDN scripts, stylesheets, or network dependencies required to work).
        - Design for mobile screens first: include `<meta name="viewport" content="width=device-width, initial-scale=1">`, responsive layout, readable typography, and touch-friendly controls.
        - Keep the artifact under 2 MB and avoid referencing local VM files or daemon APIs (it runs in a sandboxed viewer).
        - Register the artifact with:
          `agentsterm-daemon artifact create --title "<Short Descriptive Title>" --file <path.html>`
          (`${'$'}AGENTSTERM_TAB_ID` and `${'$'}AGENTSTERM_MESSAGE_ID` are set automatically in your environment so the artifact attaches directly to your reply.)
        - After registering, summarize briefly what you built so the user can tap Open to preview or Share to send it.
    """.trimIndent()
}
