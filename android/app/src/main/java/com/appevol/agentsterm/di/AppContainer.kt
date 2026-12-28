package com.appevol.agentsterm.di

import android.app.Application
import com.appevol.agentsterm.BuildConfig
import com.appevol.agentsterm.artifacts.HtmlArtifactController
import com.appevol.agentsterm.attachments.AttachmentController
import com.appevol.agentsterm.attachments.AttachmentImageStore
import com.appevol.agentsterm.attachments.VmInlineImageFetchResult
import com.appevol.agentsterm.attachments.VmInlineImageStore
import com.appevol.agentsterm.attachments.attachmentControllerFor
import com.appevol.agentsterm.connect.AndroidNetworkConnectivityMonitor
import com.appevol.agentsterm.connect.SshBootstrapClient
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.debug.AndroidDebugPlatform
import com.appevol.agentsterm.debug.DebugPlatform
import com.appevol.agentsterm.debug.JankStatsTracker
import com.appevol.agentsterm.desktop.DesktopController
import com.appevol.agentsterm.desktop.DesktopStreamSession
import com.appevol.agentsterm.desktop.OkHttpDesktopSocketClient
import com.appevol.agentsterm.reminders.ReminderAlarmScheduling
import com.appevol.agentsterm.reminders.ReminderController
import com.appevol.agentsterm.reminders.ReminderMirrorStore
import com.appevol.agentsterm.reminders.alarm.ReminderAlarmScheduler
import com.appevol.agentsterm.reminders.alarm.ReminderChannels
import com.appevol.agentsterm.storage.AppSettings
import com.appevol.agentsterm.storage.SettingsStore
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.sync.NetworkConnectivityMonitor
import com.appevol.agentsterm.sync.NoOpNetworkConnectivityMonitor
import com.appevol.agentsterm.terminal.OkHttpPtySocketClient
import com.appevol.agentsterm.terminal.PtySessionManager
import com.appevol.agentsterm.terminal.PtySocketClient
import com.appevol.agentsterm.ui.chat.ChatFeedStore
import com.appevol.agentsterm.updates.AppReleaseFetcher
import com.appevol.agentsterm.updates.GitHubAppReleaseFetcher
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * Lightweight manual dependency container for the app.
 *
 * Lifecycle invariant: properties on [AppContainer] are application-scoped singletons (shared
 * OkHttp pool, settings, diagnostics), while `create*` methods produce fresh ViewModel-scoped
 * instances. In particular, [AgentsTermRepository] and [PtySessionManager] MUST be ViewModel-scoped
 * because `MainViewModel.onCleared()` closes both (`repo.close()`, `ptySessions.closeAll()`).
 */
interface AppContainer {
    val settings: AppSettings
    val debugRecorder: DebugRecorder
    val jankStatsTracker: JankStatsTracker
    val api: AgentsTermApiClient
    val networkMonitor: NetworkConnectivityMonitor
        get() = NoOpNetworkConnectivityMonitor

    val sshClient: SshBootstrapClient
    val ptySocketClient: PtySocketClient
    val appReleaseFetcher: AppReleaseFetcher
    val debugPlatform: DebugPlatform
    val ioDispatcher: CoroutineDispatcher
    val defaultDispatcher: CoroutineDispatcher
    val mainDispatcher: CoroutineDispatcher
    val clockMs: () -> Long
    val autoStartSideEffects: Boolean
    val appVersionLabel: String

    fun createRepository(onOperationalError: (String) -> Unit): AgentsTermRepository

    fun createPtySessionManager(): PtySessionManager

    /** The stream connects only while the desktop is on screen, so tests need no fake for it. */
    fun createDesktopController(
        repo: AgentsTermRepository,
        scope: CoroutineScope,
    ): DesktopController =
        DesktopController(
            repo = repo,
            api = api,
            stream =
                DesktopStreamSession(
                    socketClient = OkHttpDesktopSocketClient.fromBaseClient(api.wsClient),
                    ioDispatcher = ioDispatcher,
                    presentDispatcher = mainDispatcher,
                ),
            scope = scope,
        )

