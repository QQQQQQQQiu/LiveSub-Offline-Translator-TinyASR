package com.example

import com.example.asr.ModelCatalog
import com.example.asr.AsrBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogTest {

    @Test
    fun tinyAsrDownloadMetadataIsHttps() {
        val models = ModelCatalog.models.filter { it.backend == AsrBackend.TINY_ASR }
        assertEquals(setOf("tinyasr_en_ru_uk", "tinyasr_ar"), models.map { it.id }.toSet())
        assertTrue(models.all { it.downloadUrl.startsWith(ModelCatalog.TINY_ASR_RELEASE_URL) })
        assertTrue(models.all { it.downloadUrl.startsWith("https://") })
    }

}
