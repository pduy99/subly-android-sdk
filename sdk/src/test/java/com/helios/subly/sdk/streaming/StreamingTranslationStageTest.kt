package com.helios.subly.sdk.streaming

import com.helios.subly.translator.api.IncrementalTranslator
import com.helios.subly.translator.api.TranslationSegment
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingTranslationStageTest {

    /**
     * Word-by-word dictionary translator. Each append "generates" one token
     * per word, [tokenDelayMs] apart, and records what it was asked.
     */
    private class FakeTranslator(
        private val dictionary: Map<String, String>,
        private val tokenDelayMs: Long = 100,
        private val failOnAppend: Int? = null,
    ) : IncrementalTranslator {
        val appends = mutableListOf<String>()
        var segmentsOpened = 0

        override fun openSegment(): TranslationSegment {
            segmentsOpened++
            return object : TranslationSegment {
                private val pieces = mutableListOf<String>()
                private val outs = mutableListOf<String>()
                override val source get() = pieces.joinToString(" ")
                override val translation get() = outs.filter { it.isNotEmpty() }.joinToString(" ")

                override fun append(sourceDelta: String): Flow<String> = flow {
                    appends += sourceDelta
                    if (failOnAppend == appends.size) error("generation failed")
                    val words = sourceDelta.split(' ')
                        .map { it.lowercase().trim('.', ',') }
                        .mapNotNull { dictionary[it] }
                    var soFar = ""
                    for (w in words) {
                        delay(tokenDelayMs)
                        soFar = if (soFar.isEmpty()) w else "$soFar $w"
                        emit(soFar)
                    }
                    pieces += sourceDelta
                    outs += soFar
                    emit(soFar)
                }

                override fun close() = Unit
            }
        }
    }

    private val japanese = mapOf("watashi" to "I", "ringo" to "apples", "taberu" to "eat")
    private val english = mapOf(
        "the" to "le", "man" to "homme", "who" to "qui", "lives" to "habite",
        "next" to "à côté", "door" to "porte", "a" to "un",
    )

    private fun TestScope.stage(
        translator: IncrementalTranslator,
        language: String,
        states: MutableList<TranslationState>,
        metrics: MutableList<StageMetric> = mutableListOf(),
        drafts: Boolean = true,
        livePreview: Boolean = false,
    ) = StreamingTranslationStage(
        translator = translator,
        policy = WaitKPolicy.forLanguage(language).copy(drafts = drafts),
        livePreview = livePreview,
        onState = { states += it },
        onMetric = { metrics += it },
        nanoTime = { testScheduler.currentTime * 1_000_000 },
    )

    @Test
    fun `SOV sentence drafts its noun phrases and restructures on final`() = runTest {
        val translator = FakeTranslator(japanese)
        val states = mutableListOf<TranslationState>()
        val stage = stage(translator, "ja", states)
        val worker = launch { stage.run() }

        stage.onPartial("Watashi wa")
        stage.onPartial("Watashi wa ringo o")
        stage.onPartial("Watashi wa ringo o taberu.")
        advanceUntilIdle()
        // Noun phrases are drafted (the two commits arrived before the worker
        // ran, so they merged into one append); the verb is not.
        assertEquals(listOf("Watashi wa ringo o"), translator.appends)
        assertTrue(
            "translated the verb before it was final: $states",
            states.none { it is TranslationState.Partial && it.text.contains("eat") },
        )

        stage.onFinal("Watashi wa ringo o taberu.")
        stage.finish()
        worker.join()

        // The final is not "I" + "apples" + "eat" stitched in source order:
        // an SOV sentence is retranslated whole so the target can reorder it.
        assertEquals("Watashi wa ringo o taberu.", translator.appends.last())
        assertEquals(2, translator.segmentsOpened)
        assertTrue(states.last() is TranslationState.Finalized)
    }

    @Test
    fun `SVO pieces stream as partials and the final reuses them`() = runTest {
        val translator = FakeTranslator(english)
        val states = mutableListOf<TranslationState>()
        val stage = stage(translator, "en", states)
        val worker = launch { stage.run() }

        stage.onPartial("the man who lives")
        stage.onPartial("the man who lives next")
        advanceUntilIdle()
        val partial = states.last() as TranslationState.Partial
        assertEquals("le homme qui habite", partial.text)

        stage.onFinal("The man who lives next door.")
        stage.finish()
        worker.join()

        assertEquals(listOf("the man who lives", "next door."), translator.appends)
        assertEquals(1, translator.segmentsOpened)
        assertEquals("le homme qui habite à côté porte", (states.last() as TranslationState.Finalized).text)
    }

    @Test
    fun `input never waits for the translator`() = runTest {
        val translator = FakeTranslator(english, tokenDelayMs = 5_000)
        val stage = stage(translator, "en", mutableListOf())
        val worker = launch { stage.run() }

        val before = testScheduler.currentTime
        repeat(50) { i -> stage.onPartial((0..i).joinToString(" ") { "the" }) }
        stage.onFinal("the man.")
        assertEquals("onPartial/onFinal advanced virtual time", before, testScheduler.currentTime)

        stage.finish()
        worker.join()
    }

    @Test
    fun `work queued behind a slow generation is merged`() = runTest {
        val translator = FakeTranslator(english, tokenDelayMs = 1_000)
        val stage = stage(translator, "en", mutableListOf())
        val worker = launch { stage.run() }

        stage.onPartial("the man who lives")
        stage.onPartial("the man who lives next") // commits piece 1
        testScheduler.advanceTimeBy(500) // worker is mid-generation
        stage.onPartial("the man who lives next door a man who")
        stage.onPartial("the man who lives next door a man who lives") // commits piece 2
        stage.onFinal("the man who lives next door a man who lives.")
        stage.finish()
        worker.join()

        // Piece 2 and the final's remainder became one append.
        assertEquals(2, translator.appends.size)
        assertEquals("the man who lives", translator.appends[0])
    }

    @Test
    fun `a final that rewrites committed text is retranslated whole`() = runTest {
        val translator = FakeTranslator(english)
        val states = mutableListOf<TranslationState>()
        val stage = stage(translator, "en", states)
        val worker = launch { stage.run() }

        stage.onPartial("the man who lives")
        stage.onPartial("the man who lives next")
        advanceUntilIdle()
        stage.onFinal("A man who lives next door.")
        stage.finish()
        worker.join()

        assertEquals(listOf("the man who lives", "A man who lives next door."), translator.appends)
        assertEquals("un homme qui habite à côté porte", (states.last() as TranslationState.Finalized).text)
    }

    @Test
    fun `a failed piece is recovered by translating the final whole`() = runTest {
        val translator = FakeTranslator(english, failOnAppend = 1)
        val states = mutableListOf<TranslationState>()
        val stage = stage(translator, "en", states)
        val worker = launch { stage.run() }

        stage.onPartial("the man who lives")
        stage.onPartial("the man who lives next")
        advanceUntilIdle()
        stage.onFinal("the man who lives next door.")
        stage.finish()
        worker.join()

        assertEquals("the man who lives next door.", translator.appends.last())
        assertEquals("le homme qui habite à côté porte", (states.last() as TranslationState.Finalized).text)
    }

    @Test
    fun `the last sentence streams its final translation`() = runTest {
        val translator = FakeTranslator(english)
        val states = mutableListOf<TranslationState>()
        val stage = stage(translator, "en", states)
        val worker = launch { stage.run() }

        stage.onFinal("the man.")
        stage.finish()
        worker.join()

        assertEquals(
            listOf(
                TranslationState.Partial("the man.", "le", 0, sentenceId = 0),
                TranslationState.Partial("the man.", "le homme", 0, sentenceId = 0),
                TranslationState.Finalized("the man.", "le homme", sentenceId = 0),
            ),
            states,
        )
    }

    @Test
    fun `a sentence overtaken by newer speech does not stream`() = runTest {
        val translator = FakeTranslator(english, tokenDelayMs = 1_000)
        val states = mutableListOf<TranslationState>()
        val stage = stage(translator, "en", states)
        val worker = launch { stage.run() }

        stage.onFinal("the man.")
        stage.onPartial("a man who") // the next sentence has begun
        stage.finish()
        worker.join()

        assertTrue(
            "stale partials: $states",
            states.none { it is TranslationState.Partial && it.source == "the man." },
        )
        assertEquals("le homme", (states.last() as TranslationState.Finalized).text)
    }

    @Test
    fun `without drafts, finals queued behind a generation are translated as one`() = runTest {
        val translator = FakeTranslator(english, tokenDelayMs = 1_000)
        val states = mutableListOf<TranslationState>()
        val metrics = mutableListOf<StageMetric>()
        val stage = stage(translator, "en", states, metrics, drafts = false)
        val worker = launch { stage.run() }

        stage.onFinal("the man.")
        testScheduler.advanceTimeBy(500) // generating "the man."
        stage.onFinal("a man.")
        stage.onFinal("the door.")
        stage.finish()
        worker.join()

        assertEquals(listOf("the man.", "a man. the door."), translator.appends)
        val finals = states.filterIsInstance<TranslationState.Finalized>()
        assertEquals(listOf("the man.", "a man. the door."), finals.map { it.source })
        assertEquals("a merged final closes its last sentence", listOf(0L, 2L), finals.map { it.sentenceId })
        assertEquals(2L, metrics.single { it.kind == StageMetric.Kind.MERGED_FINALS }.ms)
    }

    @Test
    fun `merging stops before a sentence gets too long`() = runTest {
        val translator = FakeTranslator(english, tokenDelayMs = 1_000)
        val stage = stage(translator, "en", mutableListOf(), drafts = false)
        val worker = launch { stage.run() }

        stage.onFinal("the man.")
        testScheduler.advanceTimeBy(500)
        val long = "the man who lives next door ".repeat(2).trim() + "."
        stage.onFinal(long)
        stage.onFinal(long)
        stage.finish()
        worker.join()

        assertEquals(listOf("the man.", long, long), translator.appends)
    }

    @Test
    fun `Chinese sentences merge without a space`() = runTest {
        val translator = FakeTranslator(emptyMap(), tokenDelayMs = 1_000)
        val stage = stage(translator, "zh", mutableListOf(), drafts = false)
        val worker = launch { stage.run() }

        stage.onFinal("真便宜啊。")
        testScheduler.advanceTimeBy(100)
        stage.onFinal("你是这个卖家？")
        stage.onFinal("对，是我。")
        stage.finish()
        worker.join()

        assertEquals("你是这个卖家？对，是我。", translator.appends.last())
    }

    @Test
    fun `metrics report time to first token and final latency`() = runTest {
        val translator = FakeTranslator(english, tokenDelayMs = 100)
        val metrics = mutableListOf<StageMetric>()
        val stage = stage(translator, "en", mutableListOf(), metrics)
        val worker = launch { stage.run() }

        stage.onFinal("the man.")
        stage.finish()
        worker.join()

        assertEquals(100L, metrics.first { it.kind == StageMetric.Kind.TTFT }.ms)
        assertEquals(200L, metrics.first { it.kind == StageMetric.Kind.FINAL }.ms)
    }

    private fun List<TranslationState>.partialTexts() = filterIsInstance<TranslationState.Partial>().map { it.text }

    @Test
    fun `the first preview streams whole words`() = runTest {
        val states = mutableListOf<TranslationState>()
        val stage = stage(FakeTranslator(english), "en", states, drafts = false, livePreview = true)
        val worker = launch { stage.run() }

        stage.onPartial("the man who")
        advanceUntilIdle()
        assertEquals(listOf("le", "le homme", "le homme qui"), states.partialTexts())

        stage.finish()
        worker.join()
    }

    @Test
    fun `a new word waits until two previews agree on it`() = runTest {
        val states = mutableListOf<TranslationState>()
        val stage = stage(FakeTranslator(english), "en", states, drafts = false, livePreview = true)
        val worker = launch { stage.run() }

        stage.onPartial("the man who")
        advanceUntilIdle()
        states.clear()
        stage.onPartial("the man who lives next")
        advanceUntilIdle()
        assertEquals("only one preview has these words", emptyList<String>(), states.partialTexts())
        assertEquals("le homme qui", stage.translationFor(0))

        stage.onPartial("the man who lives next door a")
        advanceUntilIdle()
        assertEquals("le homme qui habite à côté", stage.translationFor(0))
        assertTrue("the caption shrank: $states", states.partialTexts().all { it.startsWith("le homme qui") })

        stage.finish()
        worker.join()
    }

    @Test
    fun `one preview that rewords the sentence changes nothing`() = runTest {
        val states = mutableListOf<TranslationState>()
        val stage = stage(FakeTranslator(english), "en", states, drafts = false, livePreview = true)
        val worker = launch { stage.run() }

        stage.onPartial("the man who lives")
        advanceUntilIdle()
        states.clear()
        stage.onPartial("a man who lives next door")
        advanceUntilIdle()
        assertEquals(emptyList<String>(), states.partialTexts())

        stage.finish()
        worker.join()
    }

    @Test
    fun `two previews that contradict the screen correct it, even if shorter`() = runTest {
        val states = mutableListOf<TranslationState>()
        val stage = stage(FakeTranslator(english), "en", states, drafts = false, livePreview = true)
        val worker = launch { stage.run() }

        stage.onPartial("the man who lives next")
        advanceUntilIdle()
        // The recogniser changed its mind, and the new sentence is shorter in translation.
        stage.onPartial("a man whose livestock needed")
        advanceUntilIdle()
        states.clear()
        stage.onPartial("a man whose livestock needed feeding")
        advanceUntilIdle()
        assertEquals(listOf("un homme"), states.partialTexts())

        stage.finish()
        worker.join()
    }

    @Test
    fun `the final streams past the preview without restarting it`() = runTest {
        val states = mutableListOf<TranslationState>()
        val stage = stage(FakeTranslator(english), "en", states, drafts = false, livePreview = true)
        val worker = launch { stage.run() }

        stage.onPartial("the man who lives")
        advanceUntilIdle()
        states.clear()
        stage.onFinal("The man who lives next door.")
        stage.finish()
        worker.join()

        // The final is the last word on the sentence, so it need not be agreed on.
        assertEquals(
            listOf("le homme qui habite à", "le homme qui habite à côté", "le homme qui habite à côté porte"),
            states.partialTexts(),
        )
        assertEquals("le homme qui habite à côté porte", (states.last() as TranslationState.Finalized).text)
    }

    @Test
    fun `a preview cut short by its final leaves the older translation up`() = runTest {
        val states = mutableListOf<TranslationState>()
        val stage = stage(FakeTranslator(english), "en", states, drafts = false, livePreview = true)
        val worker = launch { stage.run() }

        stage.onPartial("the man who lives")
        advanceUntilIdle()
        states.clear()
        stage.onPartial("the man who lives next")
        testScheduler.advanceTimeBy(150) // one word into the second preview
        stage.onFinal("The man who lives next door.")
        stage.finish()
        worker.join()

        assertTrue("the caption shrank: $states", states.partialTexts().all { it.startsWith("le homme qui habite") })
    }
}
