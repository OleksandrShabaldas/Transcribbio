package com.transcribbio.desktop.drive

import com.transcribbio.desktop.core.AppConfig
import com.transcribbio.desktop.data.LibraryRepository
import com.transcribbio.shared.drive.DriveApi
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Path

sealed interface DriveState {
    /** No OAuth client file loaded yet (one-time Google Cloud setup not done). */
    data object NotSetUp : DriveState
    /** Client loaded, but not signed in. */
    data object NotConnected : DriveState
    data object Connecting : DriveState
    data class Connected(
        val account: String,
        val lastCheckMillis: Long = 0,
        val checking: Boolean = false,
        val pickedUp: Int = 0,
        val lastError: String? = null,
    ) : DriveState
    data class Failed(val message: String) : DriveState
}

/** A recording sitting in the Drive mailbox that this PC is fetching (or about to). */
data class IncomingFile(
    val fileId: String,
    val title: String,
    val sizeBytes: Long,
    val downloadedBytes: Long = 0,
    val downloading: Boolean = false,
    val error: String? = null,
) {
    val fraction: Float get() = if (sizeBytes > 0) (downloadedBytes.toFloat() / sizeBytes).coerceIn(0f, 1f) else 0f
}

/**
 * The desktop end of the cloud relay: every minute, looks in the app's hidden Google Drive
 * folder for recordings the phone dropped there, imports each into the library (which starts
 * transcription like a Wi-Fi upload would), then deletes it from Drive.
 */