    fun createChatFeedStore(scope: CoroutineScope): ChatFeedStore

    fun createAttachmentImageStore(readConfig: () -> ConnectionConfig): AttachmentImageStore

    fun createVmInlineImageStore(readConfig: () -> ConnectionConfig): VmInlineImageStore =
        VmInlineImageStore(
            cacheDir = null,
            ioDispatcher = ioDispatcher,
            clockMs = clockMs,
        ) { _, _, _ ->
            VmInlineImageFetchResult.NotFound
        }

    fun createAttachmentController(
        scope: CoroutineScope,
        images: AttachmentImageStore,
        showBanner: (String) -> Unit,
        readConfig: () -> ConnectionConfig,
    ): AttachmentController

    fun createArtifactController(
        readConfig: () -> ConnectionConfig,
        onArtifactUpdated: (String, HtmlArtifact) -> Unit,
    ): HtmlArtifactController

    /**
     * Local mirror + alarm scheduling controller; tests use a lightweight in-memory/temp default.
     */
    fun createReminderController(
        repo: AgentsTermRepository,
        scope: CoroutineScope,
    ): ReminderController =
        ReminderController(
            repository = repo,
            mirrorStore =
                ReminderMirrorStore(
                    File(System.getProperty("java.io.tmpdir", "/tmp"), "agentsterm-test-reminders"),
                ),
            alarmScheduler =
                object : ReminderAlarmScheduling {
                    override fun syncAlarms(notes: List<ReminderNote>, nowMs: Long) = Unit

                    override fun cancelAlarm(noteId: String) = Unit
                },
            scope = scope,
            ioDispatcher = ioDispatcher,
            clockMs = clockMs,
        )
}

