package com.example

import android.os.Build
import com.example.service.SharedEngines
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.AppDatabase
import com.example.data.SettingsRepository
import com.example.data.TranscriptEntity
import com.example.service.AudioCaptureService
import com.example.translate.allTranslatableLanguages
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain

/** Uses the real app the way a person does, without downloads and without starting a capture. */
class AppScreensTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(EmulatorOnly()).around(compose)

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val translator get() = SharedEngines.translator(context)
    private val history get() = AppDatabase.getInstance(context).transcriptDao()
    private val settings get() = SettingsRepository(context)

    private fun language(code: String) = allTranslatableLanguages().first { it.code == code }

    @Before
    fun startFromAKnownState() = runBlocking {
        history.clearAll()
        settings.resetUserDefaults()
        translator.setSourceLanguage(translator.autoDetectLanguage)
        translator.setTargetLanguage(language("en"))
        compose.waitForIdle()
    }

    private fun waitFor(what: String, condition: () -> Boolean) = compose.waitUntil(what, 5_000, condition)

    private fun textOf(tag: String): String =
        compose.onNodeWithTag(tag, useUnmergedTree = false).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ")

    private fun pick(buttonTag: String, search: String, code: String) {
        compose.onNodeWithTag(buttonTag).performClick()
        compose.onNodeWithTag("language_search").performTextInput(search)
        compose.onNodeWithTag("language_$code").performClick()
        compose.waitForIdle()
    }

    private fun assumeTinyAsrSupported() {
        assumeTrue("TinyASR selection requires an arm64 device", Build.SUPPORTED_ABIS.contains("arm64-v8a"))
    }

    @Test
    fun onlyLanguagesThatCanBeHeardAreOfferedAsSpoken() {
        assumeTinyAsrSupported()
        compose.onNodeWithTag("source_language_button").performClick()
        compose.onNodeWithTag("language_search").performTextInput("Urdu")
        compose.onNodeWithTag("language_ur").assertDoesNotExist()
        compose.onNodeWithText("No language called", substring = true).assertIsDisplayed()
        pressBack() // the keyboard
        pressBack()
        // As a subtitle language it works, but then the two can't be swapped
        pick("source_language_button", "English", "en")
        waitFor("English is chosen") { textOf("source_language_button").contains("English") }
        pick("target_language_button", "Russian", "ru")
        compose.onNodeWithTag("swap_languages_button").assertIsEnabled()
        pick("target_language_button", "Urdu", "ur")
        waitFor("Urdu is chosen") { textOf("target_language_button").contains("Urdu") }
        compose.onNodeWithTag("swap_languages_button").assertIsNotEnabled()
    }

    @Test
    fun swappingExchangesTheLanguages() {
        assumeTinyAsrSupported()
        pick("source_language_button", "Russian", "ru")
        waitFor("Russian is chosen") { textOf("source_language_button").contains("Russian") }
        compose.onNodeWithTag("swap_languages_button").performClick()
        waitFor("the languages are swapped") { textOf("source_language_button").contains("English") }
        assertTrue(textOf("target_language_button").contains("Russian"))
    }

    @Test
    fun theMainButtonOffersWhatIsMissing() {
        assumeTinyAsrSupported()
        pick("source_language_button", "Russian", "ru")
        waitFor("the button offers the next step") { compose.onNodeWithTag("setup_button").isShown() }
        val button = textOf("setup_button")
        assertTrue(button, button.contains("TinyASR") || button.contains("model"))
        compose.onNodeWithTag("setup_notice").assertIsDisplayed()
        compose.onNodeWithTag("start_capture_button").assertDoesNotExist()
    }

    @Test
    fun tabsAndBackWork() {
        compose.onNodeWithTag("tab_settings").performClick()
        compose.onNodeWithTag("settings_screen_container").assertIsDisplayed()
        compose.onNodeWithTag("open_developer_settings").performScrollTo().performClick()
        compose.onNodeWithTag("developer_settings_container").assertIsDisplayed()
        // The screen survives a rotation or a theme change
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("developer_settings_container").assertIsDisplayed()
        pressBack()
        compose.onNodeWithTag("settings_screen_container").assertIsDisplayed()
        pressBack()
        compose.onNodeWithTag("source_language_button").assertIsDisplayed()
    }

    @Test
    fun theMicrophoneCanBeChosen() {
        compose.onNodeWithTag("chip_microphone").performClick().assertIsSelected()
        compose.onNodeWithText("Hears people talking around you.").assertExists()
        compose.onNodeWithTag("chip_internal_audio").performClick().assertIsSelected()
    }

    @Test
    fun settingsAreSavedAndResetAsksFirst() {
        fun saved() = runBlocking { settings.settingsFlow.first() }
        compose.onNodeWithTag("tab_settings").performClick()
        compose.onNodeWithTag("chip_subtitle_style_0").performScrollTo().performClick()
        waitFor("Movie is saved") { saved().subtitleStyle == 0 }
        compose.onNodeWithTag("toggle_show_original").performScrollTo().performClick()
        compose.onNodeWithTag("chip_pace_FAST").performScrollTo().performClick()
        compose.onNodeWithText("words can change until the sentence is finished", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("chip_pace_SMOOTH").performScrollTo().performClick()
        compose.onNodeWithText("hardly ever change", substring = true).performScrollTo().assertIsDisplayed()
        waitFor("the switch is saved") { !saved().showOriginalSpeech }

        compose.onNodeWithTag("reset_settings_button").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(0, saved().subtitleStyle)
        compose.onNodeWithTag("reset_settings_button").performScrollTo().performClick()
        compose.onNodeWithTag("confirm_reset_settings_button").performClick()
        waitFor("the defaults are back") { saved().subtitleStyle == 1 && saved().showOriginalSpeech }
    }

    @Test
    fun onlyTinyAsrRecognitionModelsAreShown() {
        compose.onNodeWithTag("tab_manage_models").performClick()
        compose.onNodeWithTag("tinyasr_models_card").assertIsDisplayed()
        compose.onNodeWithTag("import_tinyasr").assertIsDisplayed()
        compose.onNodeWithTag("vosk_models_card").assertDoesNotExist()
        compose.onNodeWithTag("asr_card_sensevoice").assertDoesNotExist()
        compose.onNodeWithTag("asr_card_omnilingual").assertDoesNotExist()
        compose.onNodeWithTag("other_models_accuracy").assertDoesNotExist()
        compose.onNodeWithTag("best_for_tinyasr_en_ru_uk").assertDoesNotExist()
    }

    @Test
    fun theHeardLanguageCanBePickedWithoutASpeechModelDownload() {
        assumeTinyAsrSupported()
        repeat(3) { translator.translateText("Доброе утро, как дела? Сегодня хорошая погода.", isFinal = true, utteranceId = 9_000L + it) }
        waitFor("Russian is offered") { compose.onNodeWithTag("heard_language_line").isShown() }
        compose.onNodeWithText("Last heard: Russian.").assertIsDisplayed()
        compose.onNodeWithTag("tab_translate").performClick()
        compose.onNodeWithTag("heard_language_button").performClick()
        waitFor("Russian is chosen") { textOf("source_language_button").contains("Russian") }
        compose.onNodeWithTag("heard_language_line").assertDoesNotExist()
    }

    @Test
    fun modelsForTheChosenLanguageComeFirst() {
        compose.onNodeWithTag("tab_manage_models").performClick()
        val list = compose.onNodeWithTag("model_management_screen")
        compose.onNodeWithTag("asr_card_sensevoice").assertDoesNotExist()
        compose.onNodeWithTag("other_models_accuracy").assertDoesNotExist()
        // English comes with the translator and can't be deleted
        list.performScrollToNode(hasTestTag("lang_pack_en"))
        compose.onNodeWithText("Built in").assertExists()
        compose.onNodeWithTag("delete_lang_en").assertDoesNotExist()
        // Other packs are behind a button, with a search
        compose.onNodeWithTag("lang_pack_ur").assertDoesNotExist()
        list.performScrollToNode(hasTestTag("all_packs_button"))
        compose.onNodeWithTag("all_packs_button").performClick()
        list.performScrollToNode(hasTestTag("pack_search"))
        compose.onNodeWithTag("pack_search").performTextInput("Urd")
        waitFor("only Urdu is left") { compose.onNodeWithTag("lang_pack_ur").isShown() }
        compose.onNodeWithTag("lang_pack_en").assertDoesNotExist()
    }

    @Test
    fun speechModelsMustBeImported() {
        compose.onNodeWithTag("tab_manage_models").performClick()
        compose.onNodeWithTag("asr_card_omnilingual").assertDoesNotExist()
        compose.onNodeWithTag("asr_card_moonshine_ar").assertDoesNotExist()
        compose.onNodeWithTag("vosk_models_card").assertDoesNotExist()
        compose.onNodeWithTag("tinyasr_models_card").assertIsDisplayed()
        compose.onNodeWithTag("import_tinyasr").assertIsDisplayed()
        compose.onNodeWithTag("best_for_tinyasr_en_ru_uk").assertDoesNotExist()
    }

    @Test
    fun aHistoryLineCanBeDeletedAndBroughtBack() {
        compose.onNodeWithTag("history_button").performClick()
        compose.onNodeWithText("Nothing saved yet").assertIsDisplayed()
        val id = runBlocking {
            history.insert(TranscriptEntity(originalText = "bonjour", translatedText = "good morning", sourceLanguage = "fr", targetLanguage = "en"))
        }
        waitFor("the line shows") { compose.onNodeWithTag("history_item_$id").isShown() }
        compose.onNodeWithContentDescription("Delete").performClick()
        waitFor("the line is gone") { !compose.onNodeWithTag("history_item_$id").isShown() }
        compose.onNodeWithText("Undo").performClick()
        waitFor("the line is back") { compose.onNodeWithTag("history_item_$id").isShown() }
        compose.onNodeWithTag("clear_all_history_button").performClick()
        compose.onNodeWithText("Delete all history?").assertIsDisplayed()
        compose.onNode(hasText("Delete all") and !hasTestTag("clear_all_history_button")).performClick()
        waitFor("everything is gone") { compose.onNodeWithText("Nothing saved yet").isShown() }
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.isShown() = runCatching { assertIsDisplayed() }.isSuccess
}
