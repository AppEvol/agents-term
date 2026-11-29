package com.appevol.agentsterm.skills

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.vector.ImageVector
import com.appevol.agentsterm.data.MessageSkillPayload
import com.appevol.agentsterm.data.MessageSkillRef
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.SkillCapabilities
import com.appevol.agentsterm.data.TabRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Definition of a built-in composer skill that users can attach to a single outgoing prompt.
 *
 * To add a new built-in skill, create a folder/file under `app/src/skills/<slug>/` implementing
 * [BuiltInSkill] and register it in [SkillRegistry.all].
 */
@Immutable
interface BuiltInSkill {
    /** Stable wire identifier matching `^[a-z0-9][a-z0-9_-]{0,63}$`. */
    val id: String

    /** Short display name shown in the Skills picker, composer chips, and message pills. */
    val name: String

    /** Concise single-line explanation shown under [name] in the Skills picker. */
    val subtitle: String

    /** Vector icon rendered in the Skills picker, composer chips, and chat pills. */
    val icon: ImageVector

    /**
     * Detailed instructions injected by the daemon into the agent prompt for the next turn only.
     */
    val instructions: String

    /** Hint shown when [isAvailable] returns false for the connected daemon. */
    val unavailableHint: String
        get() = DEFAULT_UNAVAILABLE_HINT

    /** Whether the connected daemon satisfies this skill's capability requirements. */
    fun isAvailable(serverInfo: ServerInfo?): Boolean = serverInfo?.supportsSkills == true

    fun toWirePayload(): MessageSkillPayload =
        MessageSkillPayload(
            id = id,
            name = name,
            instructions = instructions,
        )

    fun toSkillRef(): MessageSkillRef =
        MessageSkillRef(
            id = id,
            name = name,
        )

    companion object {
        const val DEFAULT_UNAVAILABLE_HINT = "Update daemon to use"
        val ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")
        const val MAX_NAME_CHARS = 80
    }
}

/** Skills are available on agent tabs (not shell tabs). */
fun skillsEnabledForTab(tab: TabRecord?): Boolean = tab != null && tab.agent != "shell"

/**
 * Holds pending next-message-only skill selections per tab. Switching tabs preserves each tab's
 * pending selection; sending, queueing, or interrupt-sending atomically consumes and clears the
 * tab's selection via [takeActive].
 */
class SkillController(
    private val registry: List<BuiltInSkill> = SkillRegistry.all,
    private val onLimitReached: (Int) -> Unit = {},
) {
    private val _activeIdsByTab = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val activeIdsByTab: StateFlow<Map<String, List<String>>> = _activeIdsByTab.asStateFlow()

    fun activeSkills(tabId: String, serverInfo: ServerInfo? = null): List<BuiltInSkill> =
        resolveIds(
            _activeIdsByTab.value[tabId].orEmpty(),
            serverInfo,
        )

    /** Toggles [skillId] for [tabId]. Returns true if the skill is now active, false otherwise. */
    fun toggle(
        tabId: String,
        skillId: String,
        maxPerMessage: Int = SkillCapabilities.DEFAULT_MAX_SKILLS_PER_MESSAGE,
    ): Boolean {
        if (registry.none { it.id == skillId }) return false
        val limit = maxPerMessage.coerceAtLeast(1)
        var activated = false
        var hitLimit = false
        _activeIdsByTab.update { all ->
            hitLimit = false
            val current = all[tabId].orEmpty()
            if (skillId in current) {
                activated = false
                val remaining = current.filterNot { it == skillId }
                if (remaining.isEmpty()) all - tabId else all + (tabId to remaining)
            } else if (current.size >= limit) {
                hitLimit = true
                activated = false
                all
            } else {
                activated = true
                all + (tabId to (current + skillId))
            }
        }
        if (hitLimit) {
            onLimitReached(limit)
        }
        return activated
    }

    fun remove(tabId: String, skillId: String) {
        _activeIdsByTab.update { all ->
            val current = all[tabId] ?: return@update all
            val remaining = current.filterNot { it == skillId }
            if (remaining.isEmpty()) all - tabId else all + (tabId to remaining)
        }
    }

    fun clear(tabId: String) {
        _activeIdsByTab.update { all -> if (tabId in all) all - tabId else all }
    }

    /**
     * Atomically consumes and clears the active skills for [tabId] (next-message-only semantics).
     * When [serverInfo] is provided, filters out any skills whose daemon capability is unavailable
     * and caps the returned list at `serverInfo.skills.maxPerMessage`.
     */
    fun takeActive(tabId: String, serverInfo: ServerInfo? = null): List<BuiltInSkill> {
        var takenIds: List<String> = emptyList()
        _activeIdsByTab.update { all ->
            takenIds = all[tabId].orEmpty()
            if (tabId in all) all - tabId else all
        }
        val resolved = resolveIds(takenIds, serverInfo)
        val maxCount =
            (serverInfo?.skills?.maxPerMessage ?: SkillCapabilities.DEFAULT_MAX_SKILLS_PER_MESSAGE)
                .coerceAtLeast(1)
        return resolved.take(maxCount)
    }

    /** Consumes active skills for [tabId] and converts them directly to outgoing wire payloads. */
    fun takeActivePayloads(
        tabId: String,
        serverInfo: ServerInfo? = null,
    ): List<MessageSkillPayload> = takeActive(tabId, serverInfo).map { it.toWirePayload() }

    /** Resolves stored skill refs back into outgoing wire payloads (e.g. for retry actions). */
    fun resolveAvailablePayloads(
        refs: List<MessageSkillRef>,
        serverInfo: ServerInfo?,
    ): List<MessageSkillPayload> =
        resolveIds(refs.map { it.id }, serverInfo).map { it.toWirePayload() }

    private fun resolveIds(ids: List<String>, serverInfo: ServerInfo?): List<BuiltInSkill> {
        if (ids.isEmpty()) return emptyList()
        val byId = registry.associateBy { it.id }
        val resolved = LinkedHashSet<BuiltInSkill>(ids.size)
        for (id in ids) {
            val skill = byId[id] ?: continue
            if (serverInfo == null || skill.isAvailable(serverInfo)) {
                resolved += skill
            }
        }
        return resolved.toList()
    }
}

/** What the composer needs to offer built-in skills. Absent on shell tabs. */
@Immutable
data class ComposerSkills(
    val allSkills: List<BuiltInSkill>,
    val active: List<BuiltInSkill>,
    val serverInfo: ServerInfo?,
    val onToggle: (String) -> Unit,
    val onRemove: (String) -> Unit,
) {
    fun isAvailable(skill: BuiltInSkill): Boolean = skill.isAvailable(serverInfo)

    fun isSelected(skillId: String): Boolean = active.any { it.id == skillId }
}
