package com.appevol.agentsterm.skills

import com.appevol.agentsterm.skills.browser.BrowserSkill
import com.appevol.agentsterm.skills.htmlartifacts.HtmlArtifactsSkill

/**
 * Central registry of built-in skills shipped with AgentsTerm.
 *
 * Adding a new built-in skill requires only creating a skill folder/file under
 * `android/app/src/main/java/com/appevol/agentsterm/skills/` implementing [BuiltInSkill] and
 * listing it in [all].
 */
object SkillRegistry {
    val all: List<BuiltInSkill> =
        listOf(
            HtmlArtifactsSkill,
            BrowserSkill,
        )

    private val byIdMap: Map<String, BuiltInSkill> = all.associateBy { it.id }

    fun byId(id: String): BuiltInSkill? = byIdMap[id]

    fun resolveAll(ids: Iterable<String>): List<BuiltInSkill> =
        ids.mapNotNull { byIdMap[it] }.distinctBy { it.id }
}
