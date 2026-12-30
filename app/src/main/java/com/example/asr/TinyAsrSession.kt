package com.example.asr

import android.content.Context
import android.os.SystemClock
import dev.tinyasr.app.TinyAsr
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** Streaming tinyasr session; native model, language detector, and session stay on one owner thread. */
class TinyAsrSession(
    context: Context,
    modelFile: File,
    vadFile: File,
    private val model: AsrModelConfig,
    private val nativeLanguageCodes: List<String> = model.spokenCodes,
    private val preferredNativeLanguage: String? = null,
    private val languageHint: String?,
    private val lines: SpeechLines,
    private val guardFirstRecognition: (() -> Unit) -> Unit
) : RecognizerSession {
    private val appContext = context.applicationContext ?: context
    private val modelPath = modelFile.absolutePath
    private val vadPath = vadFile.absolutePath
    private val engineThread = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tinyasr-session").apply { isDaemon = true }
    }

    private var models = 0L
    private var languageId = 0L
    private var session = 0L
    private var hasRecognized = false
    private var chunkSize = 0
    private val chunk = FloatArray(CHUNK_SAMPLES)
    private var lastDraftIsSpeaking = false

    init {
        try {
            onEngine {
                models = TinyAsr.load(modelPath, vadPath)
                check(models != 0L) { "TinyASR could not load the selected model" }
                val loadedLanguages = (0 until TinyAsr.nativeLangCount(models))
                    .mapNotNull { TinyAsr.nativeLang(models, it) }
                    .toSet()
                check(nativeLanguageCodes.all { it in loadedLanguages }) { "TinyASR model language list does not match its catalog entry" }
                if (languagesForSession().size > 1) {
                    languageId = TinyAsr.nativeLidLoadAsset(appContext.assets)
                    check(languageId != 0L) { "TinyASR language detector is unavailable" }
                    check(TinyAsr.nativeLidSetVad(languageId, vadPath)) { "TinyASR language detector could not load its VAD model" }
                }
                openSession()
            }
        } catch (error: Throwable) {
            try {
                onEngine { releaseNative() }
            } finally {
                engineThread.shutdownNow()
            }
            throw error
        }
    }

    override fun onCaptureStart() {
        chunkSize = 0
        hasRecognized = false
        lastDraftIsSpeaking = false
        if (session == 0L) onEngine { openSession() }
    }

    override fun feed(samples: FloatArray) {
        var offset = 0
        while (offset < samples.size) {
            val count = minOf(CHUNK_SAMPLES - chunkSize, samples.size - offset)
            System.arraycopy(samples, offset, chunk, chunkSize, count)
            chunkSize += count
            offset += count
            if (chunkSize == CHUNK_SAMPLES) {
                chunkSize = 0
                val now = SystemClock.elapsedRealtime()
                onEngine { push(chunk, CHUNK_SAMPLES, now) }
            }
        }
    }

    private fun push(samples: FloatArray, count: Int, now: Long) {
        if (session == 0L) return
        val recognize = { TinyAsr.nativeSessionPush(session, samples, count) }
        val events = if (hasRecognized) recognize() else {
            var result: String? = null
            guardFirstRecognition { result = recognize() }
            hasRecognized = true
            result
        }
        lastDraftIsSpeaking = dispatch(events, now, lastDraftIsSpeaking)
        lines.endAfterPause(now, isSpeaking = lastDraftIsSpeaking)
    }

    override fun finish() {
        val now = SystemClock.elapsedRealtime()
        onEngine {
            if (session == 0L) return@onEngine
            try {
                if (chunkSize > 0) push(chunk, chunkSize, now)
                dispatch(TinyAsr.nativeSessionFinish(session), now, lastDraftIsSpeaking)
                lines.finishDraft(null, now)
            } finally {
                chunkSize = 0
                val finished = session
                session = 0L
                if (finished != 0L) TinyAsr.nativeSessionFree(finished)
                lines.endWaitingSentence()
            }
        }
    }

    override fun release() {
        try {
            onEngine { releaseNative() }
        } finally {
            engineThread.shutdown()
        }
    }

    private fun openSession() {
        session = TinyAsr.nativeSessionNew(models, languagesForSession().joinToString(","), languageId, 0)
        check(session != 0L) { "TinyASR could not start recognition" }
    }

    private fun languagesForSession(): List<String> = tinyAsrLanguagesForSession(
        nativeLanguageCodes,
        model.spokenCodes,
        preferredNativeLanguage,
        languageHint
    )

    private fun releaseNative() {
        if (session != 0L) TinyAsr.nativeSessionFree(session)
        session = 0L
        if (languageId != 0L) TinyAsr.nativeLidFree(languageId)
        languageId = 0L
        if (models != 0L) TinyAsr.nativeFree(models)
        models = 0L
    }

    private fun dispatch(json: String?, now: Long, wasSpeaking: Boolean): Boolean {
        if (json.isNullOrBlank() || json == "[]") return wasSpeaking
        var isSpeaking = wasSpeaking
        val events = JSONArray(json)
        for (index in 0 until events.length()) {
            val event = events.optJSONObject(index) ?: continue
            when (event.optString("type")) {
                "commit" -> {
                    val text = TinyAsrTranscript.joinWords(event.optJSONArray("words"))
                    if (text.isNotBlank()) {
                        lines.finishPiece(lines.clean(text), now)
                        lines.startNextPiece()
                    }
                    isSpeaking = false
                }
                "partial" -> {
                    val text = TinyAsrTranscript.partialText(event)
                    val clean = lines.withoutNoise(lines.clean(text))
                    lines.showDraft(clean, now)
                    isSpeaking = clean.isNotBlank()
                }
                "eou" -> {
                    lines.endAfterPause(now, isSpeaking = false)
                    isSpeaking = false
                }
            }
        }
        return isSpeaking
    }

    private fun <T> onEngine(block: () -> T): T {
        try {
            return engineThread.submit(Callable(block)).get()
        } catch (error: ExecutionException) {
            when (val cause = error.cause) {
                is RuntimeException -> throw cause
                is Error -> throw cause
                else -> throw IllegalStateException("TinyASR engine call failed", cause)
            }
        }
    }
}

