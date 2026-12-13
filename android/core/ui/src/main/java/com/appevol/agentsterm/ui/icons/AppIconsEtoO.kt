package com.appevol.agentsterm.ui.icons

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder

internal fun buildErrorOutline(): ImageVector =
    appIcon(name = "Rounded.ErrorOutline") {
        appIconPath() {
            appendErrorOutlinePart1()
            appendErrorOutlinePart2()
        }
    }

private fun PathBuilder.appendErrorOutlinePart1() {
    moveTo(12f, 7f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    verticalLineToRelative(4f)
    curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f)
    reflectiveCurveToRelative(-1f, -0.45f, -1f, -1f)
    lineTo(11f, 8f)
    curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f)
    close()
    moveTo(11.99f, 2f)
    curveTo(6.47f, 2f, 2f, 6.48f, 2f, 12f)
    reflectiveCurveToRelative(4.47f, 10f, 9.99f, 10f)
    curveTo(17.52f, 22f, 22f, 17.52f, 22f, 12f)
    reflectiveCurveTo(17.52f, 2f, 11.99f, 2f)
    close()
    moveTo(12f, 20f)
    curveToRelative(-4.42f, 0f, -8f, -3.58f, -8f, -8f)
    reflectiveCurveToRelative(3.58f, -8f, 8f, -8f)
}

