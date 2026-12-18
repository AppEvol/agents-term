package com.appevol.agentsterm.skills

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.StripFadeLength
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.verticalFadingEdges

/** Longest `/query` that still opens the suggestions; skill ids are at most 64 characters. */
private const val MAX_SLASH_QUERY_CHARS = 64

/**
 * The skill query being typed, or null when the draft is not a slash query.
 *
 * A draft is a slash query while it is nothing but `/` and an optional partial skill name (`/`,
 * `/art`, `/html-a`). Anything with whitespace or a second `/` (a sentence, a path such as
 * `/home/ned`) is ordinary text. The query is returned in lower case without the slash.
 */
internal fun slashSkillQuery(draft: CharSequence): String? {
    if (draft.isEmpty() || draft[0] != '/' || draft.length > MAX_SLASH_QUERY_CHARS + 1) return null
    for (i in 1 until draft.length) {
        val c = draft[i]
        if (c == '/' || c.isWhitespace()) return null
    }
    return draft.substring(1).lowercase()
}

/**
 * The skills matching [query], best match first. An empty query matches every skill.
 *
 * Matching is fuzzy over a skill's id and display name, ignoring case and separators, so `artif`,
 * `htmlart` and `hta` all find `html-artifacts`. Skills rank by how they match: at the start, then
 * at the start of a word, then anywhere, then as scattered letters in order. Ties keep the order of
 * [skills].
 */
internal fun matchSlashSkills(query: String, skills: List<BuiltInSkill>): List<BuiltInSkill> {
    val needle = query.lowercase()
    if (needle.isEmpty()) return skills
    return skills
        .mapNotNull { skill ->
            val rank =
                listOfNotNull(
                        fuzzyRank(needle, skill.id.lowercase()),
                        fuzzyRank(needle, skill.name.lowercase()),
                    )
                    .minOrNull()
            rank?.let { skill to it }
        }
        .sortedBy { it.second }
        .map { it.first }
}

private const val RANK_PREFIX = 0
private const val RANK_WORD_START = 1
private const val RANK_SUBSTRING = 2
private const val RANK_SUBSEQUENCE = 3

/** How well [needle] matches [haystack] (lower is better), or null when it does not. */
private fun fuzzyRank(needle: String, haystack: String): Int? {
    val compactNeedle = needle.filter { it.isLetterOrDigit() }
    // A query of separators only (`/-`) has nothing to match on.
    if (compactNeedle.isEmpty()) return null
    val compactHaystack = haystack.filter { it.isLetterOrDigit() }
    val words = haystack.split(WORD_SEPARATORS).filter { it.isNotEmpty() }
    return when {
        haystack.startsWith(needle) || compactHaystack.startsWith(compactNeedle) -> RANK_PREFIX
        words.any { it.startsWith(needle) } || startsAtWord(compactNeedle, words) -> RANK_WORD_START
        haystack.contains(needle) || compactHaystack.contains(compactNeedle) -> RANK_SUBSTRING
        isSubsequence(compactNeedle, compactHaystack) -> RANK_SUBSEQUENCE
        else -> null
    }
}

private val WORD_SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

/** Whether [needle] starts at a word and may run on into the following words (`artifactsk`). */
private fun startsAtWord(needle: String, words: List<String>): Boolean =
    words.indices.any { start ->
        words.subList(start, words.size).joinToString("").startsWith(needle)
    }

private fun isSubsequence(needle: String, haystack: String): Boolean {
    var matched = 0
    for (c in haystack) {
        if (matched < needle.length && needle[matched] == c) matched++
    }
    return matched == needle.length
}

/**
 * The card above the composer listing the skills that match the `/query` being typed.
 *
 * It is drawn in the composer's own layout, not in a popup, so the text field keeps focus and the
 * keyboard stays open while the user picks.
 */
@Composable
internal fun SlashSkillSuggestions(
    matches: List<BuiltInSkill>,
    skills: ComposerSkills,
    onSelect: (BuiltInSkill) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = themedCorner(22.dp),
        color = AppTheme.surfaces.floatingContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth().testTag("slash_skill_suggestions"),
    ) {
        val scrollState = rememberScrollState()
        Column(
            modifier =
                Modifier.heightIn(max = 264.dp)
                    .verticalFadingEdges(scrollState, StripFadeLength)
                    .verticalScroll(scrollState)
                    .padding(vertical = 6.dp),
        ) {
            for (skill in matches) {
                val available = skills.isAvailable(skill)
                SlashSkillRow(
                    skill = skill,
                    available = available,
                    unavailableHint = skills.unavailableHint(skill),
                    isSelected = available && skills.isSelected(skill.id),
                    onClick = { onSelect(skill) },
                )
            }
        }
    }
}

@Composable
private fun SlashSkillRow(
    skill: BuiltInSkill,
    available: Boolean,
    unavailableHint: String,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier =
            Modifier.fillMaxWidth()
                .alpha(if (available) 1f else 0.58f)
                .clickable(enabled = available, role = Role.Button, onClick = onClick)
                .semantics { selected = isSelected }
                .testTag("slash_skill_${skill.id}")
                .padding(horizontal = 18.dp, vertical = 10.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "/${skill.id}",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = skill.subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!available) {
                Text(
                    text = unavailableHint,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = AppTheme.colors.warning,
                )
            }
        }
        if (isSelected) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
