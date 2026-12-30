package com.example.asr

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import com.example.R
import com.example.i18n.uiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.GZIPInputStream

data class TinyAsrLocalModel(
    val id: String,
    val name: String,
    val file: File,
    val model: AsrModelConfig,
    val nativeLanguageCodes: List<String>,
    val selectedNativeLanguage: String?
)

class TinyAsrModelStore(
    context: Context,
    private val installer: ModelInstaller,
    private val inspect: suspend (File) -> TrialReport = { ModelTrial(context).inspectTinyAsr(it) }
) {
    private val context = context.applicationContext
    private val prefs = this.context.getSharedPreferences("tinyasr_model_store", Context.MODE_PRIVATE)
    private val root = File(this.context.filesDir, "tinyasr_models").apply { mkdirs() }
    private val trials = TrialRecords(this.context)
    private val importLock = Mutex()

    private val _models = MutableStateFlow<List<TinyAsrLocalModel>>(emptyList())
    val models: StateFlow<List<TinyAsrLocalModel>> = _models.asStateFlow()
    private val _selectedId = MutableStateFlow(prefs.getString(KEY_SELECTED_ID, null))
    val selectedId: StateFlow<String?> = _selectedId.asStateFlow()
    private val _importing = MutableStateFlow(false)
    val importing: StateFlow<Boolean> = _importing.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    init {
        root.listFiles()?.filter { it.isDirectory && it.name.endsWith(".tmp") }?.forEach { it.deleteRecursively() }
        refresh()
    }

    fun refresh() {
        _models.value = root.listFiles()?.filter { it.isDirectory && !it.name.endsWith(".tmp") }
            ?.mapNotNull(::readModel)
            ?.sortedBy { it.name.lowercase() } ?: emptyList()
        if (_selectedId.value != null && _models.value.none { it.id == _selectedId.value }) select(null)
    }

    fun select(id: String?) {
        _selectedId.value = id
        prefs.edit().putString(KEY_SELECTED_ID, id).apply()
    }

    fun selected(): TinyAsrLocalModel? = _models.value.firstOrNull { it.id == _selectedId.value }

    suspend fun fileNameOf(uri: Uri): String? = withContext(Dispatchers.IO) {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }

    suspend fun importModel(uri: Uri, fileName: String?, supportedLanguages: Set<String>): Boolean = withContext(Dispatchers.IO) {
        if (!importLock.tryLock()) return@withContext false
        _importing.value = true
        _error.value = null
        val id = MODEL_ID_PREFIX + UUID.randomUUID().toString()
        val staging = File(root, "$id.tmp")
        val destination = File(root, id)
        try {
            if (!Build.SUPPORTED_ABIS.contains("arm64-v8a")) throw IOException(uiText(R.string.tinyasr_arm64_only))
            val compressed = fileName.orEmpty().endsWith(".tzf.gz", ignoreCase = true)
            if (!compressed && !fileName.orEmpty().endsWith(".tzf", ignoreCase = true)) {
                throw IOException(uiText(R.string.tinyasr_tzf_required))
            }
            installer.ensureInstalled(HelperModel.TINYASR_VAD)
            if (root.usableSpace < MIN_FREE_BYTES) throw IOException("ENOSPC")
            if (!staging.mkdirs()) throw IOException(uiText(R.string.tinyasr_import_failed))
            val modelFile = File(staging, MODEL_FILE_NAME)
            copyModelFile(uri, modelFile, compressed)
            if (modelFile.length() < MIN_MODEL_BYTES) throw IOException(uiText(R.string.tinyasr_invalid_model))

            val report = inspect(staging)
            when (report.result) {
                TrialResult.WORKS -> Unit
                TrialResult.BROKEN -> throw IOException(uiText(R.string.tinyasr_invalid_model))
                TrialResult.NOT_CHECKED -> throw IOException(uiText(R.string.tinyasr_not_tested))
            }
            val languages = report.languages.mapNotNull { tinyAsrLanguageCode(it, supportedLanguages) }.distinct()
            if (languages.isEmpty()) throw IOException(uiText(R.string.tinyasr_no_supported_languages))
            if (!staging.renameTo(destination)) throw IOException(uiText(R.string.tinyasr_import_failed))

            val name = fileName.orEmpty().let {
                when {
                    it.endsWith(".tzf.gz", ignoreCase = true) -> it.dropLast(".tzf.gz".length)
                    it.endsWith(".tzf", ignoreCase = true) -> it.dropLast(".tzf".length)
                    else -> it
                }
            }.ifBlank { uiText(R.string.tinyasr_custom_name) }
            prefs.edit()
                .putString(KEY_NAME_PREFIX + id, name)
                .putString(KEY_LANGUAGES_PREFIX + id, languages.joinToString(","))
                .putString(KEY_NATIVE_LANGUAGES_PREFIX + id, report.languages.joinToString(","))
                .putString(KEY_SELECTED_LANGUAGE_PREFIX + id, preferredDefaultLanguage(report.languages))
                .putString(KEY_SELECTED_ID, id)
                .apply()
            trials.passed(id)
            _selectedId.value = id
            refresh()
            true
        } catch (t: Exception) {
            if (t is CancellationException) throw t
            destination.deleteRecursively()
            _error.value = when {
                t.isStorageFull() -> uiText(R.string.tinyasr_no_storage)
                t is IOException -> t.localizedMessage ?: uiText(R.string.tinyasr_import_failed)
                else -> uiText(R.string.tinyasr_import_failed_reason, t.localizedMessage ?: t.javaClass.simpleName)
            }
            Log.e(TAG, "TinyASR model import failed", t)
            false
        } finally {
            staging.deleteRecursively()
            _importing.value = false
            importLock.unlock()
        }
    }

    private fun copyModelFile(uri: Uri, modelFile: File, compressed: Boolean) {
        val source = context.contentResolver.openInputStream(uri)
            ?: throw IOException(uiText(R.string.tinyasr_file_unreadable))
        copyModelInput(source, modelFile, compressed)
    }

    internal fun copyModelInput(source: InputStream, modelFile: File, compressed: Boolean) {
        source.use { rawInput ->
            val input = if (compressed) GZIPInputStream(rawInput) else rawInput
            input.use { modelInput ->
                FileOutputStream(modelFile).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var writtenSinceSpaceCheck = 0L
                    while (true) {
                        val count = modelInput.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        writtenSinceSpaceCheck += count
                        if (writtenSinceSpaceCheck >= SPACE_CHECK_BYTES) {
                            writtenSinceSpaceCheck = 0
                            if (root.usableSpace < MIN_FREE_BYTES) throw IOException("ENOSPC")
                        }
                    }
                }
            }
        }
    }

    suspend fun reasonNotToLoad(model: TinyAsrLocalModel): String? =
        trials.reasonNotToLoad(model.id, model.name) { inspect(model.file.parentFile!!).result }

    suspend fun ensureNativeLanguages(modelId: String): TinyAsrLocalModel? = withContext(Dispatchers.IO) {
        var model = _models.value.firstOrNull { it.id == modelId } ?: return@withContext null
        if (model.nativeLanguageCodes.isNotEmpty()) return@withContext model

        val report = inspect(model.file.parentFile!!)
        if (report.result != TrialResult.WORKS || report.languages.isEmpty()) return@withContext model
        val languages = report.languages.mapNotNull { tinyAsrLanguageCode(it, model.model.spokenCodes.toSet()) }.distinct()
        if (languages.isEmpty()) return@withContext model

        prefs.edit()
            .putString(KEY_LANGUAGES_PREFIX + modelId, languages.joinToString(","))
            .putString(KEY_NATIVE_LANGUAGES_PREFIX + modelId, report.languages.joinToString(","))
            .putString(KEY_SELECTED_LANGUAGE_PREFIX + modelId, preferredDefaultLanguage(report.languages))
            .apply()
        refresh()
        model = _models.value.firstOrNull { it.id == modelId } ?: model
        model
    }

    fun selectNativeLanguage(modelId: String, languageCode: String) {
        val current = _models.value.firstOrNull { it.id == modelId } ?: return
        if (languageCode !in current.nativeLanguageCodes || current.selectedNativeLanguage == languageCode) return
        prefs.edit().putString(KEY_SELECTED_LANGUAGE_PREFIX + modelId, languageCode).apply()
        _models.value = _models.value.map {
            if (it.id == modelId) it.copy(selectedNativeLanguage = languageCode) else it
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        File(root, id).deleteRecursively()
        prefs.edit()
            .remove(KEY_NAME_PREFIX + id)
            .remove(KEY_LANGUAGES_PREFIX + id)
            .remove(KEY_NATIVE_LANGUAGES_PREFIX + id)
            .remove(KEY_SELECTED_LANGUAGE_PREFIX + id)
            .apply()
        trials.forget(id)
        if (_selectedId.value == id) select(null)
        refresh()
    }

    private fun readModel(directory: File): TinyAsrLocalModel? {
        val file = File(directory, MODEL_FILE_NAME)
        val languages = prefs.getString(KEY_LANGUAGES_PREFIX + directory.name, null)
            ?.split(',')
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val nativeLanguages = prefs.getString(KEY_NATIVE_LANGUAGES_PREFIX + directory.name, null)
            ?.split(',')
            ?.filter { it.isNotBlank() }
            .orEmpty()
        if (file.length() < MIN_MODEL_BYTES || languages.isEmpty()) return null
        val id = directory.name
        val name = prefs.getString(KEY_NAME_PREFIX + id, id) ?: id
        val model = AsrModelConfig(
            id = id,
            name = name,
            languageCode = languages.singleOrNull() ?: "multi",
            spokenCodes = languages,
            about = R.string.about_tinyasr_imported,
            downloadUrl = "",
            totalSizeBytes = file.length(),
            archiveSha256 = "",
            memoryMb = (file.length() / BYTES_PER_MB).toInt().coerceAtLeast(60),
            encoderFilename = MODEL_FILE_NAME,
            decoderFilename = "",
            joinerFilename = "",
            tokensFilename = MODEL_FILE_NAME,
            license = "User-provided",
            languageHints = languages,
            backend = AsrBackend.TINY_ASR
        )
        val selectedNativeLanguage = prefs.getString(KEY_SELECTED_LANGUAGE_PREFIX + id, null)
            ?.takeIf { it in nativeLanguages }
            ?: preferredDefaultLanguage(nativeLanguages).takeIf { nativeLanguages.isNotEmpty() }
        return TinyAsrLocalModel(id, name, file, model, nativeLanguages, selectedNativeLanguage)
    }

    private fun preferredDefaultLanguage(languages: List<String>): String? =
        languages.firstOrNull {
            val parts = it.lowercase().replace('_', '-').split('-')
            (parts.firstOrNull() == "zh" || parts.firstOrNull() == "cmn") && "hans" in parts
        }
            ?: languages.firstOrNull()

    internal companion object {
        const val TAG = "TinyAsrModelStore"
        const val MODEL_ID_PREFIX = "user_tinyasr_"
        const val MODEL_FILE_NAME = "model.tzf"
        const val KEY_SELECTED_ID = "selected_id"
        const val KEY_NAME_PREFIX = "name_"
        const val KEY_LANGUAGES_PREFIX = "languages_"
        const val KEY_NATIVE_LANGUAGES_PREFIX = "native_languages_"
        const val KEY_SELECTED_LANGUAGE_PREFIX = "selected_language_"
        const val MIN_MODEL_BYTES = 1_000_000L
        const val MIN_FREE_BYTES = 100L * 1024 * 1024
        const val SPACE_CHECK_BYTES = 16L * 1024 * 1024
        const val BUFFER_SIZE = 64 * 1024
        const val BYTES_PER_MB = 1024L * 1024L
    }
}

internal fun tinyAsrLanguageCode(nativeCode: String, supportedLanguages: Set<String>): String? {
    val baseCode = nativeCode.trim().substringBefore('-').substringBefore('_').lowercase()
    val translationCode = when (baseCode) {
        "cmn" -> "zh"
        else -> baseCode
    }
    return translationCode.takeIf { it in supportedLanguages }
}

internal data class TinyAsrLanguageVariantGroup(val languageCode: String, val nativeCodes: List<String>)

internal fun tinyAsrLanguageVariantGroups(
    nativeLanguageCodes: List<String>,
    supportedLanguageCodes: Set<String>
): List<TinyAsrLanguageVariantGroup> =
    nativeLanguageCodes.distinct()
        .mapNotNull { nativeCode ->
            tinyAsrLanguageCode(nativeCode, supportedLanguageCodes)?.let { it to nativeCode }
        }
        .groupBy({ it.first }, { it.second })
        .map { (languageCode, nativeCodes) -> TinyAsrLanguageVariantGroup(languageCode, nativeCodes) }
        .filter { it.nativeCodes.size > 1 }
