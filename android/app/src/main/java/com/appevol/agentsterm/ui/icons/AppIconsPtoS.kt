package com.appevol.agentsterm.ui.icons

import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder

internal fun buildPalette(): ImageVector =
    appIcon(name = "Rounded.Palette") {
        appIconPath() {
            appendPalettePart1()
            appendPalettePart2()
            appendPalettePart3()
        }
    }

private fun PathBuilder.appendPalettePart1() {
    moveTo(12f, 2f)
    curveTo(6.49f, 2f, 2f, 6.49f, 2f, 12f)
    reflectiveCurveToRelative(4.49f, 10f, 10f, 10f)
    curveToRelative(1.38f, 0f, 2.5f, -1.12f, 2.5f, -2.5f)
    curveToRelative(0f, -0.61f, -0.23f, -1.2f, -0.64f, -1.67f)
    curveToRelative(-0.08f, -0.1f, -0.13f, -0.21f, -0.13f, -0.33f)
    curveToRelative(0f, -0.28f, 0.22f, -0.5f, 0.5f, -0.5f)
    horizontalLineTo(16f)
    curveToRelative(3.31f, 0f, 6f, -2.69f, 6f, -6f)
    curveTo(22f, 6.04f, 17.51f, 2f, 12f, 2f)
    close()
    moveTo(17.5f, 13f)
    curveToRelative(-0.83f, 0f, -1.5f, -0.67f, -1.5f, -1.5f)
    curveToRelative(0f, -0.83f, 0.67f, -1.5f, 1.5f, -1.5f)
    reflectiveCurveToRelative(1.5f, 0.67f, 1.5f, 1.5f)
}

private fun PathBuilder.appendPalettePart2() {
    curveTo(19f, 12.33f, 18.33f, 13f, 17.5f, 13f)
    close()
    moveTo(14.5f, 9f)
    curveTo(13.67f, 9f, 13f, 8.33f, 13f, 7.5f)
    curveTo(13f, 6.67f, 13.67f, 6f, 14.5f, 6f)
    reflectiveCurveTo(16f, 6.67f, 16f, 7.5f)
    curveTo(16f, 8.33f, 15.33f, 9f, 14.5f, 9f)
    close()
    moveTo(5f, 11.5f)
    curveTo(5f, 10.67f, 5.67f, 10f, 6.5f, 10f)
    reflectiveCurveTo(8f, 10.67f, 8f, 11.5f)
    curveTo(8f, 12.33f, 7.33f, 13f, 6.5f, 13f)
    reflectiveCurveTo(5f, 12.33f, 5f, 11.5f)
    close()
    moveTo(11f, 7.5f)
    curveTo(11f, 8.33f, 10.33f, 9f, 9.5f, 9f)
}

private fun PathBuilder.appendPalettePart3() {
    reflectiveCurveTo(8f, 8.33f, 8f, 7.5f)
    curveTo(8f, 6.67f, 8.67f, 6f, 9.5f, 6f)
    reflectiveCurveTo(11f, 6.67f, 11f, 7.5f)
    close()
}

internal fun buildPhotoCamera(): ImageVector =
    appIcon(name = "Rounded.PhotoCamera") {
        appIconPath() {
            appendPhotoCameraPart1()
        }
        appIconPath() {
            appendPhotoCameraPart2()
            appendPhotoCameraPart3()
        }
    }

private fun PathBuilder.appendPhotoCameraPart1() {
    moveTo(12f, 12f)
    moveToRelative(-3f, 0f)
    arcToRelative(3f, 3f, 0f, true, true, 6f, 0f)
    arcToRelative(3f, 3f, 0f, true, true, -6f, 0f)
}

