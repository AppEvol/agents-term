package com.appevol.agentsterm.ui.icons

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder

internal fun buildTerminal(): ImageVector =
    appIcon(name = "Rounded.Terminal") {
        appIconPath() {
            appendTerminalPart1()
            appendTerminalPart2()
        }
    }

private fun PathBuilder.appendTerminalPart1() {
    moveTo(20f, 4f)
    horizontalLineTo(4f)
    curveTo(2.89f, 4f, 2f, 4.9f, 2f, 6f)
    verticalLineToRelative(12f)
    curveToRelative(0f, 1.1f, 0.89f, 2f, 2f, 2f)
    horizontalLineToRelative(16f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    verticalLineTo(6f)
    curveTo(22f, 4.9f, 21.11f, 4f, 20f, 4f)
    close()
    moveTo(20f, 18f)
    horizontalLineTo(4f)
    verticalLineTo(8f)
    horizontalLineToRelative(16f)
    verticalLineTo(18f)
    close()
    moveTo(12f, 16f)
    curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f)
    horizontalLineToRelative(4f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f)
    horizontalLineToRelative(-4f)
}

private fun PathBuilder.appendTerminalPart2() {
    curveTo(12.45f, 17f, 12f, 16.55f, 12f, 16f)
    close()
    moveTo(6.79f, 9.71f)
    curveToRelative(0.39f, -0.39f, 1.02f, -0.39f, 1.41f, 0f)
    lineToRelative(2.59f, 2.59f)
    curveToRelative(0.39f, 0.39f, 0.39f, 1.02f, 0f, 1.41f)
    lineToRelative(-2.59f, 2.59f)
    curveToRelative(-0.39f, 0.39f, -1.02f, 0.39f, -1.41f, 0f)
    curveToRelative(-0.39f, -0.39f, -0.39f, -1.02f, 0f, -1.41f)
    lineTo(8.67f, 13f)
    lineToRelative(-1.88f, -1.88f)
    curveTo(6.4f, 10.73f, 6.4f, 10.1f, 6.79f, 9.71f)
    close()
}

internal fun buildTune(): ImageVector =
    appIcon(name = "Rounded.Tune") {
        appIconPath() {
            appendTunePart1()
            appendTunePart2()
            appendTunePart3()
        }
    }

