package com.appevol.agentsterm.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

data class AccessibilityViolation(
    val kind: String,
    val nodeSummary: String,
    val detail: String,
)

data class AccessibilityAuditConfig(
    val minTouchTargetDp: Float = 47.5f,
    val minIconControlSizeDp: Float = 31.5f,
    val exemptTouchTargetTags: Set<String> = emptySet(),
    val exemptLabelTags: Set<String> = emptySet(),
)

private class AccessibilityAuditCollector(private val config: AccessibilityAuditConfig) {
    val violations = mutableListOf<AccessibilityViolation>()
    val matchedTouchExemptions = mutableSetOf<String>()
    val matchedLabelExemptions = mutableSetOf<String>()
    var interactiveCount = 0

    fun visit(node: SemanticsNode) {
        if (node.isInteractive() && node.isVisibleOnScreen() && !node.isSyntheticLinkTestMarker()) {
            interactiveCount++
            auditInteractiveNode(node)
        }
        for (child in node.children) {
            visit(child)
        }
    }

    private fun auditInteractiveNode(node: SemanticsNode) {
        val tag = node.config.getOrNull(SemanticsProperties.TestTag)
        val summary = node.describeForAudit()
        checkLabel(node, tag, summary)
        if (node.config.getOrNull(SemanticsProperties.Disabled) == null) {
            checkTouchTarget(node, tag, summary)
        }
    }

    private fun checkLabel(node: SemanticsNode, tag: String?, summary: String) {
        if (node.hasAccessibleLabel()) return
        if (tag != null && tag in config.exemptLabelTags) {
            matchedLabelExemptions += tag
        } else {
            violations +=
                AccessibilityViolation(
                    kind = "missing-label",
                    nodeSummary = summary,
                    detail =
                        "Interactive node has no Text, EditableText, ContentDescription, or StateDescription",
                )
        }
    }

    private fun checkTouchTarget(node: SemanticsNode, tag: String?, summary: String) {
        val density = node.layoutInfo.density.density.coerceAtLeast(1f)
        val touchWidthDp = node.touchBoundsInRoot.width / density
        val touchHeightDp = node.touchBoundsInRoot.height / density
        val measuredWidthDp = node.size.width / density
        val measuredHeightDp = node.size.height / density
        val touchTooSmall =
            touchWidthDp < config.minTouchTargetDp || touchHeightDp < config.minTouchTargetDp
        val iconTooSmall =
            node.isIconOnlyControl() &&
                (measuredWidthDp < config.minIconControlSizeDp ||
                    measuredHeightDp < config.minIconControlSizeDp)
        if (!touchTooSmall && !iconTooSmall) return
        if (tag != null && tag in config.exemptTouchTargetTags) {
            matchedTouchExemptions += tag
            return
        }
        val detail =
            if (touchTooSmall) {
                "touchBoundsInRoot is %.1fdp x %.1fdp (expected >= 48dp x 48dp)"
                    .format(touchWidthDp, touchHeightDp)
            } else {
                "icon control size is %.1fdp x %.1fdp (expected >= 32dp x 32dp)"
                    .format(measuredWidthDp, measuredHeightDp)
            }
        violations +=
            AccessibilityViolation(
                kind = "small-touch-target",
                nodeSummary = summary,
                detail = detail,
            )
    }

    fun recordStaleExemptions() {
        for (stale in (config.exemptTouchTargetTags - matchedTouchExemptions).sorted()) {
            violations +=
                AccessibilityViolation(
                    kind = "stale-exemption",
                    nodeSummary = "tag=$stale",
                    detail = "Touch-target exemption is no longer needed — remove it",
                )
        }
        for (stale in (config.exemptLabelTags - matchedLabelExemptions).sorted()) {
            violations +=
                AccessibilityViolation(
                    kind = "stale-exemption",
                    nodeSummary = "tag=$stale",
                    detail = "Label exemption is no longer needed — remove it",
                )
        }
    }
}

/**
 * Walks the merged Compose semantics tree (what TalkBack and Switch Access see) and verifies:
 * 1. Every interactive control exposes a non-blank accessible label (text, editable text, content
 *    description, or state description).
 * 2. Every enabled interactive control meets Compose's touch target (`touchBoundsInRoot >= 48.dp`),
 *    and every icon-only interactive control (no text/editable text) has a non-cramped measured
 *    size (`node.size >= 32.dp`, unaffected by Robolectric text metrics or viewport clipping),
 *    unless explicitly exempted by testTag.
 * 3. Every exemption in [AccessibilityAuditConfig] is actively matched (stale exemptions fail).
 */
