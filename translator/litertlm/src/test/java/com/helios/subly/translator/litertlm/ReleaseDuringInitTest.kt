package com.helios.subly.translator.litertlm

import com.google.ai.edge.litertlm.ConversationConfig
import com.helios.subly.core.model.ModelPrepState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A translator released while its engine initialises must not keep the
 * engine.
 *
 * `Engine.initialize()` blocks for seconds and cannot be interrupted, so a
 * release that lands during it returns before the engine exists. The app
 * releases at exactly that point: `HandoverTranslator` makes the session
 * Ready as soon as ML Kit is, while Gemma still initialises behind it, and
 * the app frees a Ready session when it goes idle, switches language, or the
 * user logs out. An engine kept after that holds the model's memory (2.2 GB
 * PSS for Gemma 4 E2B on a Galaxy S25 Ultra) with nothing left to close it.
 */
class ReleaseDuringInitTest {

    /** An engine whose [initialize] blocks until the test lets it finish. */
    private class BlockingEngine : LlmEngine {
        val initStarted = CountDownLatch(1)
        val finishInit = CountDownLatch(1)
        val closes = AtomicInteger()

        override fun initialize() {
            initStarted.countDown()
            finishInit.await()
        }

        override fun createConversation(config: ConversationConfig): LlmConversation = object : LlmConversation {
            override fun sendMessage(text: String) = "Xin chào"
            override fun sendMessageAsync(text: String, callback: LlmConversation.Callback) = callback.onDone()
            override fun cancelProcess() = Unit
            override fun close() = Unit
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private val dir: File = Files.createTempDirectory("litertlm-test").toFile()
    private val engine = BlockingEngine()
    private val translator = fakeTranslator(dir) { engine }

    @After
    fun cleanUp() {
        engine.finishInit.countDown()
        dir.deleteRecursively()
    }

    @Test
    fun `an engine that finishes initialising after a cancel and release is closed`() = runBlocking {
        val preparation = launch(Dispatchers.Default) {
            translator.prepareModel(EN_VI).collect { }
        }
        assertTrue("engine init never started", engine.initStarted.await(5, TimeUnit.SECONDS))

        // HandoverTranslator.release(): cancel the preparation, then release.
        preparation.cancel()
        translator.release()
        engine.finishInit.countDown()
        withTimeout(5_000) { preparation.join() }

        assertEquals("engine closes after the release", 1, engine.closes.get())
    }

    @Test
    fun `an engine that finishes initialising after a release is closed, and the translator is not ready`() =
        runBlocking {
            val states = mutableListOf<ModelPrepState>()
            val preparation = launch(Dispatchers.Default) {
                translator.prepareModel(EN_VI).collect { states += it }
            }
            assertTrue("engine init never started", engine.initStarted.await(5, TimeUnit.SECONDS))

            // SublySession.close() releases without waiting for preparation.
            translator.release()
            engine.finishInit.countDown()
            withTimeout(5_000) { preparation.join() }

            assertEquals("engine closes after the release", 1, engine.closes.get())
            assertTrue("released translator reported Ready: $states", states.none { it is ModelPrepState.Ready })
        }
}
