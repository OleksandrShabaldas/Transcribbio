package com.transcribbio.desktop.ui

import com.transcribbio.desktop.audio.AudioRecorder
import com.transcribbio.desktop.core.AppConfig
import com.transcribbio.desktop.core.AppEnvironment
import com.transcribbio.desktop.core.ConfigStore
import com.transcribbio.desktop.data.LibraryRepository
import com.transcribbio.desktop.drive.DriveInbox
import com.transcribbio.desktop.processing.ProcessingOrchestrator
import com.transcribbio.desktop.sidecar.LlmModelsDto
import com.transcribbio.desktop.sidecar.LlmTestResponseDto
import com.transcribbio.desktop.sidecar.SidecarManager
import com.transcribbio.desktop.sidecar.SidecarState
import com.transcribbio.desktop.sync.SyncServer
import com.transcribbio.desktop.update.DesktopUpdater
import java.util.UUID
import com.transcribbio.shared.model.Lecture
import com.transcribbio.shared.model.LectureStatus
import com.transcribbio.shared.model.StudyMaterialKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers.IO
import java.nio.file.Path
import java.nio.file.Paths
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

sealed interface Screen {
    data object Library : Screen
    data class Detail(val lectureId: String) : Screen
    data object Settings : Screen
}

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** State of the "Test models" check in Settings ▸ AI. */
sealed interface LlmTestUi {
    data object Idle : LlmTestUi
    data object Testing : LlmTestUi
    data class Done(val result: LlmTestResponseDto) : LlmTestUi
    data class Failed(val message: String) : LlmTestUi
}

private const val APP_VERSION = "1.0.11"

class AppState {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val env: AppEnvironment
    private val configStore: ConfigStore
    val repo: LibraryRepository
    val sidecar = SidecarManager(scope)
    val orchestrator: ProcessingOrchestrator
    val recorder = AudioRecorder()
    val syncServer: SyncServer
    val driveInbox: DriveInbox
    val updater: DesktopUpdater
    val appVersion: String = APP_VERSION

    private val _config: MutableStateFlow<AppConfig>
    val config: StateFlow<AppConfig>

    private val _screen = MutableStateFlow<Screen>(Screen.Library)
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    val themeMode = MutableStateFlow(ThemeMode.SYSTEM)

    // AI model chain: models the user's key can use, and the last "Test models" result.
    private val _llmModels = MutableStateFlow<LlmModelsDto?>(null)
    val llmModels: StateFlow<LlmModelsDto?> = _llmModels.asStateFlow()
    private val _llmTest = MutableStateFlow<LlmTestUi>(LlmTestUi.Idle)
    val llmTest: StateFlow<LlmTestUi> = _llmTest.asStateFlow()

    private val _offlineProvisionMsg = MutableStateFlow<String?>(null)
    val offlineProvisionMsg: StateFlow<String?> = _offlineProvisionMsg.asStateFlow()

    // In-progress recording bookkeeping
    private var recordingLecture: Lecture? = null
    private var recordingAudioPath: Path? = null

