package com.helios.subly.benchmark

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.helios.subly.core.model.LanguageConfig
import com.helios.subly.core.model.ModelPrepState
import com.helios.subly.translator.api.TranslationSegment
import com.helios.subly.translator.litertlm.LiteRtLmTranslator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stresses the two shutdown orders the live pipeline produces, to see whether
 * either reaches LiteRT-LM's native code in a state it does not survive:
 *  - a preview cancelled mid-generation, whose conversation is closed as soon
 *    as the flow ends, while the next segment starts generating;
 *  - the translator released while a segment's conversation is still open,
 *    and that conversation closed after the engine.
 *
 * A native crash takes the instrumentation process down, so a run that
 * finishes is the result; look for a tombstone otherwise.
 */
class LiteRtLmCancelRaceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val config = LanguageConfig(source = "en", target = "vi")

    private suspend fun prepared(): LiteRtLmTranslator {
        val translator = LiteRtLmTranslator(context)
        val state = withTimeout(PREPARE_TIMEOUT_MS) {
            translator.prepareModel(config).first { it is ModelPrepState.Ready || it is ModelPrepState.Error }
        }
        assertTrue("prepare failed: $state", state is ModelPrepState.Ready)
        return translator
    }

    @Test
    fun cancelledPreviewsThenNextSegment() = runBlocking {
        val translator = prepared()
        try {
            repeat(ROUNDS) { round ->
                val cancelAfterMs = 30L + (round * 37L) % 400L
                val preview = launch(Dispatchers.Default) {
                    translator.openSegment().use { seg -> seg.append(LONG_SENTENCE).collect { } }
                }
                delay(cancelAfterMs)
                preview.cancel()
                // No join: the live stage starts committed work right away.
                translator.openSegment().use { seg -> seg.append(SHORT_SENTENCE).collect { } }
                preview.join()
                Log.i(TAG, "preview round $round ok (cancel after ${cancelAfterMs}ms)")
            }
        } finally {
            translator.release()
        }
    }

    @Test
    fun releaseWhileSegmentOpenThenCloseSegment() = runBlocking {
        repeat(RELEASE_ROUNDS) { round ->
            val translator = prepared()
            var segment: TranslationSegment? = null
            val job = launch(Dispatchers.Default) {
                val seg = translator.openSegment().also { segment = it }
                seg.append(SHORT_SENTENCE).collect { }
                seg.append(LONG_SENTENCE).collect { }
            }
            delay(400L + round * 150L)
            // SublySession.close(): cancel without joining, then release.
            job.cancel()
            translator.release()
            job.join()
            segment?.close()
            Log.i(TAG, "release round $round ok")
        }
    }

    private companion object {
        const val TAG = "LiteRtLmCancelRace"
        const val PREPARE_TIMEOUT_MS = 5 * 60 * 1000L
        const val ROUNDS = 40
        const val RELEASE_ROUNDS = 6
        const val SHORT_SENTENCE = "The meeting starts at nine tomorrow morning."
        const val LONG_SENTENCE = "He said the new policy would take effect at the start of next year, " +
            "once parliament approves it, and that the government expects rainfall in the region " +
            "to keep falling over the next decade unless something changes very soon."
    }
}