/** Production [AppContainer] backed by [Application] and real Android/network implementations. */
class DefaultAppContainer(
    private val application: Application,
) : AppContainer {
    override val settings: AppSettings by lazy { SettingsStore(application) }

    override val debugRecorder: DebugRecorder by lazy { DebugRecorder() }

    override val jankStatsTracker: JankStatsTracker by lazy {
        JankStatsTracker(debugRecorder = debugRecorder)
    }

    override val api: AgentsTermApiClient by lazy {
        AgentsTermApiClient(
            debugRecorder = debugRecorder,
            jsonDispatcher = defaultDispatcher,
        )
    }

    override val networkMonitor: NetworkConnectivityMonitor by lazy {
        AndroidNetworkConnectivityMonitor(
            context = application,
            dispatcher = defaultDispatcher,
        )
    }

    override val sshClient: SshBootstrapClient by lazy {
        SshBootstrapClient(settings, debugRecorder)
    }

    override val ptySocketClient: PtySocketClient by lazy {
        OkHttpPtySocketClient.fromBaseClient(api.wsClient)
    }

    override val appReleaseFetcher: AppReleaseFetcher by lazy {
        GitHubAppReleaseFetcher(
            client = GitHubAppReleaseFetcher.defaultClient(api.httpClient),
            debugRecorder = debugRecorder,
        )
    }

    override val ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    override val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default

    override val mainDispatcher: CoroutineDispatcher = Dispatchers.Main

    override val clockMs: () -> Long = { System.currentTimeMillis() }

    override val autoStartSideEffects: Boolean = true

    override val appVersionLabel: String =
        "${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE}, debug=${BuildConfig.DEBUG})"

    override val debugPlatform: DebugPlatform by lazy {
        AndroidDebugPlatform(application = application, mainDispatcher = mainDispatcher)
    }

    override fun createRepository(onOperationalError: (String) -> Unit): AgentsTermRepository =
        AgentsTermRepository(
            api = api,
            settings = settings,
            debugRecorder = debugRecorder,
            onOperationalError = onOperationalError,
            clockMs = clockMs,
            ioDispatcher = ioDispatcher,
            networkMonitor = networkMonitor,
        )

    override fun createPtySessionManager(): PtySessionManager =
        PtySessionManager(
            socketClient = ptySocketClient,
            debugRecorder = debugRecorder,
        )

    override fun createChatFeedStore(scope: CoroutineScope): ChatFeedStore =
        ChatFeedStore(
            scope = scope,
            ownerDispatcher = mainDispatcher,
            parseDispatcher = defaultDispatcher,
            clockMs = clockMs,
        )

    override fun createAttachmentImageStore(
        readConfig: () -> ConnectionConfig,
    ): AttachmentImageStore =
        AttachmentImageStore(
            cacheDir = application.cacheDir,
            ioDispatcher = ioDispatcher,
            clockMs = clockMs,
            downloadToFile = { tabId, attachmentId, target ->
                runCatching {
                    api.downloadAttachmentToFile(readConfig(), tabId, attachmentId, target)
                }
            },
        ) { tabId, attachmentId ->
            runCatching { api.downloadAttachment(readConfig(), tabId, attachmentId) }
        }

    override fun createVmInlineImageStore(
        readConfig: () -> ConnectionConfig,
    ): VmInlineImageStore =
        VmInlineImageStore(
            cacheDir = application.cacheDir,
            ioDispatcher = ioDispatcher,
            clockMs = clockMs,
        ) { tabId, path, ifNoneMatch ->
            runCatching {
                when (
                    val res = api.downloadTabInlineImage(readConfig(), tabId, path, ifNoneMatch)
                ) {
                    is AgentsTermApiClient.InlineImageDownloadResult.Ok ->
                        VmInlineImageFetchResult.Ok(res.bytes, res.mimeType, res.etag)
                    is AgentsTermApiClient.InlineImageDownloadResult.NotModified ->
                        VmInlineImageFetchResult.NotModified(res.etag)
                    AgentsTermApiClient.InlineImageDownloadResult.NotFound,
                    AgentsTermApiClient.InlineImageDownloadResult.UnsupportedMedia ->
                        VmInlineImageFetchResult.NotFound
                }
            }
                .getOrElse { err -> VmInlineImageFetchResult.Error(err.message) }
        }

    override fun createAttachmentController(
        scope: CoroutineScope,
        images: AttachmentImageStore,
        showBanner: (String) -> Unit,
        readConfig: () -> ConnectionConfig,
    ): AttachmentController =
        attachmentControllerFor(
            context = application,
            scope = scope,
            images = images,
            onError = showBanner,
            uploadStream = { tabId, body, mimeType, fileName ->
                runCatching {
                    api.uploadAttachmentStream(
                        config = readConfig(),
                        tabId = tabId,
                        inputStream = body.inputStream,
                        contentLength = body.contentLength,
                        maxBytes = body.maxBytes,
                        mimeType = mimeType,
                        fileName = fileName,
                    )
                }
            },
        ) { tabId, bytes, mimeType, fileName ->
            runCatching { api.uploadAttachment(readConfig(), tabId, bytes, mimeType, fileName) }
        }

    override fun createArtifactController(
        readConfig: () -> ConnectionConfig,
        onArtifactUpdated: (String, HtmlArtifact) -> Unit,
    ): HtmlArtifactController =
        HtmlArtifactController(
            cacheDir = application.cacheDir,
            api = api,
            readConfig = readConfig,
            onArtifactUpdated = onArtifactUpdated,
            debugRecorder = debugRecorder,
        )

    override fun createReminderController(
        repo: AgentsTermRepository,
        scope: CoroutineScope,
    ): ReminderController {
        ReminderChannels.ensureChannels(application)
        return ReminderController(
            repository = repo,
            mirrorStore = ReminderMirrorStore(ReminderMirrorStore.defaultDir(application)),
            alarmScheduler = ReminderAlarmScheduler(application),
            scope = scope,
            ioDispatcher = ioDispatcher,
            clockMs = clockMs,
        )
    }
}