    init {
        env = AppEnvironment(AppEnvironment.defaultDataDir())
        env.migrateFromLegacy() // must run BEFORE ensureDirs (which would pre-create empty dst dirs)
        env.ensureDirs()
        configStore = ConfigStore(env)
        var loaded = configStore.load().copy(dataDir = env.dataDir.toString())
        // Schema 2: AI steps became on-demand. Existing installs had summary+notes auto-generated;
        // the user asked for transcript-only, so reset those once (they can opt back in).
        if (loaded.configSchema < 2) {
            loaded = loaded.copy(autoCorrect = false, autoGenerateMaterials = emptyList(), configSchema = 2)
            runCatching { configStore.save(loaded) }
        }
        _config = MutableStateFlow(loaded)
        config = _config.asStateFlow()
        repo = LibraryRepository(env)
        orchestrator = ProcessingOrchestrator(scope, sidecar, repo) { _config.value }

        // Ensure a stable sync identity + pairing token (generated once, persisted).
        var cfg = _config.value
        if (cfg.desktopDeviceId.isBlank() || cfg.syncToken.isBlank() || cfg.desktopName.isBlank()) {
            cfg = cfg.copy(
                desktopDeviceId = cfg.desktopDeviceId.ifBlank { UUID.randomUUID().toString().substring(0, 8) },
                syncToken = cfg.syncToken.ifBlank { UUID.randomUUID().toString().replace("-", "") },
                desktopName = cfg.desktopName.ifBlank { defaultDesktopName() },
            )
            _config.value = cfg
            configStore.save(cfg)
        }
        syncServer = SyncServer(repo, { _config.value }, APP_VERSION) { id -> maybeProcess(id) }
        driveInbox = DriveInbox(scope, env.dataDir, repo, { _config.value }, ::updateConfig,
            onImported = { id -> maybeProcess(id) })
        updater = DesktopUpdater(APP_VERSION, env.dataDir.toFile(), scope, beforeExit = { shutdown() })

        repo.loadAll()
        // Anything still marked "in progress" was interrupted by the app closing: make it
        // transcribable again instead of leaving a lecture stuck with no button.
        repo.lectures.value.filter {
            it.status in setOf(LectureStatus.QUEUED, LectureStatus.PREPROCESSING, LectureStatus.TRANSCRIBING,
                LectureStatus.CORRECTING, LectureStatus.GENERATING, LectureStatus.UPLOADING)
        }.forEach {
            repo.save(it.copy(status = if (it.transcript != null) LectureStatus.DONE else LectureStatus.RECORDED))
        }
        scope.launch { sidecar.start(_config.value) }
        if (cfg.syncEnabled) syncServer.start()
        driveInbox.start()
        updater.checkOnLaunch()
    }

    private fun defaultDesktopName(): String =
        System.getenv("COMPUTERNAME") ?: System.getProperty("user.name")?.let { "$it's PC" } ?: "Transcribbio Desktop"

    // ── Navigation ──
    fun navigate(screen: Screen) { _screen.value = screen }
    fun back() { _screen.value = Screen.Library }

    // ── Recording ──
    fun micAvailable() = recorder.isMicAvailable()

    fun startRecording(title: String) {
        val name = title.ifBlank { defaultTitle() }
        val (lecture, audioPath) = repo.createForRecording(name, _config.value.language)
        recordingLecture = lecture
        recordingAudioPath = audioPath
        recorder.start(audioPath)
    }

    fun cancelRecording() {
        recorder.stop()
        recordingLecture?.let { repo.delete(it.id) }
        recordingLecture = null
        recordingAudioPath = null
    }

    fun stopRecordingAndProcess() {
        val duration = recorder.stop()
        val lecture = recordingLecture ?: return
        val saved = lecture.copy(durationS = duration, status = LectureStatus.RECORDED)
        repo.save(saved)
        recordingLecture = null
        recordingAudioPath = null
        maybeProcess(saved.id)
    }

    // ── Import ──
    fun importAudio(path: Path) {
        val title = path.fileName.toString().substringBeforeLast('.')
        val lecture = repo.importAudio(path, title.ifBlank { defaultTitle() }, _config.value.language)
        maybeProcess(lecture.id)
    }

    // ── Processing ──
    /** Add a lecture to the transcription queue (one at a time, in order). */
    fun processLecture(id: String) = orchestrator.enqueue(id)

    /** Stop the running transcription, or remove a lecture from the queue. */
    fun stopProcessing(id: String) { scope.launch { orchestrator.cancel(id) } }

    private fun maybeProcess(id: String) = orchestrator.enqueue(id)

    fun generateMaterial(id: String, kind: StudyMaterialKind) =
        scope.launch { orchestrator.generateMaterial(id, kind) }

    fun reCorrect(id: String) = scope.launch { orchestrator.reCorrect(id) }

    /** Run the AI steps the user picked, in order: correction first (so study materials are
     *  built from the corrected text), then each material one after another (gentle on quotas). */
    fun generateSelected(id: String, correct: Boolean, kinds: List<StudyMaterialKind>) = scope.launch {
        val keys = (if (correct) listOf("$id:correct") else emptyList()) + kinds.map { "$id:${it.api}" }
        _aiQueued.value = _aiQueued.value + keys
        try {
            if (correct) {
                _aiQueued.value = _aiQueued.value - "$id:correct"
                orchestrator.reCorrect(id)
            }
            for (kind in kinds) {
                _aiQueued.value = _aiQueued.value - "$id:${kind.api}"
                orchestrator.generateMaterial(id, kind)
            }
        } finally {
            _aiQueued.value = _aiQueued.value - keys.toSet()
        }
    }

