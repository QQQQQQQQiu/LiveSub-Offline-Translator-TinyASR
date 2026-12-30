package com.example.asr

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import com.example.R
import com.example.translate.VoxNexusModel
import com.example.translate.translate
import dev.tinyasr.app.TinyAsr
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The other side of [ModelTrial], in the process ":modeltrial". It may be ended by the speech
 * library at any moment, so it only reads the model and answers: no settings, no ModelManager
 * (two processes must not write the same preferences).
 */
class ModelTrialService : Service() {
    private val thread = HandlerThread("ModelTrial")
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        thread.start()
        messenger = Messenger(Handler(thread.looper) { message ->
            answer(message)
            true
        })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        thread.quit()
        super.onDestroy()
    }

    private fun answer(message: Message) {
        var languages = emptyList<String>()
        val error = try {
            languages = tryOut(message.data)
            null
        } catch (t: Throwable) {
            Log.e(TAG, "The model doesn't work", t)
            t.message ?: t.javaClass.simpleName
        }
        try {
            message.replyTo.send(Message.obtain().apply {
                data = Bundle().apply {
                    putString(ModelTrial.KEY_ERROR, error)
                    putStringArrayList(ModelTrial.KEY_LANGUAGES, ArrayList(languages))
                }
            })
        } catch (e: RemoteException) {
            Log.w(TAG, "The app is gone; nobody waits for this trial", e)
        }
    }

    private fun tryOut(request: Bundle): List<String> {
        val directory = File(request.getString(ModelTrial.KEY_DIRECTORY)!!)
        val modelId = request.getString(ModelTrial.KEY_MODEL_ID)
        if (modelId == VoxNexusModel.id) {
            tryTranslator(directory)
            return emptyList()
        }
        val pcm = resources.openRawResource(R.raw.trial_speech).use { it.readBytes() }
        if (modelId == null) {
            tryVosk(directory, pcm)
            return emptyList()
        }
        if (request.getBoolean(ModelTrial.KEY_TINYASR_IMPORT)) return tryTinyAsrImport(directory, pcm)
        val model = ModelCatalog.models.first { it.id == modelId }
        val files = findModelFiles(model, directory) ?: error("Files are missing or cut off")
        val shorts = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val speech = FloatArray(shorts.remaining()) { shorts[it] / 32768f }
        if (model.backend == AsrBackend.TINY_ASR) {
            tryTinyAsr(files, speech)
            return emptyList()
        }
        when (model.mode) {
            RecognitionMode.SPEED -> tryStreaming(files, speech)
            RecognitionMode.ACCURACY -> tryWholePhrase(files, speech)
        }
        return emptyList()
    }

    private fun tryTinyAsrImport(directory: File, pcm: ByteArray): List<String> {
        val modelFile = File(directory, TinyAsrModelStore.MODEL_FILE_NAME)
        check(TinyAsr.nativeValidateModel(modelFile.absolutePath, false)) { "This is not a valid TinyASR .tzf model" }
        val vad = ModelStorage(this).fileOf(HelperModel.TINYASR_VAD)
        val models = TinyAsr.load(modelFile.absolutePath, vad.absolutePath)
        var languageId = 0L
        var session = 0L
        try {
            val languages = (0 until TinyAsr.nativeLangCount(models))
                .mapNotNull { TinyAsr.nativeLang(models, it) }
                .filter { it.isNotBlank() }
                .distinct()
            check(languages.isNotEmpty()) { "The TinyASR model does not contain a supported language" }
            if (languages.size > 1) {
                languageId = TinyAsr.nativeLidLoadAsset(assets)
                check(languageId != 0L) { "TinyASR language detector is unavailable" }
                check(TinyAsr.nativeLidSetVad(languageId, vad.absolutePath)) { "TinyASR language detector could not load its VAD model" }
            }
            session = TinyAsr.nativeSessionNew(models, languages.joinToString(","), languageId, 0)
            check(session != 0L) { "TinyASR could not start recognition" }
            val shorts = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val speech = FloatArray(shorts.remaining()) { shorts[it] / 32768f }
            var offset = 0
            while (offset < speech.size) {
                val size = minOf(1_600, speech.size - offset)
                TinyAsr.nativeSessionPush(session, speech.copyOfRange(offset, offset + size), size)
                offset += size
            }
            TinyAsr.nativeSessionFinish(session)
            return languages
        } finally {
            if (session != 0L) TinyAsr.nativeSessionFree(session)
            if (languageId != 0L) TinyAsr.nativeLidFree(languageId)
            TinyAsr.nativeFree(models)
        }
    }

    private fun tryTinyAsr(files: ResolvedModelFiles, speech: FloatArray) {
        val vad = ModelStorage(this).fileOf(HelperModel.TINYASR_VAD)
        val models = TinyAsr.load(files.encoderFile.absolutePath, vad.absolutePath)
        var languageId = 0L
        var session = 0L
        try {
            val languages = files.model.spokenCodes.joinToString(",")
            if (files.model.spokenCodes.size > 1) {
                languageId = TinyAsr.nativeLidLoadAsset(assets)
                check(languageId != 0L) { "TinyASR language detector is unavailable" }
                check(TinyAsr.nativeLidSetVad(languageId, vad.absolutePath)) { "TinyASR language detector could not load its VAD model" }
            }
            session = TinyAsr.nativeSessionNew(models, languages, languageId, 0)
            check(session != 0L) { "TinyASR could not start recognition" }
            var offset = 0
            while (offset < speech.size) {
                val size = minOf(1_600, speech.size - offset)
                TinyAsr.nativeSessionPush(session, speech.copyOfRange(offset, offset + size), size)
                offset += size
            }
            TinyAsr.nativeSessionFinish(session)
        } finally {
            if (session != 0L) TinyAsr.nativeSessionFree(session)
            if (languageId != 0L) TinyAsr.nativeLidFree(languageId)
            TinyAsr.nativeFree(models)
        }
    }

    private fun tryStreaming(files: ResolvedModelFiles, speech: FloatArray) {
        val recognizer = RecognizerLoader.streaming(files, EndpointSettings().toConfig())
        val stream = recognizer.createStream()
        stream.acceptWaveform(speech, SAMPLE_RATE)
        stream.inputFinished()
        while (recognizer.isReady(stream)) recognizer.decode(stream)
        recognizer.getResult(stream)
    }

    // Without the shared speech detector: if that were damaged, every good model would look broken.
    // It has a checksum and its own crash guard.
    private fun tryWholePhrase(files: ResolvedModelFiles, speech: FloatArray) {
        val recognizer = RecognizerLoader.wholePhrase(files, languageHint = null)
        val stream = recognizer.createStream()
        stream.acceptWaveform(speech, SAMPLE_RATE)
        recognizer.decode(stream)
        recognizer.getResult(stream)
    }

    private fun tryTranslator(directory: File) {
        val translation = VoxNexusModel.load(directory).translate("Good morning.", "en", "de")
        check(translation.isNotBlank()) { "The translation is empty" }
    }

    private fun tryVosk(directory: File, pcm: ByteArray) {
        val (_, recognizer) = RecognizerLoader.vosk(directory)
        recognizer.acceptWaveForm(pcm, pcm.size)
        recognizer.finalResult
    }

    private companion object {
        const val TAG = "ModelTrialService"
        const val SAMPLE_RATE = 16000
    }
}
