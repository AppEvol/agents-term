package com.appevol.agentsterm.ui.icons

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder

internal fun buildArrowDownward(): ImageVector =
    appIcon(name = "Rounded.ArrowDownward") {
        appIconPath() {
            moveTo(11f, 5f)
            verticalLineToRelative(11.17f)
            lineToRelative(-4.88f, -4.88f)
            curveToRelative(-0.39f, -0.39f, -1.03f, -0.39f, -1.42f, 0f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
            lineToRelative(6.59f, 6.59f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
            lineToRelative(6.59f, -6.59f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0f, -1.41f)
            curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
            lineTo(13f, 16.17f)
            verticalLineTo(5f)
            curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
            reflectiveCurveToRelative(-1f, 0.45f, -1f, 1f)
            close()
        }
    }

internal fun buildArrowUpward(): ImageVector =
    appIcon(name = "Rounded.ArrowUpward") {
        appIconPath() {
            moveTo(13f, 19f)
            verticalLineTo(7.83f)
            lineToRelative(4.88f, 4.88f)
            curveToRelative(0.39f, 0.39f, 1.03f, 0.39f, 1.42f, 0f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0f, -1.41f)
            lineToRelative(-6.59f, -6.59f)
            curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
            lineToRelative(-6.6f, 6.58f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
            lineTo(11f, 7.83f)
            verticalLineTo(19f)
            curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
            reflectiveCurveToRelative(1f, -0.45f, 1f, -1f)
            close()
        }
    }

internal fun buildAutoAwesome(): ImageVector =
    appIcon(name = "Rounded.AutoAwesome") {
        appIconPath() {
            appendAutoAwesomePart1()
            appendAutoAwesomePart2()
        }
    }

private fun PathBuilder.appendAutoAwesomePart1() {
    moveTo(19.46f, 8f)
    lineToRelative(0.79f, -1.75f)
    lineTo(22f, 5.46f)
    curveToRelative(0.39f, -0.18f, 0.39f, -0.73f, 0f, -0.91f)
    lineToRelative(-1.75f, -0.79f)
    lineTo(19.46f, 2f)
    curveToRelative(-0.18f, -0.39f, -0.73f, -0.39f, -0.91f, 0f)
    lineToRelative(-0.79f, 1.75f)
    lineTo(16f, 4.54f)
    curveToRelative(-0.39f, 0.18f, -0.39f, 0.73f, 0f, 0.91f)
    lineToRelative(1.75f, 0.79f)
    lineTo(18.54f, 8f)
    curveTo(18.72f, 8.39f, 19.28f, 8.39f, 19.46f, 8f)
    close()
    moveTo(11.5f, 9.5f)
    lineTo(9.91f, 6f)
    curveTo(9.56f, 5.22f, 8.44f, 5.22f, 8.09f, 6f)
    lineTo(6.5f, 9.5f)
    lineTo(3f, 11.09f)
    curveToRelative(-0.78f, 0.36f, -0.78f, 1.47f, 0f, 1.82f)
    lineToRelative(3.5f, 1.59f)
    lineTo(8.09f, 18f)
    curveToRelative(0.36f, 0.78f, 1.47f, 0.78f, 1.82f, 0f)
    lineToRelative(1.59f, -3.5f)
}

private fun PathBuilder.appendAutoAwesomePart2() {
    lineToRelative(3.5f, -1.59f)
    curveToRelative(0.78f, -0.36f, 0.78f, -1.47f, 0f, -1.82f)
    lineTo(11.5f, 9.5f)
    close()
    moveTo(18.54f, 16f)
    lineToRelative(-0.79f, 1.75f)
    lineTo(16f, 18.54f)
    curveToRelative(-0.39f, 0.18f, -0.39f, 0.73f, 0f, 0.91f)
    lineToRelative(1.75f, 0.79f)
    lineTo(18.54f, 22f)
    curveToRelative(0.18f, 0.39f, 0.73f, 0.39f, 0.91f, 0f)
    lineToRelative(0.79f, -1.75f)
    lineTo(22f, 19.46f)
    curveToRelative(0.39f, -0.18f, 0.39f, -0.73f, 0f, -0.91f)
    lineToRelative(-1.75f, -0.79f)
    lineTo(19.46f, 16f)
    curveTo(19.28f, 15.61f, 18.72f, 15.61f, 18.54f, 16f)
    close()
}

internal fun buildAutoFixHigh(): ImageVector =
    appIcon(name = "Rounded.AutoFixHigh") {
        appIconPath() {
            appendAutoFixHighPart1()
        }
        appIconPath() {
            appendAutoFixHighPart2()
        }
        appIconPath() {
            appendAutoFixHighPart3()
        }
        appIconPath() {
            appendAutoFixHighPart4()
        }
    }

private fun PathBuilder.appendAutoFixHighPart1() {
    moveTo(20.45f, 6f)
    lineToRelative(0.49f, -1.06f)
    lineTo(22f, 4.45f)
    curveToRelative(0.39f, -0.18f, 0.39f, -0.73f, 0f, -0.91f)
    lineToRelative(-1.06f, -0.49f)
    lineTo(20.45f, 2f)
    curveToRelative(-0.18f, -0.39f, -0.73f, -0.39f, -0.91f, 0f)
    lineToRelative(-0.49f, 1.06f)
    lineTo(18f, 3.55f)
    curveToRelative(-0.39f, 0.18f, -0.39f, 0.73f, 0f, 0.91f)
    lineToRelative(1.06f, 0.49f)
    lineTo(19.55f, 6f)
    curveTo(19.72f, 6.39f, 20.28f, 6.39f, 20.45f, 6f)
    close()
}

private fun PathBuilder.appendAutoFixHighPart2() {
    moveTo(8.95f, 6f)
    lineToRelative(0.49f, -1.06f)
    lineToRelative(1.06f, -0.49f)
    curveToRelative(0.39f, -0.18f, 0.39f, -0.73f, 0f, -0.91f)
    lineTo(9.44f, 3.06f)
    lineTo(8.95f, 2f)
    curveTo(8.78f, 1.61f, 8.22f, 1.61f, 8.05f, 2f)
    lineTo(7.56f, 3.06f)
    lineTo(6.5f, 3.55f)
    curveToRelative(-0.39f, 0.18f, -0.39f, 0.73f, 0f, 0.91f)
    lineToRelative(1.06f, 0.49f)
    lineTo(8.05f, 6f)
    curveTo(8.22f, 6.39f, 8.78f, 6.39f, 8.95f, 6f)
    close()
}

private fun PathBuilder.appendAutoFixHighPart3() {
    moveTo(19.55f, 13.5f)
    lineToRelative(-0.49f, 1.06f)
    lineTo(18f, 15.05f)
    curveToRelative(-0.39f, 0.18f, -0.39f, 0.73f, 0f, 0.91f)
    lineToRelative(1.06f, 0.49f)
    lineToRelative(0.49f, 1.06f)
    curveToRelative(0.18f, 0.39f, 0.73f, 0.39f, 0.91f, 0f)
    lineToRelative(0.49f, -1.06f)
    lineTo(22f, 15.95f)
    curveToRelative(0.39f, -0.18f, 0.39f, -0.73f, 0f, -0.91f)
    lineToRelative(-1.06f, -0.49f)
    lineToRelative(-0.49f, -1.06f)
    curveTo(20.28f, 13.11f, 19.72f, 13.11f, 19.55f, 13.5f)
    close()
}

private fun PathBuilder.appendAutoFixHighPart4() {
    moveTo(17.71f, 9.12f)
    lineToRelative(-2.83f, -2.83f)
    curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
    lineTo(2.29f, 17.46f)
    curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
    lineToRelative(2.83f, 2.83f)
    curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
    lineToRelative(11.17f, -11.17f)
    curveTo(18.1f, 10.15f, 18.1f, 9.51f, 17.71f, 9.12f)
    close()
    moveTo(14.21f, 11.21f)
    lineToRelative(-1.41f, -1.41f)
    lineToRelative(1.38f, -1.38f)
    lineToRelative(1.41f, 1.41f)
    lineTo(14.21f, 11.21f)
    close()
}

internal fun buildBrokenImage(): ImageVector =
    appIcon(name = "Rounded.BrokenImage") {
        appIconPath() {
            moveTo(21f, 5f)
            verticalLineToRelative(6.59f)
            lineToRelative(-2.29f, -2.3f)
            curveToRelative(-0.39f, -0.39f, -1.03f, -0.39f, -1.42f, 0f)
            lineTo(14f, 12.59f)
            lineTo(10.71f, 9.3f)
            curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
            lineTo(6f, 12.59f)
            lineTo(3f, 9.58f)
            lineTo(3f, 5f)
            curveToRelative(0f, -1.1f, 0.9f, -2f, 2f, -2f)
            horizontalLineToRelative(14f)
            curveToRelative(1.1f, 0f, 2f, 0.9f, 2f, 2f)
            close()
            moveTo(18f, 11.42f)
            lineToRelative(3f, 3.01f)
            lineTo(21f, 19f)
            curveToRelative(0f, 1.1f, -0.9f, 2f, -2f, 2f)
            lineTo(5f, 21f)
            curveToRelative(-1.1f, 0f, -2f, -0.9f, -2f, -2f)
            verticalLineToRelative(-6.58f)
            lineToRelative(2.29f, 2.29f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
            lineToRelative(3.3f, -3.3f)
            lineToRelative(3.29f, 3.29f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
            lineToRelative(3.3f, -3.28f)
            close()
        }
    }

internal fun buildBugReport(): ImageVector =
    appIcon(name = "Rounded.BugReport") {
        appIconPath() {
            appendBugReportPart1()
            appendBugReportPart2()
            appendBugReportPart3()
            appendBugReportPart4()
        }
    }

private fun PathBuilder.appendBugReportPart1() {
    moveTo(19f, 8f)
    horizontalLineToRelative(-1.81f)
    curveToRelative(-0.45f, -0.78f, -1.07f, -1.45f, -1.82f, -1.96f)
    lineToRelative(0.93f, -0.93f)
    curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0f, -1.41f)
    curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
    lineToRelative(-1.47f, 1.47f)
    curveTo(12.96f, 5.06f, 12.49f, 5f, 12f, 5f)
    reflectiveCurveToRelative(-0.96f, 0.06f, -1.41f, 0.17f)
    lineTo(9.11f, 3.7f)
    curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
    curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
    lineToRelative(0.92f, 0.93f)
    curveTo(7.88f, 6.55f, 7.26f, 7.22f, 6.81f, 8f)
    lineTo(5f, 8f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    reflectiveCurveToRelative(0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(1.09f)
}

private fun PathBuilder.appendBugReportPart2() {
    curveToRelative(-0.05f, 0.33f, -0.09f, 0.66f, -0.09f, 1f)
    verticalLineToRelative(1f)
    lineTo(5f, 12f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    reflectiveCurveToRelative(0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(1f)
    verticalLineToRelative(1f)
    curveToRelative(0f, 0.34f, 0.04f, 0.67f, 0.09f, 1f)
    lineTo(5f, 16f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    reflectiveCurveToRelative(0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(1.81f)
    curveToRelative(1.04f, 1.79f, 2.97f, 3f, 5.19f, 3f)
    reflectiveCurveToRelative(4.15f, -1.21f, 5.19f, -3f)
    lineTo(19f, 18f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    horizontalLineToRelative(-1.09f)
}

private fun PathBuilder.appendBugReportPart3() {
    curveToRelative(0.05f, -0.33f, 0.09f, -0.66f, 0.09f, -1f)
    verticalLineToRelative(-1f)
    horizontalLineToRelative(1f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    horizontalLineToRelative(-1f)
    verticalLineToRelative(-1f)
    curveToRelative(0f, -0.34f, -0.04f, -0.67f, -0.09f, -1f)
    lineTo(19f, 10f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    close()
    moveTo(13f, 16f)
    horizontalLineToRelative(-2f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    reflectiveCurveToRelative(0.45f, -1f, 1f, -1f)
    horizontalLineToRelative(2f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
}

private fun PathBuilder.appendBugReportPart4() {
    reflectiveCurveToRelative(-0.45f, 1f, -1f, 1f)
    close()
    moveTo(13f, 12f)
    horizontalLineToRelative(-2f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    reflectiveCurveToRelative(0.45f, -1f, 1f, -1f)
    horizontalLineToRelative(2f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    reflectiveCurveToRelative(-0.45f, 1f, -1f, 1f)
    close()
}

internal fun buildCheckBox(): ImageVector =
    appIcon(name = "Rounded.CheckBox") {
        appIconPath() {
            moveTo(19f, 3f)
            lineTo(5f, 3f)
            curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
            verticalLineToRelative(14f)
            curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
            horizontalLineToRelative(14f)
            curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
            lineTo(21f, 5f)
            curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
            close()
            moveTo(10.71f, 16.29f)
            curveToRelative(-0.39f, 0.39f, -1.02f, 0.39f, -1.41f, 0f)
            lineTo(5.71f, 12.7f)
            curveToRelative(-0.39f, -0.39f, -0.39f, -1.02f, 0f, -1.41f)
            curveToRelative(0.39f, -0.39f, 1.02f, -0.39f, 1.41f, 0f)
            lineTo(10f, 14.17f)
            lineToRelative(6.88f, -6.88f)
            curveToRelative(0.39f, -0.39f, 1.02f, -0.39f, 1.41f, 0f)
            curveToRelative(0.39f, 0.39f, 0.39f, 1.02f, 0f, 1.41f)
            lineToRelative(-7.58f, 7.59f)
            close()
        }
    }

internal fun buildCheckBoxOutlineBlank(): ImageVector =
    appIcon(name = "Rounded.CheckBoxOutlineBlank") {
        appIconPath() {
            moveTo(18f, 19f)
            lineTo(6f, 19f)
            curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
            lineTo(5f, 6f)
            curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f)
            horizontalLineToRelative(12f)
            curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
            verticalLineToRelative(12f)
            curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f)
            close()
            moveTo(19f, 3f)
            lineTo(5f, 3f)
            curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
            verticalLineToRelative(14f)
            curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
            horizontalLineToRelative(14f)
            curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
            lineTo(21f, 5f)
            curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
            close()
        }
    }

internal fun buildCloudUpload(): ImageVector =
    appIcon(name = "Rounded.CloudUpload") {
        appIconPath() {
            moveTo(19.35f, 10.04f)
            curveTo(18.67f, 6.59f, 15.64f, 4f, 12f, 4f)
            curveTo(9.11f, 4f, 6.6f, 5.64f, 5.35f, 8.04f)
            curveTo(2.34f, 8.36f, 0f, 10.91f, 0f, 14f)
            curveToRelative(0f, 3.31f, 2.69f, 6f, 6f, 6f)
            horizontalLineToRelative(13f)
            curveToRelative(2.76f, 0f, 5f, -2.24f, 5f, -5f)
            curveToRelative(0f, -2.64f, -2.05f, -4.78f, -4.65f, -4.96f)
            close()
            moveTo(14f, 13f)
            verticalLineToRelative(4f)
            horizontalLineToRelative(-4f)
            verticalLineToRelative(-4f)
            horizontalLineTo(7f)
            lineToRelative(4.65f, -4.65f)
            curveToRelative(0.2f, -0.2f, 0.51f, -0.2f, 0.71f, 0f)
            lineTo(17f, 13f)
            horizontalLineToRelative(-3f)
            close()
        }
    }

internal fun buildCode(): ImageVector =
    appIcon(name = "Rounded.Code") {
        appIconPath() {
            moveTo(8.7f, 15.9f)
            lineTo(4.8f, 12f)
            lineToRelative(3.9f, -3.9f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.01f, 0f, -1.4f)
            curveToRelative(-0.39f, -0.39f, -1.01f, -0.39f, -1.4f, 0f)
            lineToRelative(-4.59f, 4.59f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
            lineToRelative(4.59f, 4.6f)
            curveToRelative(0.39f, 0.39f, 1.01f, 0.39f, 1.4f, 0f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.01f, 0f, -1.4f)
            close()
            moveTo(15.3f, 15.9f)
            lineToRelative(3.9f, -3.9f)
            lineToRelative(-3.9f, -3.9f)
            curveToRelative(-0.39f, -0.39f, -0.39f, -1.01f, 0f, -1.4f)
            curveToRelative(0.39f, -0.39f, 1.01f, -0.39f, 1.4f, 0f)
            lineToRelative(4.59f, 4.59f)
            curveToRelative(0.39f, 0.39f, 0.39f, 1.02f, 0f, 1.41f)
            lineToRelative(-4.59f, 4.6f)
            curveToRelative(-0.39f, 0.39f, -1.01f, 0.39f, -1.4f, 0f)
            curveToRelative(-0.39f, -0.39f, -0.39f, -1.01f, 0f, -1.4f)
            close()
        }
    }

internal fun buildContentCopy(): ImageVector =
    appIcon(name = "Rounded.ContentCopy") {
        appIconPath() {
            appendContentCopyPart1()
            appendContentCopyPart2()
        }
    }

private fun PathBuilder.appendContentCopyPart1() {
    moveTo(15f, 20f)
    horizontalLineTo(5f)
    verticalLineTo(7f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    horizontalLineToRelative(0f)
    curveTo(3.45f, 6f, 3f, 6.45f, 3f, 7f)
    verticalLineToRelative(13f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(10f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    verticalLineToRelative(0f)
    curveTo(16f, 20.45f, 15.55f, 20f, 15f, 20f)
    close()
    moveTo(20f, 16f)
    verticalLineTo(4f)
    curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
    horizontalLineTo(9f)
    curveTo(7.9f, 2f, 7f, 2.9f, 7f, 4f)
    verticalLineToRelative(12f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(9f)
}

private fun PathBuilder.appendContentCopyPart2() {
    curveTo(19.1f, 18f, 20f, 17.1f, 20f, 16f)
    close()
    moveTo(18f, 16f)
    horizontalLineTo(9f)
    verticalLineTo(4f)
    horizontalLineToRelative(9f)
    verticalLineTo(16f)
    close()
}

internal fun buildContentPaste(): ImageVector =
    appIcon(name = "Rounded.ContentPaste") {
        appIconPath() {
            appendContentPastePart1()
            appendContentPastePart2()
        }
    }

private fun PathBuilder.appendContentPastePart1() {
    moveTo(19f, 2f)
    horizontalLineToRelative(-4.18f)
    curveTo(14.4f, 0.84f, 13.3f, 0f, 12f, 0f)
    reflectiveCurveTo(9.6f, 0.84f, 9.18f, 2f)
    lineTo(5f, 2f)
    curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
    verticalLineToRelative(16f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(14f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    lineTo(21f, 4f)
    curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
    close()
    moveTo(12f, 2f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    reflectiveCurveToRelative(-0.45f, 1f, -1f, 1f)
    reflectiveCurveToRelative(-1f, -0.45f, -1f, -1f)
    reflectiveCurveToRelative(0.45f, -1f, 1f, -1f)
}

private fun PathBuilder.appendContentPastePart2() {
    close()
    moveTo(18f, 20f)
    lineTo(6f, 20f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    lineTo(5f, 5f)
    curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f)
    horizontalLineToRelative(1f)
    verticalLineToRelative(1f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(6f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    lineTo(17f, 4f)
    horizontalLineToRelative(1f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    verticalLineToRelative(14f)
    curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f)
    close()
}

internal fun buildDataUsage(): ImageVector =
    appIcon(name = "Rounded.DataUsage") {
        appIconPath() {
            appendDataUsagePart1()
            appendDataUsagePart2()
        }
    }

private fun PathBuilder.appendDataUsagePart1() {
    moveTo(13f, 3.87f)
    verticalLineToRelative(0.02f)
    curveToRelative(0f, 0.67f, 0.45f, 1.23f, 1.08f, 1.43f)
    curveTo(16.93f, 6.21f, 19f, 8.86f, 19f, 12f)
    curveToRelative(0f, 0.52f, -0.06f, 1.01f, -0.17f, 1.49f)
    curveToRelative(-0.14f, 0.64f, 0.12f, 1.3f, 0.69f, 1.64f)
    lineToRelative(0.01f, 0.01f)
    curveToRelative(0.86f, 0.5f, 1.98f, 0.05f, 2.21f, -0.91f)
    curveToRelative(0.17f, -0.72f, 0.26f, -1.47f, 0.26f, -2.23f)
    curveToRelative(0f, -4.5f, -2.98f, -8.32f, -7.08f, -9.57f)
    curveToRelative(-0.95f, -0.29f, -1.92f, 0.44f, -1.92f, 1.44f)
    close()
    moveTo(10.94f, 18.92f)
    curveToRelative(-2.99f, -0.43f, -5.42f, -2.86f, -5.86f, -5.84f)
    curveToRelative(-0.54f, -3.6f, 1.66f, -6.77f, 4.83f, -7.76f)
    curveToRelative(0.64f, -0.19f, 1.09f, -0.76f, 1.09f, -1.43f)
}

private fun PathBuilder.appendDataUsagePart2() {
    verticalLineToRelative(-0.02f)
    curveToRelative(0f, -1f, -0.97f, -1.73f, -1.93f, -1.44f)
    curveToRelative(-4.51f, 1.38f, -7.66f, 5.86f, -6.98f, 10.96f)
    curveToRelative(0.59f, 4.38f, 4.13f, 7.92f, 8.51f, 8.51f)
    curveToRelative(3.14f, 0.42f, 6.04f, -0.61f, 8.13f, -2.53f)
    curveToRelative(0.74f, -0.68f, 0.61f, -1.89f, -0.26f, -2.39f)
    curveToRelative(-0.58f, -0.34f, -1.3f, -0.23f, -1.8f, 0.22f)
    curveToRelative(-1.47f, 1.34f, -3.51f, 2.05f, -5.73f, 1.72f)
    close()
}

internal fun buildDeleteOutline(): ImageVector =
    appIcon(name = "Rounded.DeleteOutline") {
        appIconPath() {
            appendDeleteOutlinePart1()
            appendDeleteOutlinePart2()
        }
    }

private fun PathBuilder.appendDeleteOutlinePart1() {
    moveTo(6f, 19f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(8f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    lineTo(18f, 9f)
    curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
    lineTo(8f, 7f)
    curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
    verticalLineToRelative(10f)
    close()
    moveTo(9f, 9f)
    horizontalLineToRelative(6f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    verticalLineToRelative(8f)
    curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f)
    lineTo(9f, 19f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    verticalLineToRelative(-8f)
    curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f)
    close()
    moveTo(15.5f, 4f)
    lineToRelative(-0.71f, -0.71f)
}

private fun PathBuilder.appendDeleteOutlinePart2() {
    curveToRelative(-0.18f, -0.18f, -0.44f, -0.29f, -0.7f, -0.29f)
    lineTo(9.91f, 3f)
    curveToRelative(-0.26f, 0f, -0.52f, 0.11f, -0.7f, 0.29f)
    lineTo(8.5f, 4f)
    lineTo(6f, 4f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    reflectiveCurveToRelative(0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(12f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    horizontalLineToRelative(-2.5f)
    close()
}

internal fun buildDeleteSweep(): ImageVector =
    appIcon(name = "Rounded.DeleteSweep") {
        appIconPath() {
            appendDeleteSweepPart1()
            appendDeleteSweepPart2()
            appendDeleteSweepPart3()
        }
    }

private fun PathBuilder.appendDeleteSweepPart1() {
    moveTo(16f, 16f)
    horizontalLineToRelative(2f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    reflectiveCurveToRelative(-0.45f, 1f, -1f, 1f)
    horizontalLineToRelative(-2f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    reflectiveCurveToRelative(0.45f, -1f, 1f, -1f)
    close()
    moveTo(16f, 8f)
    horizontalLineToRelative(5f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    reflectiveCurveToRelative(-0.45f, 1f, -1f, 1f)
    horizontalLineToRelative(-5f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    reflectiveCurveToRelative(0.45f, -1f, 1f, -1f)
    close()
    moveTo(16f, 12f)
    horizontalLineToRelative(4f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
}

private fun PathBuilder.appendDeleteSweepPart2() {
    reflectiveCurveToRelative(-0.45f, 1f, -1f, 1f)
    horizontalLineToRelative(-4f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    reflectiveCurveToRelative(0.45f, -1f, 1f, -1f)
    close()
    moveTo(3f, 18f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(6f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    lineTo(13f, 8f)
    lineTo(3f, 8f)
    verticalLineToRelative(10f)
    close()
    moveTo(13f, 5f)
    horizontalLineToRelative(-2f)
    lineToRelative(-0.71f, -0.71f)
    curveToRelative(-0.18f, -0.18f, -0.44f, -0.29f, -0.7f, -0.29f)
    lineTo(6.41f, 4f)
    curveToRelative(-0.26f, 0f, -0.52f, 0.11f, -0.7f, 0.29f)
    lineTo(5f, 5f)
    lineTo(3f, 5f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
}

private fun PathBuilder.appendDeleteSweepPart3() {
    reflectiveCurveToRelative(0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(10f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    close()
}

internal fun buildDesktopWindows(): ImageVector =
    appIcon(name = "Filled.DesktopWindows") {
        appIconPath() {
            moveTo(21f, 2f)
            horizontalLineTo(3f)
            curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
            verticalLineToRelative(12f)
            curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
            horizontalLineToRelative(7f)
            verticalLineToRelative(2f)
            horizontalLineTo(8f)
            verticalLineToRelative(2f)
            horizontalLineToRelative(8f)
            verticalLineToRelative(-2f)
            horizontalLineToRelative(-2f)
            verticalLineToRelative(-2f)
            horizontalLineToRelative(7f)
            curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
            verticalLineTo(4f)
            curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
            close()
            moveTo(21f, 16f)
            horizontalLineTo(3f)
            verticalLineTo(4f)
            horizontalLineToRelative(18f)
            verticalLineToRelative(12f)
            close()
        }
    }

internal fun buildDescription(): ImageVector =
    appIcon(name = "Rounded.Description") {
        appIconPath() {
            appendDescriptionPart1()
            appendDescriptionPart2()
        }
    }

private fun PathBuilder.appendDescriptionPart1() {
    moveTo(14.59f, 2.59f)
    curveToRelative(-0.38f, -0.38f, -0.89f, -0.59f, -1.42f, -0.59f)
    lineTo(6f, 2f)
    curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
    verticalLineToRelative(16f)
    curveToRelative(0f, 1.1f, 0.89f, 2f, 1.99f, 2f)
    lineTo(18f, 22f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    lineTo(20f, 8.83f)
    curveToRelative(0f, -0.53f, -0.21f, -1.04f, -0.59f, -1.41f)
    lineToRelative(-4.82f, -4.83f)
    close()
    moveTo(15f, 18f)
    lineTo(9f, 18f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    reflectiveCurveToRelative(0.45f, -1f, 1f, -1f)
    horizontalLineToRelative(6f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    reflectiveCurveToRelative(-0.45f, 1f, -1f, 1f)
    close()
}

private fun PathBuilder.appendDescriptionPart2() {
    moveTo(15f, 14f)
    lineTo(9f, 14f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    reflectiveCurveToRelative(0.45f, -1f, 1f, -1f)
    horizontalLineToRelative(6f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    reflectiveCurveToRelative(-0.45f, 1f, -1f, 1f)
    close()
    moveTo(13f, 8f)
    lineTo(13f, 3.5f)
    lineTo(18.5f, 9f)
    lineTo(14f, 9f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    close()
}

internal fun buildDownload(): ImageVector =
    appIcon(name = "Rounded.Download") {
        appIconPath() {
            moveTo(16.59f, 9f)
            horizontalLineTo(15f)
            verticalLineTo(4f)
            curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
            horizontalLineToRelative(-4f)
            curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
            verticalLineToRelative(5f)
            horizontalLineTo(7.41f)
            curveToRelative(-0.89f, 0f, -1.34f, 1.08f, -0.71f, 1.71f)
            lineToRelative(4.59f, 4.59f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
            lineToRelative(4.59f, -4.59f)
            curveToRelative(0.63f, -0.63f, 0.19f, -1.71f, -0.7f, -1.71f)
            close()
            moveTo(5f, 19f)
            curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
            horizontalLineToRelative(12f)
            curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
            reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
            horizontalLineTo(6f)
            curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
            close()
        }
    }

internal fun buildCheckCircleOutline(): ImageVector =
    appIcon(name = "Rounded.CheckCircleOutline") {
        appIconPath {
            moveTo(12f, 2f)
            curveTo(6.48f, 2f, 2f, 6.48f, 2f, 12f)
            reflectiveCurveToRelative(4.48f, 10f, 10f, 10f)
            reflectiveCurveToRelative(10f, -4.48f, 10f, -10f)
            reflectiveCurveTo(17.52f, 2f, 12f, 2f)
            close()
            moveTo(12f, 20f)
            curveToRelative(-4.41f, 0f, -8f, -3.59f, -8f, -8f)
            reflectiveCurveToRelative(3.59f, -8f, 8f, -8f)
            reflectiveCurveToRelative(8f, 3.59f, 8f, 8f)
            reflectiveCurveToRelative(-3.59f, 8f, -8f, 8f)
            close()
            moveTo(15.88f, 9.29f)
            lineTo(10f, 15.17f)
            lineToRelative(-1.88f, -1.88f)
            curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
            lineToRelative(2.59f, 2.59f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
            lineTo(17.3f, 10.7f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0f, -1.41f)
            curveToRelative(-0.39f, -0.39f, -1.03f, -0.39f, -1.42f, 0f)
            close()
        }
    }