    /** AI steps picked in "Generate with AI" that are waiting for an earlier step to finish. */
    private val _aiQueued = MutableStateFlow<Set<String>>(emptySet())
    val aiQueued: StateFlow<Set<String>> = _aiQueued.asStateFlow()

    // ── Groups ──
    // These rewrite lecture.json files (transcripts with word timings can be megabytes):
    // do it off the UI thread so clicks never hitch.
    fun setLectureGroup(id: String, group: String?) { scope.launch(IO) { repo.setGroup(id, group) } }
    fun renameGroup(from: String, to: String) { scope.launch(IO) { repo.renameGroup(from, to) } }
    fun removeGroup(name: String) { scope.launch(IO) { repo.renameGroup(name, null) } }

    fun deleteLecture(id: String) {
        repo.delete(id)
        if (_screen.value == Screen.Detail(id)) back()
    }

    fun renameLecture(id: String, title: String) { scope.launch(IO) { repo.rename(id, title) } }

    // ── Settings ──
    fun saveSettings(draft: AppConfig) {
        // Drive credentials are owned by DriveInbox; a (possibly stale) settings draft must never
        // overwrite them — otherwise pressing Save could silently sign the relay out.
        lateinit var old: AppConfig
        updateConfig { cur ->
            old = cur
            draft.copy(
                driveClientId = cur.driveClientId, driveClientSecret = cur.driveClientSecret,
                driveRefreshToken = cur.driveRefreshToken, driveAccount = cur.driveAccount,
            )
        }
        val newConfig = _config.value
        val needsRestart = old.geminiApiKey != newConfig.geminiApiKey ||
            old.geminiModels != newConfig.geminiModels ||
            old.llmTimeoutS != newConfig.llmTimeoutS ||
            old.ollamaModel != newConfig.ollamaModel ||
            old.llmPolicy != newConfig.llmPolicy ||
            old.language != newConfig.language ||
            old.whisperModel != newConfig.whisperModel ||
            old.device != newConfig.device
        if (needsRestart) scope.launch { sidecar.restart(newConfig) }
    }

    private fun updateConfig(transform: (AppConfig) -> AppConfig) {
        synchronized(this) {
            val c = transform(_config.value)
            _config.value = c
            configStore.save(c)
        }
    }

    fun retrySidecar() = scope.launch { sidecar.restart(_config.value) }

    fun refreshLlmModels() = scope.launch {
        val c = sidecar.client ?: return@launch
        _llmModels.value = runCatching { c.llmModels() }.getOrElse { LlmModelsDto(error = it.message) }
    }

    /** Ping each selected model with a tiny request so the user can see which work right now. */
    fun testLlmModels(models: List<String>) = scope.launch {
        val c = sidecar.client ?: run {
            _llmTest.value = LlmTestUi.Failed("The engine is still starting — try again in a few seconds.")
            return@launch
        }
        _llmTest.value = LlmTestUi.Testing
        _llmTest.value = runCatching { LlmTestUi.Done(c.llmTest(models.filter { it.isNotBlank() })) }
            .getOrElse { LlmTestUi.Failed(it.message ?: "Test failed") }
    }

    fun provisionOfflineModel() = scope.launch {
        _offlineProvisionMsg.value = "Starting…"
        val res = sidecar.provisionOfflineModel(_config.value) { p ->
            _offlineProvisionMsg.value = p.message
        }
        _offlineProvisionMsg.value = if (res.isSuccess) "Offline model ready." else "Failed: ${res.exceptionOrNull()?.message}"
    }

    fun markFirstRunComplete() {
        if (!_config.value.firstRunComplete) saveSettings(_config.value.copy(firstRunComplete = true))
    }

    /** Fast cleanup on exit: kill the engine first (it holds the GPU and files in the install
     *  dir), then the rest. Each step is guarded so one slow/failed step can't block the others. */
    fun shutdown() {
        runCatching { sidecar.stop() }
        runCatching { recorder.stop() }
        runCatching { syncServer.stop() }
        scope.cancel()
    }

    private fun defaultTitle(): String =
        "Lecture " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm"))
}
