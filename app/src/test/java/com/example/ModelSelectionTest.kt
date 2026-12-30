package com.example

import com.example.asr.ModelStorage
import com.example.asr.ModelChoice
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.asr.ModelCatalog
import com.example.asr.ModelManager
import com.example.asr.RecognitionMode
import com.example.asr.TinyAsrModelStore
import com.example.asr.TrialReport
import com.example.asr.TrialResult
import com.example.asr.VoskModelStore
import com.example.asr.tinyAsrLanguageCode
import com.example.asr.tinyAsrLanguageVariantGroups
import com.example.asr.tinyAsrLanguagesForSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ModelSelectionTest {

    private lateinit var context: Context
    private lateinit var modelsDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        modelsDir = File(context.filesDir, "models")
        modelsDir.deleteRecursively()
        File(context.filesDir, "tinyasr_models").deleteRecursively()
        context.getSharedPreferences("asr_model_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("tinyasr_model_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun writeModelFiles(dir: File, encoder: String, decoder: String, joiner: String, tokenLines: Int = 500) {
        dir.mkdirs()
        File(dir, encoder).writeBytes(ByteArray(1_100_000))
        File(dir, decoder).writeBytes(ByteArray(150_000))
        File(dir, joiner).writeBytes(ByteArray(20_000))
        File(dir, "tokens.txt").writeText((0 until tokenLines).joinToString("\n") { "tok$it $it" })
    }

    private fun ModelManager.model(id: String) = ModelCatalog.models.first { it.id == id }

    private fun ModelManager.install(id: String) {
        val model = model(id)
        writeModelFiles(storage.directoryOf(model), model.encoderFilename, model.decoderFilename, model.joinerFilename)
    }

    @Test
    fun noBuiltInTinyAsrSpeechModelsAreAvailable() {
        assertTrue(ModelCatalog.selectableModels.isEmpty())
        assertTrue(ModelCatalog.downloadable.none { it is com.example.asr.AsrModelConfig })
    }

    @Test
    fun oldNonTinyAsrSelectionMigratesToTinyAsrAndStreamingMode() {
        context.getSharedPreferences("asr_model_prefs", Context.MODE_PRIVATE).edit()
            .putString("recognition_mode", RecognitionMode.ACCURACY.name)
            .putString("selected_model_id", "zipformer_multilingual_universal")
            .commit()

        val manager = ModelManager(context)

        assertEquals(RecognitionMode.SPEED, manager.choice.mode.value)
        assertEquals(ModelChoice.DEFAULT_MODEL_ID, manager.choice.selectedModel.value.id)
        assertEquals(RecognitionMode.SPEED.name, context.getSharedPreferences("asr_model_prefs", Context.MODE_PRIVATE).getString("recognition_mode", null))
    }

    @Test
    fun selectingModelBLoadsModelBNotTheFlatFolder() {
        // Old layout: a flat install that used to win regardless of selection.
        writeModelFiles(
            File(context.filesDir, ModelStorage.LEGACY_FLAT_DIR),
            "encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx"
        )
        val manager = ModelManager(context)
        manager.install("kroko_fr")

        manager.choice.selectModel(manager.model("kroko_fr"))
        val loaded = manager.selectedModelFiles()

        assertNotNull(loaded)
        assertEquals("kroko_fr", loaded!!.model.id)
        assertTrue(loaded.encoderFile.canonicalPath.startsWith(manager.storage.directoryOf(manager.model("kroko_fr")).canonicalPath))
        assertFalse("Flat folder must be removed", File(context.filesDir, ModelStorage.LEGACY_FLAT_DIR).exists())
    }

    @Test
    fun tinyAsrModelIsResolvedFromItsSingleTzfFile() {
        val manager = ModelManager(context)
        val model = ModelCatalog.models.first { it.id == "tinyasr_ar" }
        val modelFile = File(manager.storage.directoryOf(model), model.encoderFilename).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1_100_000))
        }
        manager.storage.fileOf(com.example.asr.HelperModel.TINYASR_VAD).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(100_000))
        }

        manager.choice.selectModel(model)

        assertEquals(modelFile.canonicalFile, manager.selectedModelFiles()?.encoderFile?.canonicalFile)
        assertEquals(RecognitionMode.SPEED, manager.choice.mode.value)
    }

    @Test
    fun retiredModelFoldersAreRemoved() {
        File(modelsDir, "zipformer_en_fast").mkdirs()
        File(modelsDir, "zipformer_en_fast/encoder.onnx").writeBytes(ByteArray(10))
        val manager = ModelManager(context)
        manager.install("kroko_en")

        manager.storage.removeRetiredFiles()

        assertFalse(File(modelsDir, "zipformer_en_fast").exists())
        assertNotNull(manager.storage.filesOf(manager.model("kroko_en")))
    }

    @Test
    fun selectedModelThatIsNotInstalledDoesNotFallBackToAnotherModel() {
        val manager = ModelManager(context)
        manager.install("kroko_en")

        manager.choice.selectModel(manager.model("zipformer_ko"))

        assertNull(manager.selectedModelFiles())
        assertEquals("zipformer_ko", manager.choice.selectedModel.value.id)
    }

    @Test
    fun deletedModelCanNoLongerBeLoaded() = runBlocking {
        val manager = ModelManager(context)
        manager.install("kroko_en")
        val englishModel = manager.model("kroko_en")
        manager.choice.selectModel(englishModel)
        assertNotNull(manager.selectedModelFiles())

        assertTrue(manager.deleteModel(englishModel))

        assertNull(manager.selectedModelFiles())
        assertFalse(manager.storage.directoryOf(englishModel).exists())
    }

    @Test
    fun unusedArchiveFilesAreDeletedAndConfiguredFilesKept() {
        val manager = ModelManager(context)
        val korean = manager.model("zipformer_ko")
        val dir = File(manager.storage.directoryOf(korean), "sherpa-onnx-streaming-zipformer-korean-2024-06-16")
        writeModelFiles(dir, korean.encoderFilename, korean.decoderFilename, korean.joinerFilename)
        // Extra files shipped in the archive: the other precision variants and test audio
        File(dir, "encoder-epoch-99-avg-1.onnx").writeBytes(ByteArray(1_200_000))
        File(dir, "joiner-epoch-99-avg-1.onnx").writeBytes(ByteArray(20_000))
        File(dir, "test_wavs").mkdirs()
        File(dir, "test_wavs/0.wav").writeBytes(ByteArray(1000))

        manager.storage.pruneUnusedFiles(korean)

        val remaining = manager.storage.directoryOf(korean).walkTopDown().filter { it.isFile }.map { it.name }.toSet()
        assertEquals(
            setOf(korean.encoderFilename, korean.decoderFilename, korean.joinerFilename, "tokens.txt"),
            remaining
        )
        assertNotNull(manager.storage.filesOf(korean))
    }

    @Test
    fun selectionIsRememberedAcrossInstances() {
        val first = ModelManager(context)
        first.choice.selectModel(first.model("xasr_zh_en"))

        val second = ModelManager(context)
        assertEquals("xasr_zh_en", second.choice.selectedModel.value.id)
    }

    @Test
    fun retiredSavedSelectionFallsBackToDefault() {
        context.getSharedPreferences("asr_model_prefs", Context.MODE_PRIVATE)
            .edit().putString("selected_model_id", "zipformer_en_fast").commit()

        val manager = ModelManager(context)
        assertEquals(ModelChoice.DEFAULT_MODEL_ID, manager.choice.selectedModel.value.id)
    }

    @Test
    fun unfinishedVoskImportIsCleanedUpOnStart() {
        val leftover = File(context.filesDir, "vosk_models/vosk_unfinished.tmp").apply { mkdirs() }
        File(leftover, "final.mdl").writeBytes(ByteArray(10))
        val copiedZip = File(context.cacheDir, "vosk_unfinished.zip").apply { writeBytes(ByteArray(10)) }
        VoskModelStore(context)
        assertFalse(leftover.exists())
        assertFalse(copiedZip.exists())
    }

    @Test
    fun importedTinyAsrModelAndLanguageMetadataAreRestored() {
        val id = "user_tinyasr_test"
        val directory = File(context.filesDir, "tinyasr_models/$id").apply { mkdirs() }
        File(directory, TinyAsrModelStore.MODEL_FILE_NAME).writeBytes(ByteArray(1_100_000))
        File(context.filesDir, "tinyasr_models/user_tinyasr_unfinished.tmp").mkdirs()
        context.getSharedPreferences("tinyasr_model_store", Context.MODE_PRIVATE).edit()
            .putString("selected_id", id)
            .putString("name_$id", "Custom model")
            .putString("languages_$id", "en,ru")
            .commit()

        val manager = ModelManager(context)
        val store = TinyAsrModelStore(context, manager.installer) { TrialReport(TrialResult.WORKS) }

        assertEquals(id, store.selected()?.id)
        assertEquals("Custom model", store.selected()?.name)
        assertEquals(listOf("en", "ru"), store.selected()?.model?.spokenCodes)
        assertFalse(File(context.filesDir, "tinyasr_models/user_tinyasr_unfinished.tmp").exists())
    }

    @Test
    fun importingGzipModelUnpacksTzfAndPlainTzfPassesThrough() {
        val store = TinyAsrModelStore(context, ModelManager(context).installer) { TrialReport(TrialResult.WORKS) }
        val modelBytes = "TinyASR model payload".toByteArray()
        val gzipFile = File(context.cacheDir, "ja.tzf.gz")
        GZIPOutputStream(gzipFile.outputStream()).use { it.write(modelBytes) }

        val uncompressedOutput = File(context.cacheDir, "unpacked-model.tzf")
        FileInputStream(gzipFile).use { store.copyModelInput(it, uncompressedOutput, compressed = true) }
        assertTrue(modelBytes.contentEquals(uncompressedOutput.readBytes()))

        val plainOutput = File(context.cacheDir, "plain-model.tzf")
        store.copyModelInput(ByteArrayInputStream(modelBytes), plainOutput, compressed = false)
        assertTrue(modelBytes.contentEquals(plainOutput.readBytes()))
    }

    @Test
    fun importingInvalidGzipFailsInsteadOfSavingTheCompressedBytes() {
        val store = TinyAsrModelStore(context, ModelManager(context).installer) { TrialReport(TrialResult.WORKS) }
        val output = File(context.cacheDir, "invalid-model.tzf")

        try {
            store.copyModelInput(ByteArrayInputStream(byteArrayOf(1, 2, 3)), output, compressed = true)
            throw AssertionError("Invalid gzip input should fail")
        } catch (_: IOException) {
            assertFalse(output.exists())
        }
    }

    @Test
    fun tinyAsrRegionalAndChineseLanguageTagsMapToTranslatorCodes() {
        val supported = setOf("zh", "ja", "en")

        assertEquals("zh", tinyAsrLanguageCode("zh-Hans", supported))
        assertEquals("zh", tinyAsrLanguageCode("zh_CN", supported))
        assertEquals("zh", tinyAsrLanguageCode("cmn", supported))
        assertEquals("ja", tinyAsrLanguageCode("ja-JP", supported))
        assertNull(tinyAsrLanguageCode("yue-Hant", supported))
    }

    @Test
    fun tinyAsrSessionUsesSelectedNativeChineseVariant() {
        val nativeLanguages = listOf("zh-Hans", "zh-Hant", "en")

        assertEquals(
            listOf("zh-Hant", "en"),
            tinyAsrLanguagesForSession(nativeLanguages, listOf("zh", "en"), "zh-Hant", null)
        )
        assertEquals(
            listOf("zh-Hans"),
            tinyAsrLanguagesForSession(nativeLanguages, listOf("zh", "en"), "zh-Hant", "zh")
        )
    }

    @Test
    fun importedJapaneseModelExposesAndUsesItsNativeLanguageVariants() {
        val nativeLanguages = listOf("ja", "ja-JP", "en")
        val variants = tinyAsrLanguageVariantGroups(nativeLanguages, setOf("ja", "en"))

        assertEquals(listOf("ja", "ja-JP"), variants.single().nativeCodes)
        assertEquals(
            listOf("ja-JP"),
            tinyAsrLanguagesForSession(nativeLanguages, listOf("ja", "en"), "ja-JP", null)
        )
        assertEquals(
            listOf("ja-JP"),
            tinyAsrLanguagesForSession(nativeLanguages, listOf("ja", "en"), "ja-JP", "ja")
        )
    }

    @Test
    fun existingTinyAsrModelRestoresNativeChineseVariantsAndSelection() = runBlocking {
        val id = "user_tinyasr_chinese"
        val directory = File(context.filesDir, "tinyasr_models/$id").apply { mkdirs() }
        File(directory, TinyAsrModelStore.MODEL_FILE_NAME).writeBytes(ByteArray(1_100_000))
        context.getSharedPreferences("tinyasr_model_store", Context.MODE_PRIVATE).edit()
            .putString("selected_id", id)
            .putString("name_$id", "Chinese model")
            .putString("languages_$id", "zh")
            .commit()

        val manager = ModelManager(context)
        val store = TinyAsrModelStore(context, manager.installer) {
            TrialReport(TrialResult.WORKS, listOf("zh-Hant", "zh-Hans"))
        }
        val migrated = store.ensureNativeLanguages(id)!!

        assertEquals(listOf("zh-Hant", "zh-Hans"), migrated.nativeLanguageCodes)
        assertEquals("zh-Hans", migrated.selectedNativeLanguage)
        store.selectNativeLanguage(id, "zh-Hant")
        assertEquals("zh-Hant", store.models.value.single().selectedNativeLanguage)

        val restored = TinyAsrModelStore(context, manager.installer) {
            TrialReport(TrialResult.WORKS)
        }.selected()
        assertEquals("zh-Hant", restored?.selectedNativeLanguage)
    }
}