private fun PathBuilder.appendTunePart1() {
    moveTo(3f, 18f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(5f)
    verticalLineToRelative(-2f)
    lineTo(4f, 17f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    close()
    moveTo(3f, 6f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(9f)
    lineTo(13f, 5f)
    lineTo(4f, 5f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    close()
    moveTo(13f, 20f)
    verticalLineToRelative(-1f)
    horizontalLineToRelative(7f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    horizontalLineToRelative(-7f)
    verticalLineToRelative(-1f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
}

private fun PathBuilder.appendTunePart2() {
    reflectiveCurveToRelative(-1f, 0.45f, -1f, 1f)
    verticalLineToRelative(4f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    reflectiveCurveToRelative(1f, -0.45f, 1f, -1f)
    close()
    moveTo(7f, 10f)
    verticalLineToRelative(1f)
    lineTo(4f, 11f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    reflectiveCurveToRelative(0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(3f)
    verticalLineToRelative(1f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    reflectiveCurveToRelative(1f, -0.45f, 1f, -1f)
    verticalLineToRelative(-4f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    reflectiveCurveToRelative(-1f, 0.45f, -1f, 1f)
    close()
    moveTo(21f, 12f)
}

private fun PathBuilder.appendTunePart3() {
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    horizontalLineToRelative(-9f)
    verticalLineToRelative(2f)
    horizontalLineToRelative(9f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    close()
    moveTo(16f, 9f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    lineTo(17f, 7f)
    horizontalLineToRelative(3f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    horizontalLineToRelative(-3f)
    lineTo(17f, 4f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    reflectiveCurveToRelative(-1f, 0.45f, -1f, 1f)
    verticalLineToRelative(4f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    close()
}

internal fun buildVisibility(): ImageVector =
    appIcon(name = "Rounded.Visibility") {
        appIconPath() {
            moveTo(12f, 4f)
            curveTo(7f, 4f, 2.73f, 7.11f, 1f, 11.5f)
            curveTo(2.73f, 15.89f, 7f, 19f, 12f, 19f)
            reflectiveCurveToRelative(9.27f, -3.11f, 11f, -7.5f)
            curveTo(21.27f, 7.11f, 17f, 4f, 12f, 4f)
            close()
            moveTo(12f, 16.5f)
            curveToRelative(-2.76f, 0f, -5f, -2.24f, -5f, -5f)
            reflectiveCurveToRelative(2.24f, -5f, 5f, -5f)
            reflectiveCurveToRelative(5f, 2.24f, 5f, 5f)
            reflectiveCurveToRelative(-2.24f, 5f, -5f, 5f)
            close()
            moveTo(12f, 8.5f)
            curveToRelative(-1.66f, 0f, -3f, 1.34f, -3f, 3f)
            reflectiveCurveToRelative(1.34f, 3f, 3f, 3f)
            reflectiveCurveToRelative(3f, -1.34f, 3f, -3f)
            reflectiveCurveToRelative(-1.34f, -3f, -3f, -3f)
            close()
        }
    }

internal fun buildVisibilityOff(): ImageVector =
    appIcon(name = "Rounded.VisibilityOff") {
        appIconPath() {
            appendVisibilityOffPart1()
            appendVisibilityOffPart2()
            appendVisibilityOffPart3()
        }
    }

private fun PathBuilder.appendVisibilityOffPart1() {
    moveTo(12f, 6.5f)
    curveToRelative(2.76f, 0f, 5f, 2.24f, 5f, 5f)
    curveToRelative(0f, 0.51f, -0.1f, 1f, -0.24f, 1.46f)
    lineToRelative(3.06f, 3.06f)
    curveToRelative(1.39f, -1.23f, 2.49f, -2.77f, 3.18f, -4.53f)
    curveTo(21.27f, 7.11f, 17f, 4f, 12f, 4f)
    curveToRelative(-1.27f, 0f, -2.49f, 0.2f, -3.64f, 0.57f)
    lineToRelative(2.17f, 2.17f)
    curveToRelative(0.47f, -0.14f, 0.96f, -0.24f, 1.47f, -0.24f)
    close()
    moveTo(2.71f, 3.16f)
    curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
    lineToRelative(1.97f, 1.97f)
    curveTo(3.06f, 7.83f, 1.77f, 9.53f, 1f, 11.5f)
    curveTo(2.73f, 15.89f, 7f, 19f, 12f, 19f)
    curveToRelative(1.52f, 0f, 2.97f, -0.3f, 4.31f, -0.82f)
    lineToRelative(2.72f, 2.72f)
}

private fun PathBuilder.appendVisibilityOffPart2() {
    curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
    curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0f, -1.41f)
    lineTo(4.13f, 3.16f)
    curveToRelative(-0.39f, -0.39f, -1.03f, -0.39f, -1.42f, 0f)
    close()
    moveTo(12f, 16.5f)
    curveToRelative(-2.76f, 0f, -5f, -2.24f, -5f, -5f)
    curveToRelative(0f, -0.77f, 0.18f, -1.5f, 0.49f, -2.14f)
    lineToRelative(1.57f, 1.57f)
    curveToRelative(-0.03f, 0.18f, -0.06f, 0.37f, -0.06f, 0.57f)
    curveToRelative(0f, 1.66f, 1.34f, 3f, 3f, 3f)
    curveToRelative(0.2f, 0f, 0.38f, -0.03f, 0.57f, -0.07f)
    lineTo(14.14f, 16f)
    curveToRelative(-0.65f, 0.32f, -1.37f, 0.5f, -2.14f, 0.5f)
    close()
    moveTo(14.97f, 11.17f)
    curveToRelative(-0.15f, -1.4f, -1.25f, -2.49f, -2.64f, -2.64f)
    lineToRelative(2.64f, 2.64f)
}

private fun PathBuilder.appendVisibilityOffPart3() {
    close()
}

internal fun buildWifiOff(): ImageVector =
    appIcon(name = "Rounded.WifiOff") {
        appIconPath() {
            appendWifiOffPart1()
            appendWifiOffPart2()
            appendWifiOffPart3()
        }
    }

private fun PathBuilder.appendWifiOffPart1() {
    moveTo(20.06f, 10.14f)
    curveToRelative(0.56f, 0.46f, 1.38f, 0.42f, 1.89f, -0.09f)
    curveToRelative(0.59f, -0.59f, 0.55f, -1.57f, -0.1f, -2.1f)
    curveToRelative(-3.59f, -2.94f, -8.2f, -4.03f, -12.55f, -3.26f)
    lineToRelative(2.59f, 2.59f)
    curveToRelative(2.89f, -0.03f, 5.8f, 0.92f, 8.17f, 2.86f)
    close()
    moveTo(17.79f, 11.97f)
    curveToRelative(-0.78f, -0.57f, -1.63f, -1f, -2.52f, -1.3f)
    lineToRelative(2.95f, 2.95f)
    curveToRelative(0.24f, -0.58f, 0.1f, -1.27f, -0.43f, -1.65f)
    close()
    moveTo(13.95f, 16.23f)
    curveToRelative(-1.22f, -0.63f, -2.68f, -0.63f, -3.91f, 0f)
    curveToRelative(-0.59f, 0.31f, -0.7f, 1.12f, -0.23f, 1.59f)
    lineToRelative(1.47f, 1.47f)
    curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
    lineToRelative(1.47f, -1.47f)
}

private fun PathBuilder.appendWifiOffPart2() {
    curveToRelative(0.49f, -0.47f, 0.39f, -1.28f, -0.21f, -1.59f)
    close()
    moveTo(19.68f, 17.9f)
    lineTo(4.12f, 2.34f)
    curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
    curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
    lineTo(5.05f, 6.1f)
    curveToRelative(-1.01f, 0.5f, -1.99f, 1.11f, -2.89f, 1.85f)
    curveToRelative(-0.65f, 0.53f, -0.69f, 1.51f, -0.1f, 2.1f)
    curveToRelative(0.51f, 0.51f, 1.32f, 0.56f, 1.87f, 0.1f)
    curveToRelative(1f, -0.82f, 2.1f, -1.46f, 3.25f, -1.93f)
    lineToRelative(2.23f, 2.23f)
    curveToRelative(-1.13f, 0.3f, -2.21f, 0.8f, -3.19f, 1.51f)
    curveToRelative(-0.69f, 0.5f, -0.73f, 1.51f, -0.13f, 2.11f)
    lineToRelative(0.01f, 0.01f)
    curveToRelative(0.49f, 0.49f, 1.26f, 0.54f, 1.83f, 0.13f)
}

private fun PathBuilder.appendWifiOffPart3() {
    curveToRelative(1.19f, -0.84f, 2.58f, -1.26f, 3.97f, -1.29f)
    lineToRelative(6.37f, 6.37f)
    curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
    curveToRelative(0.39f, -0.37f, 0.39f, -1f, 0f, -1.39f)
    close()
}

internal fun buildZoomIn(): ImageVector =
    appIcon(name = "Rounded.ZoomIn") {
        appIconPath() {
            appendZoomInPart1()
            appendZoomInPart2()
            appendZoomInPart3()
        }
    }

private fun PathBuilder.appendZoomInPart1() {
    moveTo(15.5f, 14f)
    horizontalLineToRelative(-0.79f)
    lineToRelative(-0.28f, -0.27f)
    curveToRelative(1.2f, -1.4f, 1.82f, -3.31f, 1.48f, -5.34f)
    curveToRelative(-0.47f, -2.78f, -2.79f, -5f, -5.59f, -5.34f)
    curveToRelative(-4.23f, -0.52f, -7.78f, 3.04f, -7.27f, 7.27f)
    curveToRelative(0.34f, 2.8f, 2.56f, 5.12f, 5.34f, 5.59f)
    curveToRelative(2.03f, 0.34f, 3.94f, -0.28f, 5.34f, -1.48f)
    lineToRelative(0.27f, 0.28f)
    verticalLineToRelative(0.79f)
    lineToRelative(4.26f, 4.25f)
    curveToRelative(0.41f, 0.41f, 1.07f, 0.41f, 1.48f, 0f)
    lineToRelative(0.01f, -0.01f)
    curveToRelative(0.41f, -0.41f, 0.41f, -1.07f, 0f, -1.48f)
    lineTo(15.5f, 14f)
    close()
    moveTo(9.5f, 14f)
    curveTo(7.01f, 14f, 5f, 11.99f, 5f, 9.5f)
    reflectiveCurveTo(7.01f, 5f, 9.5f, 5f)
}

private fun PathBuilder.appendZoomInPart2() {
    reflectiveCurveTo(14f, 7.01f, 14f, 9.5f)
    reflectiveCurveTo(11.99f, 14f, 9.5f, 14f)
    close()
    moveTo(9.5f, 7f)
    curveToRelative(-0.28f, 0f, -0.5f, 0.22f, -0.5f, 0.5f)
    lineTo(9f, 9f)
    lineTo(7.5f, 9f)
    curveToRelative(-0.28f, 0f, -0.5f, 0.22f, -0.5f, 0.5f)
    reflectiveCurveToRelative(0.22f, 0.5f, 0.5f, 0.5f)
    lineTo(9f, 10f)
    verticalLineToRelative(1.5f)
    curveToRelative(0f, 0.28f, 0.22f, 0.5f, 0.5f, 0.5f)
    reflectiveCurveToRelative(0.5f, -0.22f, 0.5f, -0.5f)
    lineTo(10f, 10f)
    horizontalLineToRelative(1.5f)
    curveToRelative(0.28f, 0f, 0.5f, -0.22f, 0.5f, -0.5f)
    reflectiveCurveToRelative(-0.22f, -0.5f, -0.5f, -0.5f)
    lineTo(10f, 9f)
    lineTo(10f, 7.5f)
}

private fun PathBuilder.appendZoomInPart3() {
    curveToRelative(0f, -0.28f, -0.22f, -0.5f, -0.5f, -0.5f)
    close()
}

internal fun buildZoomOut(): ImageVector =
    appIcon(name = "Rounded.ZoomOut") {
        appIconPath() {
            appendZoomOutPart1()
            appendZoomOutPart2()
        }
    }

private fun PathBuilder.appendZoomOutPart1() {
    moveTo(15.5f, 14f)
    horizontalLineToRelative(-0.79f)
    lineToRelative(-0.28f, -0.27f)
    curveToRelative(1.2f, -1.4f, 1.82f, -3.31f, 1.48f, -5.34f)
    curveToRelative(-0.47f, -2.78f, -2.79f, -5f, -5.59f, -5.34f)
    curveToRelative(-4.23f, -0.52f, -7.79f, 3.04f, -7.27f, 7.27f)
    curveToRelative(0.34f, 2.8f, 2.56f, 5.12f, 5.34f, 5.59f)
    curveToRelative(2.03f, 0.34f, 3.94f, -0.28f, 5.34f, -1.48f)
    lineToRelative(0.27f, 0.28f)
    verticalLineToRelative(0.79f)
    lineToRelative(4.26f, 4.25f)
    curveToRelative(0.41f, 0.41f, 1.07f, 0.41f, 1.48f, 0f)
    lineToRelative(0.01f, -0.01f)
    curveToRelative(0.41f, -0.41f, 0.41f, -1.07f, 0f, -1.48f)
    lineTo(15.5f, 14f)
    close()
    moveTo(9.5f, 14f)
    curveTo(7.01f, 14f, 5f, 11.99f, 5f, 9.5f)
    reflectiveCurveTo(7.01f, 5f, 9.5f, 5f)
}

private fun PathBuilder.appendZoomOutPart2() {
    reflectiveCurveTo(14f, 7.01f, 14f, 9.5f)
    reflectiveCurveTo(11.99f, 14f, 9.5f, 14f)
    close()
    moveTo(7.5f, 9f)
    horizontalLineToRelative(4f)
    curveToRelative(0.28f, 0f, 0.5f, 0.22f, 0.5f, 0.5f)
    reflectiveCurveToRelative(-0.22f, 0.5f, -0.5f, 0.5f)
    horizontalLineToRelative(-4f)
    curveToRelative(-0.28f, 0f, -0.5f, -0.22f, -0.5f, -0.5f)
    reflectiveCurveToRelative(0.22f, -0.5f, 0.5f, -0.5f)
    close()
}
