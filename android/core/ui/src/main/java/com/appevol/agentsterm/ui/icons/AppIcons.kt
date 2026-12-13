package com.appevol.agentsterm.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.DefaultFillType
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Local Material Icon vector definitions extracted verbatim from `material-icons-extended` so
 * `:app` does not bundle the 34 MB extended icon library.
 *
 * All icons match the Rounded Material style except [PushPinOutlined] (Outlined) and [OpenInNew]
 * (AutoMirrored Rounded).
 */
object AppIcons {
    private var _arrowDownward: ImageVector? = null
    val ArrowDownward: ImageVector
        get() = _arrowDownward ?: buildArrowDownward().also { _arrowDownward = it }

    private var _arrowUpward: ImageVector? = null
    val ArrowUpward: ImageVector
        get() = _arrowUpward ?: buildArrowUpward().also { _arrowUpward = it }

    private var _autoAwesome: ImageVector? = null
    val AutoAwesome: ImageVector
        get() = _autoAwesome ?: buildAutoAwesome().also { _autoAwesome = it }

    private var _autoFixHigh: ImageVector? = null
    val AutoFixHigh: ImageVector
        get() = _autoFixHigh ?: buildAutoFixHigh().also { _autoFixHigh = it }

    private var _brokenImage: ImageVector? = null
    val BrokenImage: ImageVector
        get() = _brokenImage ?: buildBrokenImage().also { _brokenImage = it }

    private var _bugReport: ImageVector? = null
    val BugReport: ImageVector
        get() = _bugReport ?: buildBugReport().also { _bugReport = it }

    private var _checkBox: ImageVector? = null
    val CheckBox: ImageVector
        get() = _checkBox ?: buildCheckBox().also { _checkBox = it }

    private var _checkBoxOutlineBlank: ImageVector? = null
    val CheckBoxOutlineBlank: ImageVector
        get() =
            _checkBoxOutlineBlank ?: buildCheckBoxOutlineBlank().also { _checkBoxOutlineBlank = it }

    private var _checkCircleOutline: ImageVector? = null
    val CheckCircleOutline: ImageVector
        get() = _checkCircleOutline ?: buildCheckCircleOutline().also { _checkCircleOutline = it }

    private var _cloudUpload: ImageVector? = null
    val CloudUpload: ImageVector
        get() = _cloudUpload ?: buildCloudUpload().also { _cloudUpload = it }

    private var _code: ImageVector? = null
    val Code: ImageVector
        get() = _code ?: buildCode().also { _code = it }

    private var _contentCopy: ImageVector? = null
    val ContentCopy: ImageVector
        get() = _contentCopy ?: buildContentCopy().also { _contentCopy = it }

    private var _contentPaste: ImageVector? = null
    val ContentPaste: ImageVector
        get() = _contentPaste ?: buildContentPaste().also { _contentPaste = it }

    private var _dataUsage: ImageVector? = null
    val DataUsage: ImageVector
        get() = _dataUsage ?: buildDataUsage().also { _dataUsage = it }

    private var _deleteOutline: ImageVector? = null
    val DeleteOutline: ImageVector
        get() = _deleteOutline ?: buildDeleteOutline().also { _deleteOutline = it }

    private var _deleteSweep: ImageVector? = null
    val DeleteSweep: ImageVector
        get() = _deleteSweep ?: buildDeleteSweep().also { _deleteSweep = it }

    private var _desktopWindows: ImageVector? = null
    val DesktopWindows: ImageVector
        get() = _desktopWindows ?: buildDesktopWindows().also { _desktopWindows = it }

    private var _description: ImageVector? = null
    val Description: ImageVector
        get() = _description ?: buildDescription().also { _description = it }

    private var _download: ImageVector? = null
    val Download: ImageVector
        get() = _download ?: buildDownload().also { _download = it }

    private var _errorOutline: ImageVector? = null
    val ErrorOutline: ImageVector
        get() = _errorOutline ?: buildErrorOutline().also { _errorOutline = it }

    private var _expandLess: ImageVector? = null
    val ExpandLess: ImageVector
        get() = _expandLess ?: buildExpandLess().also { _expandLess = it }

    private var _expandMore: ImageVector? = null
    val ExpandMore: ImageVector
        get() = _expandMore ?: buildExpandMore().also { _expandMore = it }

    private var _folder: ImageVector? = null
    val Folder: ImageVector
        get() = _folder ?: buildFolder().also { _folder = it }

    private var _forward: ImageVector? = null
    val Forward: ImageVector
        get() = _forward ?: buildForward().also { _forward = it }

    private var _history: ImageVector? = null
    val History: ImageVector
        get() = _history ?: buildHistory().also { _history = it }

    private var _hub: ImageVector? = null
    val Hub: ImageVector
        get() = _hub ?: buildHub().also { _hub = it }

    private var _image: ImageVector? = null
    val Image: ImageVector
        get() = _image ?: buildImage().also { _image = it }

    private var _infoOutline: ImageVector? = null
    val InfoOutline: ImageVector
        get() = _infoOutline ?: buildInfoOutline().also { _infoOutline = it }

    private var _key: ImageVector? = null
    val Key: ImageVector
        get() = _key ?: buildKey().also { _key = it }

    private var _keyboard: ImageVector? = null
    val Keyboard: ImageVector
        get() = _keyboard ?: buildKeyboard().also { _keyboard = it }

    private var _link: ImageVector? = null
    val Link: ImageVector
        get() = _link ?: buildLink().also { _link = it }

    private var _micNone: ImageVector? = null
    val MicNone: ImageVector
        get() = _micNone ?: buildMicNone().also { _micNone = it }

