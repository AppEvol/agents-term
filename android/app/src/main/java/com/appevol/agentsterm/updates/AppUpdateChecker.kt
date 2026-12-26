package com.appevol.agentsterm.updates

import com.appevol.agentsterm.BuildConfig
import com.appevol.agentsterm.data.debug.DebugRecorder
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

val APP_RELEASES_BASE_URL: String = BuildConfig.APP_RELEASES_BASE_URL
val APP_LATEST_RELEASE_URL: String = "$APP_RELEASES_BASE_URL/latest"
const val APP_PLAY_STORE_URL: String =
    "https://play.google.com/store/apps/details?id=com.appevol.agentsterm"

/** Which update channel an installed build uses. */
enum class AppUpdateChannel(
    val apkFilename: String,
    val usesGitHubReleases: Boolean,
) {
    /** Every green `main` build (debug APK), found through GitHub's Latest release redirect. */
    LATEST("AgentsTerm-debug.apk", usesGitHubReleases = true),

    /**
     * Official non-debug release build distributed through Google Play; never polls GitHub or
     * prompts users to sideload APKs.
     */
    PLAY_STORE("AgentsTerm-release.apk", usesGitHubReleases = false);

    companion object {
        val current: AppUpdateChannel
            get() = if (BuildConfig.OFFICIAL_RELEASE_BUILD) PLAY_STORE else LATEST
    }
}

private const val RELEASE_CHECK_TIMEOUT_SECONDS = 10L
private const val HTTP_REDIRECT_MIN = 300
private const val HTTP_REDIRECT_MAX = 399
private const val RELEASES_TAG_SEGMENT = "/releases/tag/"

private val APP_VERSION_REGEX =
    Regex("^v?(\\d+)\\.(\\d+)(?:\\.(\\d+))?(?:-([0-9a-fA-F]{7,40}))?(-preview)?$")

/**
 * Parsed representation of an AgentsTerm app version or GitHub release tag, such as
 * `0.3.457-cc4da24`, `v0.3.457-cc4da24`, `v0.3.457-cc4da24-preview`, or `0.3`.
 */
data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int?,
    val commitHash: String? = null,
    val isPreview: Boolean = false,
) : Comparable<AppVersion> {
    val hasReleaseBuildNumber: Boolean
        get() = patch != null

    val shortLabel: String
        get() = if (patch != null) "v$major.$minor.$patch" else "v$major.$minor"

    override fun compareTo(other: AppVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        val selfPatch = patch ?: 0
        val otherPatch = other.patch ?: 0
        if (selfPatch != otherPatch) return selfPatch.compareTo(otherPatch)
        // A stable release with the same numeric tuple supersedes a preview build.
        if (isPreview != other.isPreview) return if (isPreview) -1 else 1
        return 0
    }
}

data class AppReleaseInfo(
    val tagName: String,
    val version: AppVersion,
    val releasePageUrl: String,
    val apkDownloadUrl: String,
)

fun parseAppVersion(raw: String): AppVersion? {
    val trimmed = raw.trim()
    val match = APP_VERSION_REGEX.matchEntire(trimmed) ?: return null
    val major = match.groupValues[1].toIntOrNull() ?: return null
    val minor = match.groupValues[2].toIntOrNull() ?: return null
    val patch = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull()
    val commit = match.groupValues[4].takeIf { it.isNotEmpty() }?.lowercase()
    val isPreview = match.groupValues[5].isNotEmpty()
    return AppVersion(
        major = major,
        minor = minor,
        patch = patch,
        commitHash = commit,
        isPreview = isPreview,
    )
}

/**
 * True for unversioned local builds (`versionName="<major>.<minor>"` from `VERSION`,
 * `versionCode=1`), which should not nag developers with automatic update reminders.
 */
fun isLocalDevAppVersion(
    versionName: String = BuildConfig.VERSION_NAME,
    versionCode: Int = BuildConfig.VERSION_CODE,
): Boolean {
    val parsed = parseAppVersion(versionName) ?: return true
    return !parsed.hasReleaseBuildNumber && versionCode <= 1
}

fun formatInstalledAppVersionLabel(versionName: String = BuildConfig.VERSION_NAME): String {
    val clean = versionName.trim().removePrefix("v").ifEmpty { "dev" }
    return "v$clean"
}

private fun effectiveInstalledAppVersion(
    currentVersionName: String,
    currentVersionCode: Int,
): AppVersion? {
    if (isLocalDevAppVersion(currentVersionName, currentVersionCode)) return null
    val parsed = parseAppVersion(currentVersionName) ?: return null
    return if (parsed.hasReleaseBuildNumber) {
        parsed
    } else {
        parsed.copy(patch = currentVersionCode)
    }
}

/**
 * Returns true when [latestRelease] is strictly newer than the installed app version. Unversioned
 * local dev builds return false.
 */
fun isNewerReleaseAvailable(
    latestRelease: AppReleaseInfo,
    currentVersionName: String = BuildConfig.VERSION_NAME,
    currentVersionCode: Int = BuildConfig.VERSION_CODE,
): Boolean {
    val effectiveCurrent =
        effectiveInstalledAppVersion(currentVersionName, currentVersionCode) ?: return false
    return latestRelease.version > effectiveCurrent
}

/**
 * Returns true when the installed app version is strictly newer than [latestRelease] (for example,
 * a dev or preview build ahead of the latest published GitHub release). Unversioned local dev
 * builds return false.
 */