private fun PathBuilder.appendPhotoCameraPart2() {
    moveTo(20f, 4f)
    horizontalLineToRelative(-3.17f)
    lineToRelative(-1.24f, -1.35f)
    curveToRelative(-0.37f, -0.41f, -0.91f, -0.65f, -1.47f, -0.65f)
    lineTo(9.88f, 2f)
    curveToRelative(-0.56f, 0f, -1.1f, 0.24f, -1.48f, 0.65f)
    lineTo(7.17f, 4f)
    lineTo(4f, 4f)
    curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
    verticalLineToRelative(12f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(16f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    lineTo(22f, 6f)
    curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
    close()
    moveTo(12f, 17f)
    curveToRelative(-2.76f, 0f, -5f, -2.24f, -5f, -5f)
    reflectiveCurveToRelative(2.24f, -5f, 5f, -5f)
    reflectiveCurveToRelative(5f, 2.24f, 5f, 5f)
}

private fun PathBuilder.appendPhotoCameraPart3() {
    reflectiveCurveToRelative(-2.24f, 5f, -5f, 5f)
    close()
}

internal fun buildPhotoLibrary(): ImageVector =
    appIcon(name = "Rounded.PhotoLibrary") {
        appIconPath() {
            appendPhotoLibraryPart1()
            appendPhotoLibraryPart2()
        }
    }

private fun PathBuilder.appendPhotoLibraryPart1() {
    moveTo(22f, 16f)
    lineTo(22f, 4f)
    curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
    lineTo(8f, 2f)
    curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
    verticalLineToRelative(12f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(12f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    close()
    moveTo(11.4f, 12.53f)
    lineToRelative(1.63f, 2.18f)
    lineToRelative(2.58f, -3.22f)
    curveToRelative(0.2f, -0.25f, 0.58f, -0.25f, 0.78f, 0f)
    lineToRelative(2.96f, 3.7f)
    curveToRelative(0.26f, 0.33f, 0.03f, 0.81f, -0.39f, 0.81f)
    lineTo(9f, 16f)
    curveToRelative(-0.41f, 0f, -0.65f, -0.47f, -0.4f, -0.8f)
    lineToRelative(2f, -2.67f)
    curveToRelative(0.2f, -0.26f, 0.6f, -0.26f, 0.8f, 0f)
    close()
    moveTo(2f, 7f)
}

private fun PathBuilder.appendPhotoLibraryPart2() {
    verticalLineToRelative(13f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(13f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
    lineTo(5f, 20f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    lineTo(4f, 7f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    reflectiveCurveToRelative(-1f, 0.45f, -1f, 1f)
    close()
}

internal fun buildPsychology(): ImageVector =
    appIcon(name = "Rounded.Psychology") {
        appIconPath() {
            appendPsychologyPart1()
        }
        appIconPath() {
            appendPsychologyPart2()
            appendPsychologyPart3()
            appendPsychologyPart4()
        }
    }

private fun PathBuilder.appendPsychologyPart1() {
    moveTo(13f, 8.57f)
    curveToRelative(-0.79f, 0f, -1.43f, 0.64f, -1.43f, 1.43f)
    reflectiveCurveToRelative(0.64f, 1.43f, 1.43f, 1.43f)
    reflectiveCurveToRelative(1.43f, -0.64f, 1.43f, -1.43f)
    reflectiveCurveTo(13.79f, 8.57f, 13f, 8.57f)
    close()
}

private fun PathBuilder.appendPsychologyPart2() {
    moveTo(13.21f, 3f)
    curveToRelative(-3.84f, -0.11f, -7f, 2.87f, -7.19f, 6.64f)
    lineTo(4.1f, 12.2f)
    curveTo(3.85f, 12.53f, 4.09f, 13f, 4.5f, 13f)
    horizontalLineTo(6f)
    verticalLineToRelative(3f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(1f)
    verticalLineToRelative(2f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(5f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    verticalLineToRelative(-3.68f)
    curveToRelative(2.44f, -1.16f, 4.1f, -3.68f, 4f, -6.58f)
    curveTo(19.86f, 6.12f, 16.82f, 3.11f, 13.21f, 3f)
    close()
    moveTo(16f, 10f)
    curveToRelative(0f, 0.13f, -0.01f, 0.26f, -0.02f, 0.39f)
    lineToRelative(0.83f, 0.66f)
    curveToRelative(0.08f, 0.06f, 0.1f, 0.16f, 0.05f, 0.25f)
}

private fun PathBuilder.appendPsychologyPart3() {
    lineToRelative(-0.8f, 1.39f)
    curveToRelative(-0.05f, 0.09f, -0.16f, 0.12f, -0.24f, 0.09f)
    lineToRelative(-0.99f, -0.4f)
    curveToRelative(-0.21f, 0.16f, -0.43f, 0.29f, -0.67f, 0.39f)
    lineTo(14f, 13.83f)
    curveToRelative(-0.01f, 0.1f, -0.1f, 0.17f, -0.2f, 0.17f)
    horizontalLineToRelative(-1.6f)
    curveToRelative(-0.1f, 0f, -0.18f, -0.07f, -0.2f, -0.17f)
    lineToRelative(-0.15f, -1.06f)
    curveToRelative(-0.25f, -0.1f, -0.47f, -0.23f, -0.68f, -0.39f)
    lineToRelative(-0.99f, 0.4f)
    curveToRelative(-0.09f, 0.03f, -0.2f, 0f, -0.25f, -0.09f)
    lineToRelative(-0.8f, -1.39f)
    curveToRelative(-0.05f, -0.08f, -0.03f, -0.19f, 0.05f, -0.25f)
    lineToRelative(0.84f, -0.66f)
    curveTo(10.01f, 10.26f, 10f, 10.13f, 10f, 10f)
    curveToRelative(0f, -0.13f, 0.02f, -0.27f, 0.04f, -0.39f)
    lineTo(9.19f, 8.95f)
}

private fun PathBuilder.appendPsychologyPart4() {
    curveToRelative(-0.08f, -0.06f, -0.1f, -0.16f, -0.05f, -0.26f)
    lineToRelative(0.8f, -1.38f)
    curveToRelative(0.05f, -0.09f, 0.15f, -0.12f, 0.24f, -0.09f)
    lineToRelative(1f, 0.4f)
    curveToRelative(0.2f, -0.15f, 0.43f, -0.29f, 0.67f, -0.39f)
    lineToRelative(0.15f, -1.06f)
    curveTo(12.02f, 6.07f, 12.1f, 6f, 12.2f, 6f)
    horizontalLineToRelative(1.6f)
    curveToRelative(0.1f, 0f, 0.18f, 0.07f, 0.2f, 0.17f)
    lineToRelative(0.15f, 1.06f)
    curveToRelative(0.24f, 0.1f, 0.46f, 0.23f, 0.67f, 0.39f)
    lineToRelative(1f, -0.4f)
    curveToRelative(0.09f, -0.03f, 0.2f, 0f, 0.24f, 0.09f)
    lineToRelative(0.8f, 1.38f)
    curveToRelative(0.05f, 0.09f, 0.03f, 0.2f, -0.05f, 0.26f)
    lineToRelative(-0.85f, 0.66f)
    curveTo(15.99f, 9.73f, 16f, 9.86f, 16f, 10f)
    close()
}

internal fun buildPublic(): ImageVector =
    appIcon(name = "Rounded.Public") {
        appIconPath() {
            appendPublicPart1()
            appendPublicPart2()
        }
    }

private fun PathBuilder.appendPublicPart1() {
    moveTo(12f, 2f)
    curveTo(6.48f, 2f, 2f, 6.48f, 2f, 12f)
    reflectiveCurveToRelative(4.48f, 10f, 10f, 10f)
    reflectiveCurveToRelative(10f, -4.48f, 10f, -10f)
    reflectiveCurveTo(17.52f, 2f, 12f, 2f)
    close()
    moveTo(11f, 19.93f)
    curveToRelative(-3.95f, -0.49f, -7f, -3.85f, -7f, -7.93f)
    curveToRelative(0f, -0.62f, 0.08f, -1.21f, 0.21f, -1.79f)
    lineTo(9f, 15f)
    verticalLineToRelative(1f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    verticalLineToRelative(1.93f)
    close()
    moveTo(17.9f, 17.39f)
    curveToRelative(-0.26f, -0.81f, -1f, -1.39f, -1.9f, -1.39f)
    horizontalLineToRelative(-1f)
    verticalLineToRelative(-3f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    lineTo(8f, 12f)
}

private fun PathBuilder.appendPublicPart2() {
    verticalLineToRelative(-2f)
    horizontalLineToRelative(2f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    lineTo(11f, 7f)
    horizontalLineToRelative(2f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    verticalLineToRelative(-0.41f)
    curveToRelative(2.93f, 1.19f, 5f, 4.06f, 5f, 7.41f)
    curveToRelative(0f, 2.08f, -0.8f, 3.97f, -2.1f, 5.39f)
    close()
}

internal fun buildPushPin(): ImageVector =
    appIcon(name = "Rounded.PushPin") {
        appIconPath(pathFillType = PathFillType.EvenOdd) {
            appendPushPinPart1()
            appendPushPinPart2()
        }
    }

private fun PathBuilder.appendPushPinPart1() {
    moveTo(19f, 12.87f)
    curveToRelative(0f, -0.47f, -0.34f, -0.85f, -0.8f, -0.98f)
    curveTo(16.93f, 11.54f, 16f, 10.38f, 16f, 9f)
    verticalLineTo(4f)
    lineToRelative(1f, 0f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    horizontalLineTo(7f)
    curveTo(6.45f, 2f, 6f, 2.45f, 6f, 3f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    lineToRelative(1f, 0f)
    verticalLineToRelative(5f)
    curveToRelative(0f, 1.38f, -0.93f, 2.54f, -2.2f, 2.89f)
    curveTo(5.34f, 12.02f, 5f, 12.4f, 5f, 12.87f)
    verticalLineTo(13f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    horizontalLineToRelative(4.98f)
    lineTo(11f, 21f)
}

private fun PathBuilder.appendPushPinPart2() {
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    lineToRelative(-0.02f, -7f)
    horizontalLineTo(18f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    verticalLineTo(12.87f)
    close()
}

internal fun buildPushPinOutlined(): ImageVector =
    appIcon(name = "Outlined.PushPin") {
        appIconPath() {
            appendPushPinOutlinedPart1()
            appendPushPinOutlinedPart2()
        }
    }

private fun PathBuilder.appendPushPinOutlinedPart1() {
    moveTo(14f, 4f)
    verticalLineToRelative(5f)
    curveToRelative(0f, 1.12f, 0.37f, 2.16f, 1f, 3f)
    horizontalLineTo(9f)
    curveToRelative(0.65f, -0.86f, 1f, -1.9f, 1f, -3f)
    verticalLineTo(4f)
    horizontalLineTo(14f)
    moveTo(17f, 2f)
    horizontalLineTo(7f)
    curveTo(6.45f, 2f, 6f, 2.45f, 6f, 3f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    curveToRelative(0f, 0f, 0f, 0f, 0f, 0f)
    lineToRelative(1f, 0f)
    verticalLineToRelative(5f)
    curveToRelative(0f, 1.66f, -1.34f, 3f, -3f, 3f)
    verticalLineToRelative(2f)
    horizontalLineToRelative(5.97f)
    verticalLineToRelative(7f)
    lineToRelative(1f, 1f)
    lineToRelative(1f, -1f)
    verticalLineToRelative(-7f)
    horizontalLineTo(19f)
    verticalLineToRelative(-2f)
    curveToRelative(0f, 0f, 0f, 0f, 0f, 0f)
}

private fun PathBuilder.appendPushPinOutlinedPart2() {
    curveToRelative(-1.66f, 0f, -3f, -1.34f, -3f, -3f)
    verticalLineTo(4f)
    lineToRelative(1f, 0f)
    curveToRelative(0f, 0f, 0f, 0f, 0f, 0f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    curveTo(18f, 2.45f, 17.55f, 2f, 17f, 2f)
    lineTo(17f, 2f)
    close()
}

internal fun buildRestartAlt(): ImageVector =
    appIcon(name = "Rounded.RestartAlt") {
        appIconPath() {
            appendRestartAltPart1()
        }
        appIconPath() {
            appendRestartAltPart2()
        }
    }

private fun PathBuilder.appendRestartAltPart1() {
    moveTo(12f, 5f)
    verticalLineTo(3.21f)
    curveToRelative(0f, -0.45f, -0.54f, -0.67f, -0.85f, -0.35f)
    lineTo(8.35f, 5.65f)
    curveToRelative(-0.2f, 0.2f, -0.2f, 0.51f, 0f, 0.71f)
    lineToRelative(2.79f, 2.79f)
    curveTo(11.46f, 9.46f, 12f, 9.24f, 12f, 8.79f)
    verticalLineTo(7f)
    curveToRelative(3.31f, 0f, 6f, 2.69f, 6f, 6f)
    curveToRelative(0f, 2.72f, -1.83f, 5.02f, -4.31f, 5.75f)
    curveTo(13.27f, 18.87f, 13f, 19.27f, 13f, 19.7f)
    verticalLineToRelative(0f)
    curveToRelative(0f, 0.65f, 0.62f, 1.16f, 1.25f, 0.97f)
    curveTo(17.57f, 19.7f, 20f, 16.64f, 20f, 13f)
    curveTo(20f, 8.58f, 16.42f, 5f, 12f, 5f)
    close()
}

private fun PathBuilder.appendRestartAltPart2() {
    moveTo(6f, 13f)
    curveToRelative(0f, -1.34f, 0.44f, -2.58f, 1.19f, -3.59f)
    curveToRelative(0.3f, -0.4f, 0.26f, -0.95f, -0.09f, -1.31f)
    lineToRelative(0f, 0f)
    curveTo(6.68f, 7.68f, 5.96f, 7.72f, 5.6f, 8.2f)
    curveTo(4.6f, 9.54f, 4f, 11.2f, 4f, 13f)
    curveToRelative(0f, 3.64f, 2.43f, 6.7f, 5.75f, 7.67f)
    curveTo(10.38f, 20.86f, 11f, 20.35f, 11f, 19.7f)
    verticalLineToRelative(0f)
    curveToRelative(0f, -0.43f, -0.27f, -0.83f, -0.69f, -0.95f)
    curveTo(7.83f, 18.02f, 6f, 15.72f, 6f, 13f)
    close()
}

internal fun buildRestore(): ImageVector =
    appIcon(name = "Rounded.Restore") {
        appIconPath() {
            appendRestorePart1()
            appendRestorePart2()
        }
    }

private fun PathBuilder.appendRestorePart1() {
    moveTo(13.25f, 3f)
    curveToRelative(-5.09f, -0.14f, -9.26f, 3.94f, -9.26f, 9f)
    lineTo(2.2f, 12f)
    curveToRelative(-0.45f, 0f, -0.67f, 0.54f, -0.35f, 0.85f)
    lineToRelative(2.79f, 2.8f)
    curveToRelative(0.2f, 0.2f, 0.51f, 0.2f, 0.71f, 0f)
    lineToRelative(2.79f, -2.8f)
    curveToRelative(0.32f, -0.31f, 0.09f, -0.85f, -0.35f, -0.85f)
    horizontalLineToRelative(-1.8f)
    curveToRelative(0f, -3.9f, 3.18f, -7.05f, 7.1f, -7f)
    curveToRelative(3.72f, 0.05f, 6.85f, 3.18f, 6.9f, 6.9f)
    curveToRelative(0.05f, 3.91f, -3.1f, 7.1f, -7f, 7.1f)
    curveToRelative(-1.61f, 0f, -3.1f, -0.55f, -4.28f, -1.48f)
    curveToRelative(-0.4f, -0.31f, -0.96f, -0.28f, -1.32f, 0.08f)
    curveToRelative(-0.42f, 0.43f, -0.39f, 1.13f, 0.08f, 1.5f)
    curveToRelative(1.52f, 1.19f, 3.44f, 1.9f, 5.52f, 1.9f)
}

private fun PathBuilder.appendRestorePart2() {
    curveToRelative(5.05f, 0f, 9.14f, -4.17f, 9f, -9.26f)
    curveToRelative(-0.13f, -4.69f, -4.05f, -8.61f, -8.74f, -8.74f)
    close()
    moveTo(12.74f, 8f)
    curveToRelative(-0.41f, 0f, -0.75f, 0.34f, -0.75f, 0.75f)
    verticalLineToRelative(3.68f)
    curveToRelative(0f, 0.35f, 0.19f, 0.68f, 0.49f, 0.86f)
    lineToRelative(3.12f, 1.85f)
    curveToRelative(0.36f, 0.21f, 0.82f, 0.09f, 1.03f, -0.26f)
    curveToRelative(0.21f, -0.36f, 0.09f, -0.82f, -0.26f, -1.03f)
    lineToRelative(-2.88f, -1.71f)
    verticalLineToRelative(-3.4f)
    curveToRelative(0f, -0.4f, -0.33f, -0.74f, -0.75f, -0.74f)
    close()
}

internal fun buildSchedule(): ImageVector =
    appIcon(name = "Rounded.Schedule") {
        appIconPath() {
            appendSchedulePart1()
            appendSchedulePart2()
        }
    }

private fun PathBuilder.appendSchedulePart1() {
    moveTo(11.99f, 2f)
    curveTo(6.47f, 2f, 2f, 6.48f, 2f, 12f)
    reflectiveCurveToRelative(4.47f, 10f, 9.99f, 10f)
    curveTo(17.52f, 22f, 22f, 17.52f, 22f, 12f)
    reflectiveCurveTo(17.52f, 2f, 11.99f, 2f)
    close()
    moveTo(12f, 20f)
    curveToRelative(-4.42f, 0f, -8f, -3.58f, -8f, -8f)
    reflectiveCurveToRelative(3.58f, -8f, 8f, -8f)
    reflectiveCurveToRelative(8f, 3.58f, 8f, 8f)
    reflectiveCurveToRelative(-3.58f, 8f, -8f, 8f)
    close()
    moveTo(11.78f, 7f)
    horizontalLineToRelative(-0.06f)
    curveToRelative(-0.4f, 0f, -0.72f, 0.32f, -0.72f, 0.72f)
    verticalLineToRelative(4.72f)
    curveToRelative(0f, 0.35f, 0.18f, 0.68f, 0.49f, 0.86f)
    lineToRelative(4.15f, 2.49f)
}

private fun PathBuilder.appendSchedulePart2() {
    curveToRelative(0.34f, 0.2f, 0.78f, 0.1f, 0.98f, -0.24f)
    curveToRelative(0.21f, -0.34f, 0.1f, -0.79f, -0.25f, -0.99f)
    lineToRelative(-3.87f, -2.3f)
    lineTo(12.5f, 7.72f)
    curveToRelative(0f, -0.4f, -0.32f, -0.72f, -0.72f, -0.72f)
    close()
}

internal fun buildSecurity(): ImageVector =
    appIcon(name = "Rounded.Security") {
        appIconPath() {
            moveTo(11.19f, 1.36f)
            lineToRelative(-7f, 3.11f)
            curveTo(3.47f, 4.79f, 3f, 5.51f, 3f, 6.3f)
            verticalLineTo(11f)
            curveToRelative(0f, 5.55f, 3.84f, 10.74f, 9f, 12f)
            curveToRelative(5.16f, -1.26f, 9f, -6.45f, 9f, -12f)
            verticalLineTo(6.3f)
            curveToRelative(0f, -0.79f, -0.47f, -1.51f, -1.19f, -1.83f)
            lineToRelative(-7f, -3.11f)
            curveToRelative(-0.51f, -0.23f, -1.11f, -0.23f, -1.62f, 0f)
            close()
            moveTo(12f, 11.99f)
            horizontalLineToRelative(7f)
            curveToRelative(-0.53f, 4.12f, -3.28f, 7.79f, -7f, 8.94f)
            verticalLineTo(12f)
            horizontalLineTo(5f)
            verticalLineTo(6.3f)
            lineToRelative(7f, -3.11f)
            verticalLineToRelative(8.8f)
            close()
        }
    }

internal fun buildSelectAll(): ImageVector =
    appIcon(name = "Rounded.SelectAll") {
        appIconPath() {
            appendSelectAllPart1()
            appendSelectAllPart2()
            appendSelectAllPart3()
        }
    }

private fun PathBuilder.appendSelectAllPart1() {
    moveTo(3f, 5f)
    horizontalLineToRelative(2f)
    verticalLineTo(3f)
    curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
    close()
    moveTo(3f, 9f)
    horizontalLineToRelative(2f)
    verticalLineTo(7f)
    horizontalLineTo(3f)
    verticalLineToRelative(2f)
    close()
    moveTo(3f, 13f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(-2f)
    horizontalLineTo(3f)
    verticalLineToRelative(2f)
    close()
    moveTo(3f, 17f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(-2f)
    horizontalLineTo(3f)
    verticalLineToRelative(2f)
    close()
    moveTo(5f, 21f)
    verticalLineToRelative(-2f)
    horizontalLineTo(3f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    close()
    moveTo(7f, 21f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(-2f)
    horizontalLineTo(7f)
    verticalLineToRelative(2f)
    close()
}

private fun PathBuilder.appendSelectAllPart2() {
    moveTo(11f, 21f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(-2f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(2f)
    close()
    moveTo(15f, 21f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(-2f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(2f)
    close()
    moveTo(19f, 21f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(2f)
    close()
    moveTo(19f, 17f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(-2f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(2f)
    close()
    moveTo(19f, 13f)
    horizontalLineToRelative(2f)
    verticalLineToRelative(-2f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(2f)
    close()
    moveTo(19f, 9f)
    horizontalLineToRelative(2f)
    verticalLineTo(7f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(2f)
    close()
}

private fun PathBuilder.appendSelectAllPart3() {
    moveTo(19f, 3f)
    verticalLineToRelative(2f)
    horizontalLineToRelative(2f)
    curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
    close()
    moveTo(15f, 5f)
    horizontalLineToRelative(2f)
    verticalLineTo(3f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(2f)
    close()
    moveTo(11f, 5f)
    horizontalLineToRelative(2f)
    verticalLineTo(3f)
    horizontalLineToRelative(-2f)
    verticalLineToRelative(2f)
    close()
    moveTo(7f, 5f)
    horizontalLineToRelative(2f)
    verticalLineTo(3f)
    horizontalLineTo(7f)
    verticalLineToRelative(2f)
    close()
    moveTo(8f, 17f)
    horizontalLineToRelative(8f)
    curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
    verticalLineTo(8f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    horizontalLineTo(8f)
    curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
    verticalLineToRelative(8f)
    curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
    close()
    moveTo(9f, 9f)
    horizontalLineToRelative(6f)
    verticalLineToRelative(6f)
    horizontalLineTo(9f)
    verticalLineTo(9f)
    close()
}

internal fun buildShield(): ImageVector =
    appIcon(name = "Rounded.Shield") {
        appIconPath() {
            moveTo(11.3f, 2.26f)
            lineToRelative(-6f, 2.25f)
            curveTo(4.52f, 4.81f, 4f, 5.55f, 4f, 6.39f)
            verticalLineToRelative(4.7f)
            curveToRelative(0f, 4.83f, 3.13f, 9.37f, 7.43f, 10.75f)
            curveToRelative(0.37f, 0.12f, 0.77f, 0.12f, 1.14f, 0f)
            curveToRelative(4.3f, -1.38f, 7.43f, -5.91f, 7.43f, -10.75f)
            verticalLineToRelative(-4.7f)
            curveToRelative(0f, -0.83f, -0.52f, -1.58f, -1.3f, -1.87f)
            lineToRelative(-6f, -2.25f)
            curveTo(12.25f, 2.09f, 11.75f, 2.09f, 11.3f, 2.26f)
            close()
        }
    }

internal fun buildStop(): ImageVector =
    appIcon(name = "Rounded.Stop") {
        appIconPath() {
            moveTo(8f, 6f)
            horizontalLineToRelative(8f)
            curveToRelative(1.1f, 0f, 2f, 0.9f, 2f, 2f)
            verticalLineToRelative(8f)
            curveToRelative(0f, 1.1f, -0.9f, 2f, -2f, 2f)
            horizontalLineTo(8f)
            curveToRelative(-1.1f, 0f, -2f, -0.9f, -2f, -2f)
            verticalLineTo(8f)
            curveToRelative(0f, -1.1f, 0.9f, -2f, 2f, -2f)
            close()
        }
    }

internal fun buildSystemUpdate(): ImageVector =
    appIcon(name = "Rounded.SystemUpdate") {
        appIconPath() {
            appendSystemUpdatePart1()
            appendSystemUpdatePart2()
        }
    }

private fun PathBuilder.appendSystemUpdatePart1() {
    moveTo(17f, 1.01f)
    lineTo(7f, 1f)
    curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
    verticalLineToRelative(18f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(10f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    lineTo(19f, 3f)
    curveToRelative(0f, -1.1f, -0.9f, -1.99f, -2f, -1.99f)
    close()
    moveTo(17f, 19f)
    lineTo(7f, 19f)
    lineTo(7f, 5f)
    horizontalLineToRelative(10f)
    verticalLineToRelative(14f)
    close()
    moveTo(14.79f, 13f)
    lineTo(13f, 13f)
    lineTo(13f, 9f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    reflectiveCurveToRelative(-1f, 0.45f, -1f, 1f)
    verticalLineToRelative(4f)
    lineTo(9.21f, 13f)
    curveToRelative(-0.45f, 0f, -0.67f, 0.54f, -0.35f, 0.85f)
}

private fun PathBuilder.appendSystemUpdatePart2() {
    lineToRelative(2.79f, 2.79f)
    curveToRelative(0.2f, 0.2f, 0.51f, 0.2f, 0.71f, 0f)
    lineToRelative(2.79f, -2.79f)
    curveToRelative(0.31f, -0.31f, 0.09f, -0.85f, -0.36f, -0.85f)
    close()
}

internal fun buildSystemUpdateAlt(): ImageVector =
    appIcon(name = "Rounded.SystemUpdateAlt") {
        appIconPath() {
            appendSystemUpdateAltPart1()
            appendSystemUpdateAltPart2()
        }
    }

private fun PathBuilder.appendSystemUpdateAltPart1() {
    moveTo(12.35f, 15.65f)
    lineToRelative(2.79f, -2.79f)
    curveToRelative(0.31f, -0.31f, 0.09f, -0.85f, -0.35f, -0.85f)
    horizontalLineTo(13f)
    verticalLineTo(4f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
    reflectiveCurveToRelative(-1f, 0.45f, -1f, 1f)
    verticalLineToRelative(8f)
    horizontalLineTo(9.21f)
    curveToRelative(-0.45f, 0f, -0.67f, 0.54f, -0.35f, 0.85f)
    lineToRelative(2.79f, 2.79f)
    curveToRelative(0.19f, 0.2f, 0.51f, 0.2f, 0.7f, 0.01f)
    close()
    moveTo(21f, 3f)
    horizontalLineToRelative(-5.01f)
    curveToRelative(-0.54f, 0f, -0.99f, 0.45f, -0.99f, 0.99f)
    curveToRelative(0f, 0.55f, 0.45f, 0.99f, 0.99f, 0.99f)
    horizontalLineTo(20f)
    curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
    verticalLineToRelative(12.03f)
}

private fun PathBuilder.appendSystemUpdateAltPart2() {
    curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f)
    horizontalLineTo(4f)
    curveToRelative(-0.55f, 0f, -1f, -0.45f, -1f, -1f)
    verticalLineTo(5.99f)
    curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f)
    horizontalLineToRelative(4.01f)
    curveToRelative(0.54f, 0f, 0.99f, -0.45f, 0.99f, -0.99f)
    curveToRelative(0f, -0.55f, -0.45f, -1f, -0.99f, -1f)
    horizontalLineTo(3f)
    curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
    verticalLineToRelative(14f)
    curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
    horizontalLineToRelative(18f)
    curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
    verticalLineTo(5f)
    curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
    close()
}

internal fun buildReply(): ImageVector =
    appIcon(name = "Rounded.Reply", autoMirror = true) {
        appIconPath {
            moveTo(10f, 9f)
            verticalLineTo(7.41f)
            curveToRelative(0f, -0.89f, -1.08f, -1.34f, -1.71f, -0.71f)
            lineTo(3.7f, 11.29f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
            lineToRelative(4.59f, 4.59f)
            curveToRelative(0.63f, 0.63f, 1.71f, 0.19f, 1.71f, -0.7f)
            verticalLineTo(14.9f)
            curveToRelative(5f, 0f, 8.5f, 1.6f, 11f, 5.1f)
            curveToRelative(-1f, -5f, -4f, -10f, -11f, -11f)
            close()
        }
    }
