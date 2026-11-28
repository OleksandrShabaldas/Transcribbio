package com.transcribbio.desktop.processing

import com.transcribbio.desktop.data.LibraryRepository
import com.transcribbio.desktop.sidecar.CorrectRequestDto
import com.transcribbio.desktop.sidecar.MaterialRequestDto
import com.transcribbio.desktop.sidecar.MaterialResponseDto
import com.transcribbio.desktop.sidecar.ProcessRequestDto
import com.transcribbio.desktop.sidecar.ProcessResultDto
import com.transcribbio.desktop.sidecar.SidecarManager
import com.transcribbio.shared.model.Flashcard
import com.transcribbio.shared.model.Lecture
import com.transcribbio.shared.model.LectureStatus
import com.transcribbio.shared.model.StudyMaterial
import com.transcribbio.shared.model.StudyMaterialKind
import com.transcribbio.shared.model.Transcript
import com.transcribbio.shared.model.TranscriptSegment
import com.transcribbio.shared.model.Word
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ProcessingProgress(
    val lectureId: String,
    val status: LectureStatus,
    val fraction: Double,
    val message: String,
)

class ProcessingOrchestrator(
    private val scope: CoroutineScope,
    private val sidecar: SidecarManager,
    private val repo: LibraryRepository,
    private val configProvider: () -> com.transcribbio.desktop.core.AppConfig,
) {
    private val _progress = MutableStateFlow<Map<String, ProcessingProgress>>(emptyMap())
    val progress: StateFlow<Map<String, ProcessingProgress>> = _progress.asStateFlow()

    private val _busyMaterials = MutableStateFlow<Set<String>>(emptySet()) // "lectureId:kind"
    val busyMaterials: StateFlow<Set<String>> = _busyMaterials.asStateFlow()

    // Per-action error messages, keyed "lectureId:kind" (kind "correct" for re-correction),
    // so the UI can tell the user *why* a step did nothing instead of failing silently.
    private val _materialErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val materialErrors: StateFlow<Map<String, String>> = _materialErrors.asStateFlow()

    private fun setError(key: String, msg: String) { _materialErrors.value = _materialErrors.value + (key to msg) }
    private fun clearError(key: String) { _materialErrors.value = _materialErrors.value - key }

    /** Turn a raw sidecar/provider error into an accurate, actionable message. The sidecar
     *  reports the real cause in its `detail` (e.g. "gemini: No Gemini API key configured"
     *  or "gemini: ... API key not valid"), so we distinguish "no key" from "bad key". */
    private fun friendlyLlmError(raw: String?): String {
        val msg = raw?.takeIf { it.isNotBlank() } ?: "Unknown error"
        val lower = msg.lowercase()
        val badKey = listOf("api key not valid", "api_key_invalid", "invalid api key",
            "unauthorized", "401", "permission_denied", "permission denied").any { it in lower }
        val quota = listOf("quota", "429", "rate limit", "resource_exhausted").any { it in lower }
        val noKey = "no gemini api key" in lower ||
            ("gemini: unavailable" in lower && "ollama: unavailable" in lower) ||
            ("no llm provider" in lower && "ollama: unavailable" in lower && "gemini" !in lower)
        return when {
            badKey -> "Gemini rejected the API key. Re-copy the whole key from Google AI Studio " +
                "into Settings ▸ AI (it applies automatically) and try again."
            quota -> "Gemini's free-tier quota is used up for now. Wait a bit and retry, or " +
                "download the offline model in Settings."
            noKey -> "No AI provider is set up yet. Paste your Gemini API key in Settings ▸ AI " +
                "(it applies automatically now) — or download the offline model to work without internet."
            else -> "AI generation failed — $msg"
        }
    }

    private fun setProgress(p: ProcessingProgress) {
        _progress.value = _progress.value + (p.lectureId to p)
    }

    private fun clearProgress(id: String) {
        _progress.value = _progress.value - id
    }

    private fun stageToStatus(stage: String): LectureStatus = when {
        stage.startsWith("preprocess") -> LectureStatus.PREPROCESSING
        stage.startsWith("transcribe") -> LectureStatus.TRANSCRIBING
        stage.startsWith("correct") -> LectureStatus.CORRECTING
        stage.startsWith("materials") -> LectureStatus.GENERATING
        stage == "done" -> LectureStatus.DONE
        else -> LectureStatus.QUEUED
    }

    // ── Transcription queue ──
    // Lectures are transcribed strictly one at a time, in the order they were requested.
    private val queueLock = Any()
    private val waiting = ArrayDeque<String>()
    private val _queue = MutableStateFlow<List<String>>(emptyList())
    /** Ids waiting for their turn (not including the one running), in order. */
    val queue: StateFlow<List<String>> = _queue.asStateFlow()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var runningId: String? = null
    @Volatile private var runningJobId: String? = null
    @Volatile private var stopRequested = false
    private var worker: Job? = null

    /** Is this lecture queued or being processed right now? */
    fun isActive(lectureId: String): Boolean =
        synchronized(queueLock) { lectureId == runningId || lectureId in waiting }

    /** Add a lecture to the end of the queue. Ignored if it's already queued or running. */
    fun enqueue(lectureId: String) {
        val lecture = repo.get(lectureId) ?: return
        if (isActive(lectureId)) return
        // Save the status first so the worker's own status updates can never be overwritten by it.
        repo.save(lecture.copy(status = LectureStatus.QUEUED, errorMessage = null))
        synchronized(queueLock) {
            if (lectureId == runningId || lectureId in waiting) return
            waiting.addLast(lectureId)
            publishQueue()
        }
        refreshQueuedProgress()
        ensureWorker()
        wake.trySend(Unit)
    }

    /** Stop a running transcription, or take a waiting lecture out of the queue. */
    suspend fun cancel(lectureId: String) {
        var wasRunning = false
        synchronized(queueLock) {
            if (lectureId == runningId) {
                wasRunning = true
                stopRequested = true
            } else if (waiting.remove(lectureId)) {
                publishQueue()
            } else return
        }
        if (wasRunning) {
            // The job notices at its next progress tick; show feedback immediately.
            setProgress(ProcessingProgress(lectureId, LectureStatus.TRANSCRIBING, 0.0, "Stopping…"))
            runningJobId?.let { id -> runCatching { sidecar.client?.cancelJob(id) } }
        } else {
            resetToIdle(lectureId)
            clearProgress(lectureId)
            refreshQueuedProgress()
        }
    }

    private fun publishQueue() { _queue.value = waiting.toList() }

    private fun refreshQueuedProgress() {
        val snapshot = synchronized(queueLock) { waiting.toList() }
        snapshot.forEachIndexed { i, id ->
            setProgress(ProcessingProgress(id, LectureStatus.QUEUED, 0.0,
                if (i == 0) "Next in line" else "Waiting · ${i + 1} in line"))
        }
    }

    private fun resetToIdle(lectureId: String) {
        repo.get(lectureId)?.let {
            repo.save(it.copy(
                status = if (it.transcript != null) LectureStatus.DONE else LectureStatus.RECORDED,
                errorMessage = null,
            ))
        }
    }

    private fun ensureWorker() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            while (true) {
                val next = synchronized(queueLock) {
                    waiting.removeFirstOrNull()?.also {
                        runningId = it; stopRequested = false; runningJobId = null; publishQueue()
                    }
                }
                if (next == null) { wake.receive(); continue }
                refreshQueuedProgress()
                try {
                    // The engine may still be starting; wait for it (the user can Stop meanwhile).
                    while (sidecar.client == null && !stopRequested) {
                        setProgress(ProcessingProgress(next, LectureStatus.QUEUED, 0.0, "Waiting for the engine to start"))
                        delay(1000)
                    }
                    if (stopRequested) { resetToIdle(next); clearProgress(next) } else process(next)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failLecture(next, e.message ?: "Processing failed"); clearProgress(next)
                } finally {
                    synchronized(queueLock) { runningId = null; runningJobId = null; stopRequested = false }
                }
            }
        }
    }

    /** Run the full pipeline (transcribe + correct + auto-materials) for one lecture. */
    private suspend fun process(lectureId: String) {
        val client = sidecar.client ?: run {
            failLecture(lectureId, "Engine is not ready")
            return
        }
        val lecture = repo.get(lectureId) ?: return
        val config = configProvider()

        val req = ProcessRequestDto(
            path = repo.audioPath(lecture).toAbsolutePath().toString(),
            language = lecture.language,
            materials = config.autoGenerateMaterials,
            correct = config.autoCorrect,
        )

        try {
            val jobId = client.submitJob(req).jobId
            runningJobId = jobId
            // A Stop pressed while we were submitting.
            if (stopRequested) runCatching { client.cancelJob(jobId) }
            while (true) {
                val st = client.jobStatus(jobId)
                val status = stageToStatus(st.stage)
                if (!stopRequested) setProgress(ProcessingProgress(lectureId, status, st.fraction, st.message))
                if (repo.get(lectureId)?.status != status && st.state == "running") {
                    repo.get(lectureId)?.let { repo.save(it.copy(status = status)) }
                }
                when (st.state) {
                    "cancelled" -> {
                        resetToIdle(lectureId)
                        clearProgress(lectureId)
                        return
                    }
                    "done" -> {
                        applyResult(lectureId, st.result!!)
                        clearProgress(lectureId)
                        return
                    }
                    "error" -> {
                        failLecture(lectureId, st.error ?: "Processing failed")
                        clearProgress(lectureId)
                        return
                    }
                }
                delay(500)
            }
        } catch (e: Exception) {
            failLecture(lectureId, e.message ?: "Processing failed")
            clearProgress(lectureId)
        }
    }

    private fun applyResult(lectureId: String, result: ProcessResultDto) {
        val lecture = repo.get(lectureId) ?: return
        val transcript = toTranscript(result, lecture.language)
        val materials = result.materials.mapNotNull { (k, v) ->
            runCatching { StudyMaterialKind.fromApi(k) }.getOrNull()?.let { it to toMaterial(it, v) }
        }.toMap()
        repo.save(
            lecture.copy(
                status = LectureStatus.DONE,
                transcript = transcript,
                durationS = transcript.durationS.takeIf { it > 0 } ?: lecture.durationS,
                language = transcript.language.ifBlank { lecture.language },
                materials = lecture.materials + materials,
                errorMessage = null,
            )
        )
    }

    private fun failLecture(lectureId: String, message: String) {
        repo.get(lectureId)?.let {
            repo.save(it.copy(status = LectureStatus.ERROR, errorMessage = message))
        }
    }

    /** Generate a single study material on demand (lazy tabs). */
    suspend fun generateMaterial(lectureId: String, kind: StudyMaterialKind) {
        val key = "$lectureId:${kind.api}"
        val client = sidecar.client ?: run {
            setError(key, "The engine isn't ready yet — give it a moment to start (see Settings › Engine), then try again.")
            return
        }
        val lecture = repo.get(lectureId) ?: return
        val text = lecture.transcript?.bestText ?: run {
            setError(key, "Transcribe this lecture first, then generate study materials.")
            return
        }
        clearError(key)
        _busyMaterials.value = _busyMaterials.value + key
        try {
            val resp = client.material(MaterialRequestDto(kind.api, text, lecture.language))
            val updated = repo.get(lectureId) ?: lecture
            repo.save(updated.copy(materials = updated.materials + (kind to toMaterial(kind, resp))))
            clearError(key)
        } catch (e: Exception) {
            setError(key, friendlyLlmError(e.message))
        } finally {
            _busyMaterials.value = _busyMaterials.value - key
        }
    }

    /** Re-run the LLM correction pass over the raw transcript. */
    suspend fun reCorrect(lectureId: String) {
        val key = "$lectureId:correct"
        val client = sidecar.client ?: run {
            setError(key, "The engine isn't ready yet — give it a moment to start (see Settings › Engine), then try again.")
            return
        }
        val lecture = repo.get(lectureId) ?: return
        val t = lecture.transcript ?: return
        clearError(key)
        _busyMaterials.value = _busyMaterials.value + key
        try {
            val resp = client.correct(CorrectRequestDto(t.rawText, lecture.language))
            val updated = repo.get(lectureId) ?: lecture
            val nt = (updated.transcript ?: t).copy(cleanText = resp.text, correctionProvider = resp.provider)
            repo.save(updated.copy(transcript = nt))
            clearError(key)
        } catch (e: Exception) {
            setError(key, friendlyLlmError(e.message))
        } finally {
            _busyMaterials.value = _busyMaterials.value - key
        }
    }

    // ── DTO → model mapping ──
    private fun toTranscript(result: ProcessResultDto, fallbackLang: String): Transcript {
        val tr = result.transcription
        return Transcript(
            language = tr.language.ifBlank { fallbackLang },
            languageProbability = tr.languageProbability,
            durationS = tr.durationS,
            device = tr.device,
            computeType = tr.computeType,
            snrDb = tr.snrDb,
            denoised = tr.denoised,
            rawText = tr.text,
            cleanText = result.correctedText,
            correctionProvider = result.correctionProvider,
            segments = tr.segments.map { s ->
                TranscriptSegment(
                    id = s.id, start = s.start, end = s.end, text = s.text,
                    lowConfidence = s.lowConfidence,
                    words = s.words.map { Word(it.start, it.end, it.word, it.probability) },
                )
            },
        )
    }

    private fun toMaterial(kind: StudyMaterialKind, dto: MaterialResponseDto): StudyMaterial =
        StudyMaterial(
            kind = kind,
            provider = dto.provider,
            markdown = dto.markdown,
            flashcards = dto.flashcards?.map { Flashcard(it.question, it.answer) },
            generatedAtMillis = System.currentTimeMillis(),
        )
}