fun isInstalledAheadOfRelease(
    latestRelease: AppReleaseInfo,
    currentVersionName: String = BuildConfig.VERSION_NAME,
    currentVersionCode: Int = BuildConfig.VERSION_CODE,
): Boolean {
    val effectiveCurrent =
        effectiveInstalledAppVersion(currentVersionName, currentVersionCode) ?: return false
    return effectiveCurrent > latestRelease.version
}

fun parseReleaseTagFromLocation(location: String): String? {
    val trimmed = location.trim()
    val idx = trimmed.indexOf(RELEASES_TAG_SEGMENT)
    if (idx < 0) return null
    val afterSegment =
        trimmed
            .substring(idx + RELEASES_TAG_SEGMENT.length)
            .substringBefore('?')
            .substringBefore('#')
            .trimEnd('/')
            .trim()
    if (
        afterSegment.isEmpty() ||
            afterSegment.contains('/') ||
            afterSegment.equals("latest", ignoreCase = true)
    ) {
        return null
    }
    return afterSegment
}

fun appReleaseInfoFromTag(
    tagName: String,
    releasesBaseUrl: String = APP_RELEASES_BASE_URL,
    releasePageUrl: String? = null,
    apkFilename: String = AppUpdateChannel.current.apkFilename,
): AppReleaseInfo? {
    val cleanTag = tagName.trim()
    val parsed = parseAppVersion(cleanTag) ?: return null
    if (!parsed.hasReleaseBuildNumber) return null
    val base = releasesBaseUrl.trimEnd('/')
    return AppReleaseInfo(
        tagName = cleanTag,
        version = parsed,
        releasePageUrl =
            releasePageUrl?.trim()?.takeIf { it.isNotEmpty() } ?: "$base/tag/$cleanTag",
        apkDownloadUrl = "$base/download/$cleanTag/$apkFilename",
    )
}

interface AppReleaseFetcher {
    suspend fun fetchLatestRelease(): Result<AppReleaseInfo>
}

/**
 * Discovers the newest nightly release on [AppUpdateChannel.LATEST] without the GitHub REST API
 * (and its 60 req/hr IP rate limit) by sending a `HEAD` request to GitHub's `/releases/latest`
 * redirect endpoint and reading the tag from the `Location` header.
 *
 * Official builds ([AppUpdateChannel.PLAY_STORE]) never contact GitHub for app updates.
 */
class GitHubAppReleaseFetcher(
    private val latestReleaseUrl: String = APP_LATEST_RELEASE_URL,
    private val releasesBaseUrl: String = APP_RELEASES_BASE_URL,
    internal val client: OkHttpClient = defaultClient(),
    private val debugRecorder: DebugRecorder? = null,
    private val userAgent: String = "AgentsTerm/${BuildConfig.VERSION_NAME}",
    private val channel: AppUpdateChannel = AppUpdateChannel.current,
) : AppReleaseFetcher {

    override suspend fun fetchLatestRelease(): Result<AppReleaseInfo> {
        if (!channel.usesGitHubReleases) {
            return Result.failure(
                IllegalStateException("App updates are managed by Google Play"),
            )
        }
        return suspendCancellableCoroutine { cont ->
            val request =
                Request.Builder()
                    .header("User-Agent", userAgent)
                    .url(latestReleaseUrl)
                    .head()
                    .build()
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (call.isCanceled() || !cont.isActive) return
                        debugRecorder?.record(
                            category = "update",
                            event = "app_release_check_failed",
                            detail = e.message ?: "I/O error checking latest app release",
                        )
                        if (cont.isActive) cont.resume(Result.failure(e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val result = response.use { parseLatestRedirect(it) }
                            if (cont.isActive) cont.resume(result)
                        } catch (err: IOException) {
                            if (call.isCanceled() || !cont.isActive) return
                            debugRecorder?.record(
                                category = "update",
                                event = "app_release_check_failed",
                                detail = err.message ?: "I/O error checking latest app release",
                            )
                            if (cont.isActive) cont.resume(Result.failure(err))
                        }
                    }
                },
            )
        }
    }

    private fun parseLatestRedirect(response: Response): Result<AppReleaseInfo> {
        val location = response.header("Location")?.trim().orEmpty()
        if (response.code !in HTTP_REDIRECT_MIN..HTTP_REDIRECT_MAX || location.isEmpty()) {
            return Result.failure(
                IOException("Unexpected release lookup status HTTP ${response.code}"),
            )
        }
        val tag =
            parseReleaseTagFromLocation(location)
                ?: return Result.failure(
                    IOException("Release redirect did not contain a valid tag: $location"),
                )
        val resolvedPageUrl = response.request.url.resolve(location)?.toString()
        val info =
            appReleaseInfoFromTag(
                tagName = tag,
                releasesBaseUrl = releasesBaseUrl,
                releasePageUrl = resolvedPageUrl,
                apkFilename = channel.apkFilename,
            )
                ?: return Result.failure(
                    IOException("Unrecognized release tag format: $tag"),
                )
        debugRecorder?.record(
            category = "update",
            event = "app_release_checked",
            detail = "Latest GitHub release: ${info.tagName}",
        )
        return Result.success(info)
    }

    companion object {
        fun defaultClient(baseClient: OkHttpClient? = null): OkHttpClient =
            (baseClient?.newBuilder() ?: OkHttpClient.Builder())
                .connectTimeout(RELEASE_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(RELEASE_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .pingInterval(0, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
    }
}