    private var _openInBrowser: ImageVector? = null
    val OpenInBrowser: ImageVector
        get() = _openInBrowser ?: buildOpenInBrowser().also { _openInBrowser = it }

    private var _openInFull: ImageVector? = null
    val OpenInFull: ImageVector
        get() = _openInFull ?: buildOpenInFull().also { _openInFull = it }

    private var _openInNew: ImageVector? = null
    val OpenInNew: ImageVector
        get() = _openInNew ?: buildOpenInNew().also { _openInNew = it }

    private var _palette: ImageVector? = null
    val Palette: ImageVector
        get() = _palette ?: buildPalette().also { _palette = it }

    private var _photoCamera: ImageVector? = null
    val PhotoCamera: ImageVector
        get() = _photoCamera ?: buildPhotoCamera().also { _photoCamera = it }

    private var _photoLibrary: ImageVector? = null
    val PhotoLibrary: ImageVector
        get() = _photoLibrary ?: buildPhotoLibrary().also { _photoLibrary = it }

    private var _psychology: ImageVector? = null
    val Psychology: ImageVector
        get() = _psychology ?: buildPsychology().also { _psychology = it }

    private var _public: ImageVector? = null
    val Public: ImageVector
        get() = _public ?: buildPublic().also { _public = it }

    private var _pushPin: ImageVector? = null
    val PushPin: ImageVector
        get() = _pushPin ?: buildPushPin().also { _pushPin = it }

    private var _pushPinOutlined: ImageVector? = null
    val PushPinOutlined: ImageVector
        get() = _pushPinOutlined ?: buildPushPinOutlined().also { _pushPinOutlined = it }

    private var _reply: ImageVector? = null
    val Reply: ImageVector
        get() = _reply ?: buildReply().also { _reply = it }

    private var _restartAlt: ImageVector? = null
    val RestartAlt: ImageVector
        get() = _restartAlt ?: buildRestartAlt().also { _restartAlt = it }

    private var _restore: ImageVector? = null
    val Restore: ImageVector
        get() = _restore ?: buildRestore().also { _restore = it }

    private var _schedule: ImageVector? = null
    val Schedule: ImageVector
        get() = _schedule ?: buildSchedule().also { _schedule = it }

    private var _security: ImageVector? = null
    val Security: ImageVector
        get() = _security ?: buildSecurity().also { _security = it }

    private var _selectAll: ImageVector? = null
    val SelectAll: ImageVector
        get() = _selectAll ?: buildSelectAll().also { _selectAll = it }

    private var _shield: ImageVector? = null
    val Shield: ImageVector
        get() = _shield ?: buildShield().also { _shield = it }

    private var _stop: ImageVector? = null
    val Stop: ImageVector
        get() = _stop ?: buildStop().also { _stop = it }

    private var _systemUpdate: ImageVector? = null
    val SystemUpdate: ImageVector
        get() = _systemUpdate ?: buildSystemUpdate().also { _systemUpdate = it }

    private var _systemUpdateAlt: ImageVector? = null
    val SystemUpdateAlt: ImageVector
        get() = _systemUpdateAlt ?: buildSystemUpdateAlt().also { _systemUpdateAlt = it }

    private var _terminal: ImageVector? = null
    val Terminal: ImageVector
        get() = _terminal ?: buildTerminal().also { _terminal = it }

    private var _tune: ImageVector? = null
    val Tune: ImageVector
        get() = _tune ?: buildTune().also { _tune = it }

    private var _visibility: ImageVector? = null
    val Visibility: ImageVector
        get() = _visibility ?: buildVisibility().also { _visibility = it }

    private var _visibilityOff: ImageVector? = null
    val VisibilityOff: ImageVector
        get() = _visibilityOff ?: buildVisibilityOff().also { _visibilityOff = it }

    private var _wifiOff: ImageVector? = null
    val WifiOff: ImageVector
        get() = _wifiOff ?: buildWifiOff().also { _wifiOff = it }

    private var _zoomIn: ImageVector? = null
    val ZoomIn: ImageVector
        get() = _zoomIn ?: buildZoomIn().also { _zoomIn = it }

    private var _zoomOut: ImageVector? = null
    val ZoomOut: ImageVector
        get() = _zoomOut ?: buildZoomOut().also { _zoomOut = it }
}

private const val MATERIAL_ICON_DIMENSION = 24f

internal fun appIcon(
    name: String,
    autoMirror: Boolean = false,
    block: ImageVector.Builder.() -> ImageVector.Builder,
): ImageVector =
    ImageVector.Builder(
            name = name,
            defaultWidth = MATERIAL_ICON_DIMENSION.dp,
            defaultHeight = MATERIAL_ICON_DIMENSION.dp,
            viewportWidth = MATERIAL_ICON_DIMENSION,
            viewportHeight = MATERIAL_ICON_DIMENSION,
            autoMirror = autoMirror,
        )
        .block()
        .build()

internal fun ImageVector.Builder.appIconPath(
    pathFillType: PathFillType = DefaultFillType,
    pathBuilder: PathBuilder.() -> Unit,
): ImageVector.Builder =
    path(
        fill = SolidColor(Color.Black),
        fillAlpha = 1f,
        stroke = null,
        strokeAlpha = 1f,
        strokeLineWidth = 1f,
        strokeLineCap = StrokeCap.Butt,
        strokeLineJoin = StrokeJoin.Bevel,
        strokeLineMiter = 1f,
        pathFillType = pathFillType,
        pathBuilder = pathBuilder,
    )
