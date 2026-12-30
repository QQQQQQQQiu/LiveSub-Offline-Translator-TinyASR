package com.example

import com.example.asr.ModelCatalog
import com.example.asr.AsrBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogTest {

    @Test
    fun `catalog offers French and Bengali models over HTTPS`() {
        val models = ModelCatalog.models
        assertTrue(models.any { it.languageCode == "fr" })
        assertTrue(models.any { it.languageCode == "bn" })
        // Downloads are refused unless the URL is HTTPS
        assertTrue(models.all { it.downloadUrl.startsWith("https://") })
        assertEquals(setOf("tinyasr_en_ru_uk", "tinyasr_ar"), models.filter { it.backend == AsrBackend.TINY_ASR }.map { it.id }.toSet())
    }
}
