package com.example

import com.example.asr.TinyAsrTranscript
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class TinyAsrTranscriptTest {
    @Test
    fun joinsCommittedWordsAndPunctuation() {
        val words = JSONObject("""{"words":[{"text":"Hello"},{"text":",","join":true},{"text":"world"},{"text":"!","join":true}]}""")
            .getJSONArray("words")

        assertEquals("Hello, world!", TinyAsrTranscript.joinWords(words))
    }

    @Test
    fun joinsOpenAndTailPartialAccordingToTheFirstTailWord() {
        val attached = JSONObject("""{"open":[{"text":"hello"}],"tail":[{"text":"world","join":true}]}""")
        val separated = JSONObject("""{"open":[{"text":"hello"}],"tail":[{"text":"world"}]}""")

        assertEquals("helloworld", TinyAsrTranscript.partialText(attached))
        assertEquals("hello world", TinyAsrTranscript.partialText(separated))
    }
}