fun ComposeTestRule.assertAccessible(
    sceneName: String,
    config: AccessibilityAuditConfig = AccessibilityAuditConfig(),
) {
    waitForIdle()
    val roots = onAllNodes(isRoot(), useUnmergedTree = false).fetchSemanticsNodes()
    assertTrue("Expected at least one semantics root for '$sceneName'", roots.isNotEmpty())
    val collector = AccessibilityAuditCollector(config)
    for (root in roots) {
        collector.visit(root)
    }
    assertTrue(
        "Expected at least one interactive node in '$sceneName'",
        collector.interactiveCount > 0,
    )
    collector.recordStaleExemptions()

    if (collector.violations.isNotEmpty()) {
        val message = buildString {
            appendLine(
                "Accessibility audit failed for '$sceneName' (${collector.violations.size} finding(s)):",
            )
            for (v in collector.violations) {
                appendLine("  - [${v.kind}] ${v.nodeSummary}: ${v.detail}")
            }
        }
        fail(message)
    }
}

private fun SemanticsNode.isInteractive(): Boolean {
    val cfg = config
    return cfg.contains(SemanticsActions.OnClick) ||
        cfg.contains(SemanticsActions.OnLongClick) ||
        cfg.contains(SemanticsActions.SetText) ||
        cfg.contains(SemanticsProperties.ToggleableState) ||
        cfg.contains(SemanticsProperties.Selected)
}

private fun SemanticsNode.isVisibleOnScreen(): Boolean {
    val b = boundsInRoot
    return b.width > 0f && b.height > 0f
}

/**
 * Compose Foundation emits a synthetic, zero-label `LinkTestMarker` semantics node alongside text
 * containing `LinkAnnotation` (for UI test helpers); TalkBack reads the link from the parent `Text`
 * node's `ClickableSpan`.
 */
private fun SemanticsNode.isSyntheticLinkTestMarker(): Boolean = config.any { (key, _) ->
    key.name == "LinkTestMarker"
}

private fun SemanticsNode.isIconOnlyControl(): Boolean {
    val hasText = config.getOrNull(SemanticsProperties.Text)?.any { it.text.isNotBlank() } == true
    val hasEditable = config.contains(SemanticsProperties.EditableText)
    return !hasText && !hasEditable
}

private fun SemanticsNode.hasOwnAccessibleLabel(): Boolean {
    val cfg = config
    if (cfg.getOrNull(SemanticsProperties.ContentDescription)?.any { it.isNotBlank() } == true) {
        return true
    }
    if (cfg.getOrNull(SemanticsProperties.Text)?.any { it.text.isNotBlank() } == true) {
        return true
    }
    if (cfg.getOrNull(SemanticsProperties.EditableText)?.text?.isNotBlank() == true) {
        return true
    }
    return cfg.getOrNull(SemanticsProperties.StateDescription)?.isNotBlank() == true
}

private fun SemanticsNode.hasAccessibleLabel(): Boolean =
    hasOwnAccessibleLabel() || children.any { it.hasAccessibleLabel() }

private fun SemanticsNode.describeForAudit(): String {
    val cfg = config
    val parts = mutableListOf<String>()
    cfg.getOrNull(SemanticsProperties.TestTag)?.let { parts += "tag='$it'" }
    cfg.getOrNull(SemanticsProperties.Role)?.let { parts += "role=$it" }
    cfg.getOrNull(SemanticsProperties.ContentDescription)
        ?.firstOrNull { it.isNotBlank() }
        ?.let { parts += "desc='${it.take(32)}'" }
    cfg.getOrNull(SemanticsProperties.Text)
        ?.firstOrNull { it.text.isNotBlank() }
        ?.let { parts += "text='${it.text.take(32)}'" }
    if (parts.isEmpty()) {
        val density = layoutInfo.density.density.coerceAtLeast(1f)
        val b = boundsInRoot
        val keys = cfg.map { (k, _) -> k.name }.sorted().joinToString(",")
        parts +=
            "id=$id bounds=%.0fx%.0fdp@(%.0f,%.0f) keys=[%s]"
                .format(
                    b.width / density,
                    b.height / density,
                    b.left / density,
                    b.top / density,
                    keys,
                )
    }
    return parts.joinToString(", ")
}