internal fun tinyAsrLanguagesForSession(
    nativeLanguageCodes: List<String>,
    supportedLanguageCodes: List<String>,
    preferredNativeLanguage: String?,
    languageHint: String?
): List<String> {
    val supported = supportedLanguageCodes.toSet()
    val candidates = nativeLanguageCodes
        .mapNotNull { nativeCode ->
            tinyAsrLanguageCode(nativeCode, supported)?.let { translationCode -> translationCode to nativeCode }
        }
        .groupBy({ it.first }, { it.second })
        .map { (translationCode, variants) ->
            if (translationCode == "zh" && variants.size > 1) {
                preferredNativeLanguage?.takeIf { it in variants } ?: variants.first()
            } else {
                variants.first()
            }
        }
    val hinted = languageHint?.let { tinyAsrLanguageCode(it, supported) }
    return hinted?.let { code -> candidates.firstOrNull { tinyAsrLanguageCode(it, supported) == code } }
        ?.let(::listOf)
        ?: candidates
}

internal object TinyAsrTranscript {
    fun partialText(event: JSONObject): String {
        val open = joinWords(event.optJSONArray("open"))
        val tailArray = event.optJSONArray("tail")
        val tail = joinWords(tailArray)
        if (open.isEmpty()) return tail
        if (tail.isEmpty()) return open
        val joinsPrevious = tailArray?.optJSONObject(0)?.optBoolean("join", false) == true
        return if (joinsPrevious) open + tail else "$open $tail"
    }

    fun joinWords(words: JSONArray?): String {
        if (words == null) return ""
        val result = StringBuilder()
        for (index in 0 until words.length()) {
            val word = words.optJSONObject(index) ?: continue
            val text = word.optString("text")
            if (text.isEmpty()) continue
            if (result.isNotEmpty() && !word.optBoolean("join", false)) result.append(' ')
            result.append(text)
        }
        return result.toString()
    }
}

private const val CHUNK_SAMPLES = 1_600
