package com.example.ui

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.asr.TinyAsrLocalModel
import com.example.asr.tinyAsrLanguageVariantGroups
import com.example.i18n.uiText
import com.example.i18n.uiLanguageName

@Composable
fun TinyAsrModelsCard(viewModel: AudioTranslatorViewModel, onDelete: (DeleteRequest) -> Unit) {
    val models by viewModel.tinyAsrModelStore.models.collectAsStateWithLifecycle()
    val selectedId by viewModel.tinyAsrModelStore.selectedId.collectAsStateWithLifecycle()
    val isImporting by viewModel.tinyAsrModelStore.importing.collectAsStateWithLifecycle()
    val importError by viewModel.tinyAsrModelStore.error.collectAsStateWithLifecycle()
    val supportedDevice = Build.SUPPORTED_ABIS.contains("arm64-v8a")
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importTinyAsrModel(uri)
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("tinyasr_models_card")
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(uiText(R.string.tinyasr_custom_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(
                uiText(if (supportedDevice) R.string.tinyasr_custom_text else R.string.tinyasr_arm64_only),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))
            models.filter { supportedDevice }.forEach { model ->
                TinyAsrModelRow(
                    viewModel,
                    model,
                    isSelected = selectedId == model.id,
                    onSelect = { viewModel.selectTinyAsrModel(model.id) }
                ) {
                    onDelete(DeleteRequest(
                        uiText(R.string.delete_question, model.name),
                        uiText(R.string.delete_tinyasr_text)
                    ) { viewModel.deleteTinyAsrModel(model.id) })
                }
            }
            OutlinedButton(
                onClick = { picker.launch(arrayOf("application/octet-stream", "*/*")) },
                enabled = supportedDevice && !isImporting,
                modifier = Modifier.testTag("import_tinyasr")
            ) {
                if (isImporting) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Text(uiText(if (isImporting) R.string.importing else R.string.import_tzf))
            }
            importError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}

@Composable
private fun TinyAsrModelRow(
    viewModel: AudioTranslatorViewModel,
    model: TinyAsrLocalModel,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit
) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(model.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(
                model.model.languages.joinToString(uiText(R.string.list_and)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TinyAsrLanguageVariantPickers(model) { viewModel.selectTinyAsrVariant(model.id, it) }
            if (isSelected) Text(uiText(R.string.in_use), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
        if (!isSelected) OutlinedButton(onClick = onSelect) { Text(uiText(R.string.use)) }
        IconButton(onClick = onDelete) {
            Icon(Icons.Default.DeleteOutline, contentDescription = uiText(R.string.delete_name, model.name), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun TinyAsrLanguageVariantPickers(model: TinyAsrLocalModel, onSelect: (String) -> Unit) {
    val groups = tinyAsrLanguageVariantGroups(model.nativeLanguageCodes, model.model.spokenCodes.toSet())
    groups.forEach { group ->
        var expanded by remember(model.id, group.languageCode) { mutableStateOf(false) }
        val selected = group.nativeCodes.firstOrNull { it == model.selectedNativeLanguage } ?: group.nativeCodes.first()
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.testTag("tinyasr_variant_${model.id}_${group.languageCode}")
            ) {
                Text(uiText(R.string.tinyasr_language_variant, uiLanguageName(group.languageCode), variantLabel(selected)))
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                group.nativeCodes.forEach { code ->
                    DropdownMenuItem(
                        text = { Text(variantLabel(code)) },
                        onClick = {
                            expanded = false
                            onSelect(code)
                        }
                    )
                }
            }
        }
    }
}

private fun variantLabel(code: String): String {
    val chineseScript = tinyAsrChineseScript(code)
    return if (chineseScript == null) code else "${uiText(chineseScript)} ($code)"
}

private fun tinyAsrChineseScript(code: String): Int? {
    val parts = code.lowercase().replace('_', '-').split('-')
    if (parts.firstOrNull() != "zh" && parts.firstOrNull() != "cmn") return null
    val tag = parts.joinToString("-")
    return when {
        "hans" in tag || tag == "zh-cn" || tag == "zh-sg" -> R.string.tinyasr_simplified_chinese
        "hant" in tag || tag in setOf("zh-tw", "zh-hk", "zh-mo") -> R.string.tinyasr_traditional_chinese
        else -> null
    }
}