private fun PathBuilder.appendErrorOutlinePart2() {
    reflectiveCurveToRelative(8f, 3.58f, 8f, 8f)
    reflectiveCurveToRelative(-3.58f, 8f, -8f, 8f)
    close()
    moveTo(13f, 17f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(-2f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(2f)
    close()
}

internal fun buildExpandLess(): ImageVector =
    appIcon(name = "Rounded.ExpandLess") {
        appIconPath() {
            moveTo(11.29f, 8.71f)
            lineTo(6.7f, 13.3f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
            lineTo(12f, 10.83f)
            lineToRelative(3.88f, 3.88f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0f, -1.41f)
            lineTo(12.7f, 8.71f)
            curveToRelative(-0.38f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
            close()
        }
    }

internal fun buildExpandMore(): ImageVector =
    appIcon(name = "Rounded.ExpandMore") {
        appIconPath() {
            moveTo(15.88f, 9.29f)
            lineTo(12f, 13.17f)
            lineTo(8.12f, 9.29f)
            curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
            lineToRelative(4.59f, 4.59f)
            curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
            lineToRelative(4.59f, -4.59f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0f, -1.41f)
            curveToRelative(-0.39f, -0.38f, -1.03f, -0.39f, -1.42f, 0f)
            close()
        }
    }

internal fun buildFolder(): ImageVector =
    appIcon(name = "Rounded.Folder") {
        appIconPath() {
            moveTo(10.59f, 4.59f)
            curveTo(10.21f, 4.21f, 9.7f, 4f, 9.17f, 4f)
            horizontalLineTo(4f)
            curveToRelative(-1.1f, 0f, -1.99f, 0.9f, -1.99f, 2f)
            lineTo(2f, 18f)
            curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
            horizontalLineToRelative(16f)
            curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
            verticalLineTo(8f)
            curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
            horizontalLineToRelative(-8f)
            lineToRelative(-1.41f, -1.41f)
            close()
        }
    }

internal fun buildHistory(): ImageVector =
    appIcon(name = "Rounded.History") {
        appIconPath() {
            appendHistoryPart1()
            appendHistoryPart2()
        }
    }

private fun PathBuilder.appendHistoryPart1() {
    moveTo(13.26f, 3f)
    curveTo(8.17f, 2.86f, 4f, 6.95f, 4f, 12f)
    lineTo(2.21f, 12f)
    curveToRelative(-0.45f, 0f, -0.67f, 0.54f, -0.35f, 0.85f)
    lineToRelative(2.79f, 2.8f)
    curveToRelative(0.2f, 0.2f, 0.51f, 0.2f, 0.71f, 0f)
    lineToRelative(2.79f, -2.8f)
    curveToRelative(0.31f, -0.31f, 0.09f, -0.85f, -0.36f, -0.85f)
    lineTo(6f, 12f)
    curveToRelative(0f, -3.9f, 3.18f, -7.05f, 7.1f, -7f)
    curveToRelative(3.72f, 0.05f, 6.85f, 3.18f, 6.9f, 6.9f)
    curveToRelative(0.05f, 3.91f, -3.1f, 7.1f, -7f, 7.1f)
    curveToRelative(-1.61f, 0f, -3.1f, -0.55f, -4.28f, -1.48f)
    curveToRelative(-0.4f, -0.31f, -0.96f, -0.28f, -1.32f, 0.08f)
    curveToRelative(-0.42f, 0.42f, -0.39f, 1.13f, 0.08f, 1.49f)
    curveTo(9f, 20.29f, 10.91f, 21f, 13f, 21f)
}

private fun PathBuilder.appendHistoryPart2() {
    curveToRelative(5.05f, 0f, 9.14f, -4.17f, 9f, -9.26f)
    curveToRelative(-0.13f, -4.69f, -4.05f, -8.61f, -8.74f, -8.74f)
    close()
    moveTo(12.75f, 8f)
    curveToRelative(-0.41f, 0f, -0.75f, 0.34f, -0.75f, 0.75f)
    verticalLineToRelative(3.68f)
    curveToRelative(0f, 0.35f, 0.19f, 0.68f, 0.49f, 0.86f)
    lineToRelative(3.12f, 1.85f)
    curveToRelative(0.36f, 0.21f, 0.82f, 0.09f, 1.03f, -0.26f)
    curveToRelative(0.21f, -0.36f, 0.09f, -0.82f, -0.26f, -1.03f)
    lineToRelative(-2.88f, -1.71f)
    verticalLineToRelative(-3.4f)
    curveToRelative(0f, -0.4f, -0.34f, -0.74f, -0.75f, -0.74f)
    close()
}

internal fun buildHub(): ImageVector =
    appIcon(name = "Rounded.Hub") {
        appIconPath() {
            appendHubPart1()
            appendHubPart2()
            appendHubPart3()
        }
    }

private fun PathBuilder.appendHubPart1() {
    moveTo(8.4f, 18.2f)
    curveTo(8.78f, 18.7f, 9f, 19.32f, 9f, 20f)
    curveToRelative(0f, 1.66f, -1.34f, 3f, -3f, 3f)
    reflectiveCurveToRelative(-3f, -1.34f, -3f, -3f)
    reflectiveCurveToRelative(1.34f, -3f, 3f, -3f)
    curveToRelative(0.44f, 0f, 0.85f, 0.09f, 1.23f, 0.26f)
    lineToRelative(1.41f, -1.77f)
    curveToRelative(-0.92f, -1.03f, -1.29f, -2.39f, -1.09f, -3.69f)
    lineToRelative(-2.03f, -0.68f)
    curveTo(4.98f, 11.95f, 4.06f, 12.5f, 3f, 12.5f)
    curveToRelative(-1.66f, 0f, -3f, -1.34f, -3f, -3f)
    reflectiveCurveToRelative(1.34f, -3f, 3f, -3f)
    reflectiveCurveToRelative(3f, 1.34f, 3f, 3f)
    curveToRelative(0f, 0.07f, 0f, 0.14f, -0.01f, 0.21f)
    lineToRelative(2.03f, 0.68f)
}

private fun PathBuilder.appendHubPart2() {
    curveToRelative(0.64f, -1.21f, 1.82f, -2.09f, 3.22f, -2.32f)
    lineToRelative(0f, -2.16f)
    curveTo(9.96f, 5.57f, 9f, 4.4f, 9f, 3f)
    curveToRelative(0f, -1.66f, 1.34f, -3f, 3f, -3f)
    reflectiveCurveToRelative(3f, 1.34f, 3f, 3f)
    curveToRelative(0f, 1.4f, -0.96f, 2.57f, -2.25f, 2.91f)
    verticalLineToRelative(2.16f)
    curveToRelative(1.4f, 0.23f, 2.58f, 1.11f, 3.22f, 2.32f)
    lineToRelative(2.03f, -0.68f)
    curveTo(18f, 9.64f, 18f, 9.57f, 18f, 9.5f)
    curveToRelative(0f, -1.66f, 1.34f, -3f, 3f, -3f)
    reflectiveCurveToRelative(3f, 1.34f, 3f, 3f)
    reflectiveCurveToRelative(-1.34f, 3f, -3f, 3f)
    curveToRelative(-1.06f, 0f, -1.98f, -0.55f, -2.52f, -1.37f)
    lineToRelative(-2.03f, 0.68f)
}

private fun PathBuilder.appendHubPart3() {
    curveToRelative(0.2f, 1.29f, -0.16f, 2.65f, -1.09f, 3.69f)
    lineToRelative(1.41f, 1.77f)
    curveTo(17.15f, 17.09f, 17.56f, 17f, 18f, 17f)
    curveToRelative(1.66f, 0f, 3f, 1.34f, 3f, 3f)
    reflectiveCurveToRelative(-1.34f, 3f, -3f, 3f)
    reflectiveCurveToRelative(-3f, -1.34f, -3f, -3f)
    curveToRelative(0f, -0.68f, 0.22f, -1.3f, 0.6f, -1.8f)
    lineToRelative(-1.41f, -1.77f)
    curveToRelative(-1.35f, 0.75f, -3.01f, 0.76f, -4.37f, 0f)
    lineTo(8.4f, 18.2f)
    close()
}

internal fun buildImage(): ImageVector =
    appIcon(name = "Rounded.Image") {
        appIconPath() {
            moveTo(21f, 19f)
            verticalLineTo(5f)
            curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
            horizontalLineTo(5f)
            curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
            verticalLineToRelative(14f)
            curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
            horizontalLineToRelative(14f)
            curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
            close()
            moveTo(8.9f, 13.98f)
            lineToRelative(2.1f, 2.53f)
            lineToRelative(3.1f, -3.99f)
            curveToRelative(0.2f, -0.26f, 0.6f, -0.26f, 0.8f, 0.01f)
            lineToRelative(3.51f, 4.68f)
            curveToRelative(0.25f, 0.33f, 0.01f, 0.8f, -0.4f, 0.8f)
            horizontalLineTo(6.02f)
            curveToRelative(-0.42f, 0f, -0.65f, -0.48f, -0.39f, -0.81f)
            lineTo(8.12f, 14f)
            curveToRelative(0.19f, -0.26f, 0.57f, -0.27f, 0.78f, -0.02f)
            close()
        }
    }

internal fun buildKey(): ImageVector =
    appIcon(name = "Rounded.Key") {
        appIconPath() {
            appendKeyPart1()
            appendKeyPart2()
        }
    }

private fun PathBuilder.appendKeyPart1() {
    moveTo(20.59f, 10f)
    horizontalLineToRelative(-7.94f)
    curveTo(11.7f, 7.31f, 8.89f, 5.5f, 5.77f, 6.12f)
    curveToRelative(-2.29f, 0.46f, -4.15f, 2.3f, -4.63f, 4.58f)
    curveTo(0.32f, 14.58f, 3.26f, 18f, 7f, 18f)
    curveToRelative(2.61f, 0f, 4.83f, -1.67f, 5.65f, -4f)
    horizontalLineTo(13f)
    lineToRelative(1.29f, 1.29f)
    curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
    lineTo(17f, 14f)
    lineToRelative(1.29f, 1.29f)
    curveToRelative(0.39f, 0.39f, 1.03f, 0.39f, 1.42f, 0f)
    lineToRelative(2.59f, -2.61f)
    curveToRelative(0.39f, -0.39f, 0.39f, -1.03f, -0.01f, -1.42f)
    lineToRelative(-0.99f, -0.97f)
    curveTo(21.1f, 10.1f, 20.85f, 10f, 20.59f, 10f)
    close()
    moveTo(7f, 15f)
    curveToRelative(-1.65f, 0f, -3f, -1.35f, -3f, -3f)
}

private fun PathBuilder.appendKeyPart2() {
    curveToRelative(0f, -1.65f, 1.35f, -3f, 3f, -3f)
    reflectiveCurveToRelative(3f, 1.35f, 3f, 3f)
    curveTo(10f, 13.65f, 8.65f, 15f, 7f, 15f)
    close()
}

internal fun buildKeyboard(): ImageVector =
    appIcon(name = "Rounded.Keyboard") {
        appIconPath() {
            appendKeyboardPart1()
            appendKeyboardPart2()
            appendKeyboardPart3()
        }
    }

private fun PathBuilder.appendKeyboardPart1() {
    moveTo(20f, 5f)
    lineTo(4f, 5f)
    curveToRelative(-1.1f, 0f, -1.99f, 0.9f, -1.99f, 2f)
    lineTo(2f, 17f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(16f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    lineTo(22f, 7f)
    curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
    close()
    moveTo(11f, 8f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(2f)
    horizontalLineToRelative(-2f)
    lineTo(11f, 8f)
    close()
    moveTo(11f, 11f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(2f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(-2f)
    close()
    moveTo(8f, 8f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(2f)
    lineTo(8f, 10f)
    lineTo(8f, 8f)
    close()
    moveTo(8f, 11f)
    horizontalLineToRelative(2f)
}

private fun PathBuilder.appendKeyboardPart2() {
    verticalLineToRelative(2f)
    lineTo(8f, 13f)
    verticalLineToRelative(-2f)
    close()
    moveTo(7f, 13f)
    lineTo(5f, 13f)
    verticalLineToRelative(-2f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(2f)
    close()
    moveTo(7f, 10f)
    lineTo(5f, 10f)
    lineTo(5f, 8f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(2f)
    close()
    moveTo(15f, 17f)
    lineTo(9f, 17f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    reflectiveCurveToRelative(0.45f, -1f, 1f, -1f)
    horizontalLineToRelative(6f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    reflectiveCurveToRelative(-0.45f, 1f, -1f, 1f)
    close()
    moveTo(16f, 13f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(-2f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(2f)
    close()
}

private fun PathBuilder.appendKeyboardPart3() {
    moveTo(16f, 10f)
    horizontalLineToRelative(-2f)
    lineTo(14f, 8f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(2f)
    close()
    moveTo(19f, 13f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(-2f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(2f)
    close()
    moveTo(19f, 10f)
    horizontalLineToRelative(-2f)
    lineTo(17f, 8f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(2f)
    close()
}

internal fun buildLink(): ImageVector =
    appIcon(name = "Rounded.Link") {
        appIconPath() {
            appendLinkPart1()
            appendLinkPart2()
        }
    }

private fun PathBuilder.appendLinkPart1() {
    moveTo(17f, 7f)
    horizontalLineToRelative(-3f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    reflectiveCurveToRelative(0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(3f)
    curveToRelative(1.65f, 0f, 3f, 1.35f, 3f, 3f)
    reflectiveCurveToRelative(-1.35f, 3f, -3f, 3f)
    horizontalLineToRelative(-3f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(3f)
    curveToRelative(2.76f, 0f, 5f, -2.24f, 5f, -5f)
    reflectiveCurveTo(19.76f, 7f, 17f, 7f)
    close()
    moveTo(8f, 12f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(6f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
}

private fun PathBuilder.appendLinkPart2() {
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    horizontalLineTo(9f)
    curveTo(8.45f, 11f, 8f, 11.45f, 8f, 12f)
    close()
    moveTo(10f, 15f)
    horizontalLineTo(7f)
    curveToRelative(-1.65f, 0f, -3f, -1.35f, -3f, -3f)
    reflectiveCurveToRelative(1.35f, -3f, 3f, -3f)
    horizontalLineToRelative(3f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    horizontalLineTo(7f)
    curveToRelative(-2.76f, 0f, -5f, 2.24f, -5f, 5f)
    reflectiveCurveToRelative(2.24f, 5f, 5f, 5f)
    horizontalLineToRelative(3f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    curveTo(11f, 15.45f, 10.55f, 15f, 10f, 15f)
    close()
}

internal fun buildMicNone(): ImageVector =
    appIcon(name = "Rounded.MicNone") {
        appIconPath() {
            appendMicNonePart1()
            appendMicNonePart2()
        }
    }

private fun PathBuilder.appendMicNonePart1() {
    moveTo(12f, 14f)
    curveToRelative(1.66f, 0f, 3f, -1.34f, 3f, -3f)
    lineTo(15f, 5f)
    curveToRelative(0f, -1.66f, -1.34f, -3f, -3f, -3f)
    reflectiveCurveTo(9f, 3.34f, 9f, 5f)
    verticalLineToRelative(6f)
    curveToRelative(0f, 1.66f, 1.34f, 3f, 3f, 3f)
    close()
    moveTo(11f, 5f)
    curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f)
    reflectiveCurveToRelative(1f, 0.45f, 1f, 1f)
    verticalLineToRelative(6f)
    curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f)
    reflectiveCurveToRelative(-1f, -0.45f, -1f, -1f)
    lineTo(11f, 5f)
    close()
    moveTo(17.91f, 11f)
    curveToRelative(-0.49f, 0f, -0.9f, 0.36f, -0.98f, 0.85f)
}

private fun PathBuilder.appendMicNonePart2() {
    curveTo(16.52f, 14.2f, 14.47f, 16f, 12f, 16f)
    reflectiveCurveToRelative(-4.52f, -1.8f, -4.93f, -4.15f)
    curveToRelative(-0.08f, -0.49f, -0.49f, -0.85f, -0.98f, -0.85f)
    curveToRelative(-0.61f, 0f, -1.09f, 0.54f, -1f, 1.14f)
    curveToRelative(0.49f, 3f, 2.89f, 5.35f, 5.91f, 5.78f)
    lineTo(11f, 20f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    reflectiveCurveToRelative(1f, -0.45f, 1f, -1f)
    verticalLineToRelative(-2.08f)
    curveToRelative(3.02f, -0.43f, 5.42f, -2.78f, 5.91f, -5.78f)
    curveToRelative(0.1f, -0.6f, -0.39f, -1.14f, -1f, -1.14f)
    close()
}

internal fun buildOpenInBrowser(): ImageVector =
    appIcon(name = "Rounded.OpenInBrowser") {
        appIconPath() {
            appendOpenInBrowserPart1()
            appendOpenInBrowserPart2()
        }
    }

private fun PathBuilder.appendOpenInBrowserPart1() {
    moveTo(19f, 4f)
    lineTo(5f, 4f)
    curveToRelative(-1.11f, 0f, -2f, 0.9f, -2f, 2f)
    verticalLineToRelative(12f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(3f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    lineTo(5f, 18f)
    lineTo(5f, 8f)
    horizontalLineToRelative(14f)
    verticalLineToRelative(10f)
    horizontalLineToRelative(-3f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    reflectiveCurveToRelative(0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(3f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    lineTo(21f, 6f)
    curveToRelative(0f, -1.1f, -0.89f, -2f, -2f, -2f)
    close()
    moveTo(11.65f, 10.35f)
    lineToRelative(-2.79f, 2.79f)
}

private fun PathBuilder.appendOpenInBrowserPart2() {
    curveToRelative(-0.32f, 0.32f, -0.1f, 0.86f, 0.35f, 0.86f)
    lineTo(11f, 14f)
    verticalLineToRelative(5f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    reflectiveCurveToRelative(1f, -0.45f, 1f, -1f)
    verticalLineToRelative(-5f)
    horizontalLineToRelative(1.79f)
    curveToRelative(0.45f, 0f, 0.67f, -0.54f, 0.35f, -0.85f)
    lineToRelative(-2.79f, -2.79f)
    curveToRelative(-0.19f, -0.2f, -0.51f, -0.2f, -0.7f, -0.01f)
    close()
}

internal fun buildOpenInFull(): ImageVector =
    appIcon(name = "Rounded.OpenInFull") {
        appIconPath() {
            moveTo(21f, 8.59f)
            verticalLineTo(4f)
            curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
            horizontalLineToRelative(-4.59f)
            curveToRelative(-0.89f, 0f, -1.34f, 1.08f, -0.71f, 1.71f)
            lineToRelative(1.59f, 1.59f)
            lineToRelative(-10f, 10f)
            lineToRelative(-1.59f, -1.59f)
            curveTo(4.08f, 14.08f, 3f, 14.52f, 3f, 15.41f)
            verticalLineTo(20f)
            curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
            horizontalLineToRelative(4.59f)
            curveToRelative(0.89f, 0f, 1.34f, -1.08f, 0.71f, -1.71f)
            lineToRelative(-1.59f, -1.59f)
            lineToRelative(10f, -10f)
            lineToRelative(1.59f, 1.59f)
            curveTo(19.92f, 9.92f, 21f, 9.48f, 21f, 8.59f)
            close()
        }
    }

internal fun buildOpenInNew(): ImageVector =
    appIcon(name = "AutoMirrored.Rounded.OpenInNew", autoMirror = true) {
        appIconPath() {
            appendOpenInNewPart1()
            appendOpenInNewPart2()
        }
    }

private fun PathBuilder.appendOpenInNewPart1() {
    moveTo(18f, 19f)
    horizontalLineTo(6f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    verticalLineTo(6f)
    curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f)
    horizontalLineToRelative(5f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    horizontalLineTo(5f)
    curveToRelative(-1.11f, 0f, -2f, 0.9f, -2f, 2f)
    verticalLineToRelative(14f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(14f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    verticalLineToRelative(-6f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    reflectiveCurveToRelative(-1f, 0.45f, -1f, 1f)
    verticalLineToRelative(5f)
}

private fun PathBuilder.appendOpenInNewPart2() {
    curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f)
    close()
    moveTo(14f, 4f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(2.59f)
    lineToRelative(-9.13f, 9.13f)
    curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
    curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
    lineTo(19f, 6.41f)
    verticalLineTo(9f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    reflectiveCurveToRelative(1f, -0.45f, 1f, -1f)
    verticalLineTo(4f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    horizontalLineToRelative(-5f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    close()
}

internal fun buildForward(): ImageVector =
    appIcon(name = "Rounded.Forward", autoMirror = true) {
        appIconPath {
            moveTo(14f, 9f)
            verticalLineTo(7.41f)
            curveToRelative(0f, -0.89f, 1.08f, -1.34f, 1.71f, -0.71f)
            lineToRelative(4.59f, 4.59f)
            curveToRelative(0.39f, 0.39f, 0.39f, 1.02f, 0f, 1.41f)
            lineToRelative(-4.59f, 4.59f)
            curveToRelative(-0.63f, 0.63f, -1.71f, 0.19f, -1.71f, -0.7f)
            verticalLineTo(14.9f)
            curveToRelative(-5f, 0f, -8.5f, 1.6f, -11f, 5.1f)
            curveToRelative(1f, -5f, 4f, -10f, 11f, -11f)
            close()
        }
    }

internal fun buildInfoOutline(): ImageVector =
    appIcon(name = "Rounded.InfoOutline") {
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
            moveTo(12f, 17f)
            curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
            verticalLineToRelative(-4f)
            curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
            reflectiveCurveToRelative(-1f, 0.45f, -1f, 1f)
            verticalLineToRelative(4f)
            curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
            close()
            moveTo(12f, 7f)
            curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
            reflectiveCurveToRelative(0.45f, 1f, 1f, 1f)
            reflectiveCurveToRelative(1f, -0.45f, 1f, -1f)
            reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
            close()
        }
    }
