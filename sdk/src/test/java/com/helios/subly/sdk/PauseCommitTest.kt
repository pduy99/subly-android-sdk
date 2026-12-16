package com.helios.subly.sdk

import android.media.projection.MediaProjection
import com.helios.subly.asr.api.SublyAsr
import com.helios.subly.audio.api.ProjectionlessAudioCapture
import com.helios.subly.core.model.Amplitude
import com.helios.subly.core.model.AsrResult
import com.helios.subly.core.model.AudioFrame
import com.helios.subly.core.model.Caption
import com.helios.subly.core.model.LanguageConfig
import com.helios.subly.core.model.ModelPrepState
import com.helios.subly.translator.api.SublyTranslator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The last sentence before a pause must not wait for speech that never comes.
 *
 * Kroko leaves the full stop out of most finals and writes it at the start of
 * the next utterance, so its finals arrive with `endsSentence = false` and are
 * pooled. Measured on the S10 before this was fixed: the sentence waited for
 * the next utterance's final when the speaker went on, and 7.7-8.9 s when the
 * speaker stopped.
 */
class PauseCommitTest {

    private class FakeCapture : ProjectionlessAudioCapture {
        override fun frames(): Flow<AudioFrame> = emptyFlow()
        override fun frames(mediaProjection: MediaProjection): Flow<AudioFrame> = frames()
        override fun amplitudes(): Flow<Amplitude> = emptyFlow()
        override fun stop() = Unit
    }

    /** Plays [script], then holds the stream open like a live capture. */
    private class ScriptedAsr(
        override val resumesWithPartials: Boolean,
        private val script: suspend FlowCollector<AsrResult>.() -> Unit,
    ) : SublyAsr {
        override val capitalisesOnlySentenceStarts = true
        override fun transcribe(frames: Flow<AudioFrame>): Flow<AsrResult> = flow {
            script()
            awaitCancellation()
        }

        override fun prepareModel(config: LanguageConfig): Flow<ModelPrepState> = flowOf(ModelPrepState.Ready)
        override fun release() = Unit
        override fun supportedLanguages(): List<String> = listOf("en")
    }

    private class EchoTranslator(private val delayMs: Long = 0) : SublyTranslator {
        override suspend fun translate(text: String): String {
            delay(delayMs)
            return text
        }
        override fun prepareModel(config: LanguageConfig): Flow<ModelPrepState> = flowOf(ModelPrepState.Ready)
        override fun release() = Unit
        override fun supportedLanguages(): List<String> = listOf("en", "vi")
    }

    /** Final captions and when each arrived, in ms after the session started. */
    private fun finalCaptions(
        asr: SublyAsr,
        listenMs: Long,
        translator: SublyTranslator = EchoTranslator(),
    ): List<Pair<Long, Caption>> = runBlocking {
        val session = SublySession(
            initialConfig = LanguageConfig(source = "en", target = "vi"),
            audioCapture = FakeCapture(),
            asrEngine = asr,
            translationEngine = translator,
            restorePunctuation = true,
        )
        val out = mutableListOf<Pair<Long, Caption>>()
        var startedAt = 0L
        val collector = launch(Dispatchers.Default) {
            session.captions.collect { if (it.isFinal) out += (System.currentTimeMillis() - startedAt) to it }
        }
        delay(200)
        startedAt = System.currentTimeMillis()
        session.start()
        delay(listenMs)
        collector.cancel()
        session.close()
        out
    }

    @Test
    fun `a leading full stop in the next utterance commits the pooled sentence at once`() {
        // Not a streaming engine, so the idle timer would hold the pool for
        // 7 s: only the partial's signal can commit it in time.
        val asr = ScriptedAsr(resumesWithPartials = false) {
            emit(AsrResult.Final("Don't forget there are many elements on the periodic table", endsSentence = false))
            delay(300)
            emit(AsrResult.Partial("So are the", closesPrevious = true))
        }

        val captions = finalCaptions(asr, listenMs = 1_500)

        val (at, caption) = captions.single()
        assertEquals("Don't forget there are many elements on the periodic table.", caption.originalText)
        assertTrue("committed ${at} ms after start, expected right after the partial", at < 1_000)
    }

    @Test
    fun `a final whose utterance opened with a full stop closes the pooled sentence`() {
        val asr = ScriptedAsr(resumesWithPartials = false) {
            emit(AsrResult.Final("One end of the spectrum is trying to remain one of the guys or gals", endsSentence = false))
            delay(300)
            // Lower-case start, so the capital rule alone would join the two.
            emit(AsrResult.Final("and the other end is", endsSentence = false, closesPrevious = true))
        }

        val captions = finalCaptions(asr, listenMs = 1_500)

        assertEquals(
            "One end of the spectrum is trying to remain one of the guys or gals.",
            captions.first().second.originalText,
        )
    }

    @Test
    fun `a streaming recogniser's open sentence is committed soon after the speaker stops`() {
        val asr = ScriptedAsr(resumesWithPartials = true) {
            emit(AsrResult.Final("So are the two dry powders together", endsSentence = false))
        }

        val captions = finalCaptions(asr, listenMs = 3_500)

        val idleMs = 2_000L // SublySession.STREAMING_IDLE_FLUSH_MS
        val (at, caption) = captions.single()
        assertEquals("So are the two dry powders together.", caption.originalText)
        assertTrue("committed $at ms after start, expected ~$idleMs ms", at in idleMs..idleMs + 800)
    }

    @Test
    fun `speech that resumes before the short timer still joins the sentence`() {
        // "...one of the guys, or" / "gals." from the Kroko measurements: a
        // pause inside a sentence, followed by its end.
        val asr = ScriptedAsr(resumesWithPartials = true) {
            emit(AsrResult.Final("One end of the spectrum is trying to remain one of the guys or", endsSentence = false))
            delay(600)
            emit(AsrResult.Partial("gals"))
            delay(400)
            emit(AsrResult.Final("gals."))
        }

        val captions = finalCaptions(asr, listenMs = 3_000)

        assertEquals(
            listOf("One end of the spectrum is trying to remain one of the guys or gals."),
            captions.map { it.second.originalText },
        )
    }

    @Test
    fun `speech resuming while a flushed sentence is being translated does not lose it`() {
        val asr = ScriptedAsr(resumesWithPartials = true) {
            emit(AsrResult.Final("Don't forget there are many elements on the periodic table", endsSentence = false))
            delay(2_000 + 100) // the flush has drained the pool and is translating
            emit(AsrResult.Partial("So are the two"))
        }

        val captions = finalCaptions(asr, listenMs = 3_500, translator = EchoTranslator(delayMs = 400))

        assertEquals(
            listOf("Don't forget there are many elements on the periodic table."),
            captions.map { it.second.originalText },
        )
    }
}