class DriveInbox(
    private val scope: CoroutineScope,
    private val dataDir: Path,
    private val repo: LibraryRepository,
    private val configProvider: () -> AppConfig,
    /** Atomically update the stored config (Drive credentials are owned by this class). */
    private val updateConfig: ((AppConfig) -> AppConfig) -> Unit,
    private val onImported: (String) -> Unit,
    /** Overridable endpoints (tests); Google's by default. */
    driveApiBase: String = "https://www.googleapis.com/drive/v3",
    tokenUrl: String = "https://oauth2.googleapis.com/token",
) {
    private val http = HttpClient(CIO) {
        install(HttpTimeout) {
            requestTimeoutMillis = 60 * 60 * 1000 // big recordings on slow links
            connectTimeoutMillis = 20_000
            socketTimeoutMillis = 120_000
        }
    }
    private val auth = GoogleDesktopAuth(http, tokenUrl = tokenUrl)
    private val drive = DriveApi(http, apiBase = driveApiBase)
    private val mutex = Mutex()
    private var loop: Job? = null

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<DriveState> = _state.asStateFlow()

    /** Recordings waiting in Drive / being downloaded right now, so the UI can show progress. */
    private val _incoming = MutableStateFlow<List<IncomingFile>>(emptyList())
    val incoming: StateFlow<List<IncomingFile>> = _incoming.asStateFlow()

    private fun updateIncoming(fileId: String, transform: (IncomingFile) -> IncomingFile) {
        _incoming.value = _incoming.value.map { if (it.fileId == fileId) transform(it) else it }
    }

    /** Drive files already imported but not yet deleted (delete failed) — never import twice. */
    private val importedFile = dataDir.resolve("drive-imported.txt").toFile()
    private val imported: MutableSet<String> =
        runCatching { importedFile.readLines().filter { it.isNotBlank() }.toMutableSet() }.getOrDefault(mutableSetOf())

    private fun client(cfg: AppConfig = configProvider()) =
        if (cfg.driveClientId.isNotBlank() && cfg.driveClientSecret.isNotBlank())
            DesktopClient(cfg.driveClientId, cfg.driveClientSecret) else null

    private fun initialState(): DriveState {
        val cfg = configProvider()
        return when {
            client(cfg) == null -> DriveState.NotSetUp
            cfg.driveRefreshToken.isBlank() -> DriveState.NotConnected
            else -> DriveState.Connected(cfg.driveAccount.ifBlank { "your Google account" })
        }
    }

    fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch {
            delay(5_000) // let the app finish starting
            while (isActive) {
                if (configProvider().driveRefreshToken.isNotBlank()) check()
                delay(20_000)
            }
        }
    }

    /** Store the Cloud Console "Desktop app" client file. */
    fun loadClientFile(file: File): Result<Unit> = runCatching {
        val c = GoogleDesktopAuth.parseClientFile(file.readText())
        updateConfig { it.copy(driveClientId = c.clientId, driveClientSecret = c.clientSecret,
            driveRefreshToken = "", driveAccount = "") }
        _state.value = DriveState.NotConnected
    }

    fun connect(openBrowser: (String) -> Unit) {
        val c = client() ?: return
        scope.launch {
            _state.value = DriveState.Connecting
            try {
                val refresh = auth.signIn(c, openBrowser)
                val email = drive.accountEmail(auth.accessToken(c, refresh)) ?: "your Google account"
                updateConfig { it.copy(driveRefreshToken = refresh, driveAccount = email) }
                _state.value = DriveState.Connected(email)
                check()
            } catch (e: Exception) {
                _state.value = DriveState.Failed(e.message ?: "Couldn't connect")
            }
        }
    }

    fun disconnect() {
        val refresh = configProvider().driveRefreshToken
        scope.launch {
            if (refresh.isNotBlank()) auth.revoke(refresh)
            updateConfig { it.copy(driveRefreshToken = "", driveAccount = "") }
            _state.value = if (client() == null) DriveState.NotSetUp else DriveState.NotConnected
        }
    }

    fun checkNow() { scope.launch { check() } }

    /** One pass over the mailbox (exposed for tests). */
    internal suspend fun checkOnce() = check()

    /** Pick up everything waiting in the Drive mailbox. */
    private suspend fun check() = mutex.withLock {
        val cfg = configProvider()
        val c = client(cfg) ?: return@withLock
        if (cfg.driveRefreshToken.isBlank()) return@withLock
        val account = cfg.driveAccount.ifBlank { "your Google account" }
        val prev = _state.value as? DriveState.Connected
        _state.value = (prev ?: DriveState.Connected(account)).copy(checking = true)
        var picked = prev?.pickedUp ?: 0
        try {
            val token = auth.accessToken(c, cfg.driveRefreshToken)
            val items = drive.list(token)
            // Show everything that's waiting immediately, before any download starts.
            _incoming.value = items.filter { it.fileId !in imported }
                .map { IncomingFile(it.fileId, it.meta.title, it.size) }
            for (item in items) {
                if (item.fileId !in imported) {
                    val ext = item.meta.fileExt.filter { it.isLetterOrDigit() }.ifBlank { "m4a" }
                    val tmp = dataDir.resolve("updates").resolve("drive-${item.fileId}.$ext").toFile()
                    tmp.parentFile.mkdirs()
                    updateIncoming(item.fileId) { it.copy(downloading = true, downloadedBytes = 0, error = null) }
                    try {
                        var got = 0L
                        var lastPublish = 0L
                        FileOutputStream(tmp).use { out ->
                            drive.download(token, item.fileId) { buf, n ->
                                out.write(buf, 0, n)
                                got += n
                                val now = System.currentTimeMillis()
                                if (now - lastPublish > 200) {
                                    lastPublish = now
                                    updateIncoming(item.fileId) { it.copy(downloadedBytes = got) }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        updateIncoming(item.fileId) { it.copy(downloading = false, error = e.message ?: "Download failed") }
                        throw e
                    }
                    val lecture = tmp.inputStream().use {
                        repo.saveUpload(it, "audio.$ext", item.meta.title, item.meta.language,
                            "${item.meta.source} (via Google Drive)", item.meta.recordedAtMillis, item.meta.recId)
                    }
                    tmp.delete()
                    imported += item.fileId
                    persistImported()
                    picked++
                    _incoming.value = _incoming.value.filterNot { it.fileId == item.fileId }
                    onImported(lecture.id)
                }
                _incoming.value = _incoming.value.filterNot { it.fileId == item.fileId }
                drive.delete(token, item.fileId) // only after the recording is safely in the library
                imported -= item.fileId
                persistImported()
            }
            // Renames made on the phone after the lecture reached this PC.
            for (note in drive.listRenames(token)) {
                repo.findBySourceRecording(note.recId)?.let { repo.rename(it.id, note.title) }
                drive.delete(token, note.fileId)
            }
            _incoming.value = emptyList()
            _state.value = DriveState.Connected(account, System.currentTimeMillis(), false, picked, null)
        } catch (e: AuthException) {
            if (e.revoked) updateConfig { it.copy(driveRefreshToken = "") }
            _state.value = if (e.revoked) DriveState.Failed(e.message ?: "Reconnect Google Drive")
            else DriveState.Connected(account, System.currentTimeMillis(), false, picked, e.message)
        } catch (e: Exception) {
            _state.value = DriveState.Connected(account, System.currentTimeMillis(), false, picked,
                e.message ?: "Couldn't reach Google Drive")
        }
    }

    private fun persistImported() {
        runCatching { importedFile.writeText(imported.joinToString("\n")) }
    }
}
