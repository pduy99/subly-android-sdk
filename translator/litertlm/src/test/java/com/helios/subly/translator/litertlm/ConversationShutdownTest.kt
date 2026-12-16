package com.helios.subly.translator.litertlm

import com.google.ai.edge.litertlm.ConversationConfig
import com.helios.subly.translator.api.TranslationSegment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Conversations must end in the order LiteRT-LM's native code needs.
 *
 * Its `close` frees memory without checking what still uses it, and
 * `cancelProcess` returns before the decoder has stopped. So a conversation
 * closed straight after a cancel, a generation started while the cancelled one
 * still decodes, or an engine closed before its conversations, all touch
 * freed memory. The live pipeline does each of these: it cancels the
 * sentence preview whenever committed text arrives, and `SublySession.close()`
 * releases the translator without waiting for the pipeline to stop.
 */
class ConversationShutdownTest {

    /**
     * Behaves like the native runtime: generation runs on its own thread,
     * finishes the decode step in flight after a cancel, and a second close
     * throws. Records every use of freed or busy native state.
     */
    private class NativeLikeEngine : LlmEngine {
        val violations: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val conversations: MutableList<NativeLikeConversation> = Collections.synchronizedList(mutableListOf())
        private val decoding = AtomicInteger()

        @Volatile
        var closed = false

        override fun initialize() = Unit

        override fun createConversation(config: ConversationConfig): LlmConversation =
            NativeLikeConversation().also { conversations += it }

        override fun close() {
            check(!closed) { "Engine is closed already." }
            val open = conversations.count { !it.closed }
            if (open > 0) violations += "engine closed with $open conversation(s) open"
            closed = true
        }

        inner class NativeLikeConversation : LlmConversation {
            @Volatile
            var closed = false
            val closes = AtomicInteger()

            @Volatile
            private var generating = false

            @Volatile
            private var cancelled = false

            override fun sendMessage(text: String): String = "Xin chào"

            override fun sendMessageAsync(text: String, callback: LlmConversation.Callback) {
                if (engineClosed()) violations += "generation started on a closed engine"
                cancelled = false
                generating = true
                if (decoding.incrementAndGet() > 1) violations += "two generations decoding at once"
                val tokens = if (text.length > LONG_INPUT) longReply() else SHORT_REPLY
                thread(isDaemon = true) {
                    try {
                        for (token in tokens) {
                            if (cancelled) {
                                Thread.sleep(DECODE_STEP_AFTER_CANCEL_MS)
                                callback.onError(IllegalStateException("cancelled"))
                                return@thread
                            }
                            Thread.sleep(TOKEN_MS)
                            callback.onText(token)
                        }
                        callback.onDone()
                    } finally {
                        decoding.decrementAndGet()
                        generating = false
                    }
                }
            }

            override fun cancelProcess() {
                if (closed) violations += "cancelProcess on a closed conversation"
                cancelled = true
            }

            override fun close() {
                closes.incrementAndGet()
                check(!closed) { "Conversation is closed already." }
                if (generating) violations += "conversation closed while it still decoded"
                if (engineClosed()) violations += "conversation closed after its engine"
                closed = true
            }

            private fun engineClosed() = this@NativeLikeEngine.closed
        }
    }

    private val dir: File = Files.createTempDirectory("litertlm-test").toFile()
    private val engine = NativeLikeEngine()
    private val translator = fakeTranslator(dir) { engine }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun `a cancelled preview stops decoding before its conversation closes or the next one starts`() = runBlocking {
        translator.prepared()
        repeat(5) {
            val firstToken = CompletableDeferred<Unit>()
            // StreamingTranslationStage.runPreview: a throwaway segment,
            // cancelled the moment committed work arrives.
            val preview = launch(Dispatchers.Default) {
                translator.openSegment().use { seg -> seg.append(LONG_SENTENCE).collect { firstToken.complete(Unit) } }
            }
            withTimeout(5_000) { firstToken.await() }
            preview.cancel()
            translator.openSegment().use { seg -> seg.append(SHORT_SENTENCE).collect { } }
            preview.join()
        }

        assertEquals(emptyList<String>(), engine.violations.toList())
    }

    @Test
    fun `release closes a segment's open conversation before the engine, and only once`() = runBlocking {
        translator.prepared()
        val segment = translator.openSegment()
        segment.append(SHORT_SENTENCE).collect { }

        translator.release()
        segment.close()

        assertEquals(emptyList<String>(), engine.violations.toList())
        assertEquals(1, engine.conversations.single().closes.get())
    }

    @Test
    fun `a session closed mid-generation releases the translator without touching freed state`() = runBlocking {
        translator.prepared()
        val firstToken = CompletableDeferred<Unit>()
        var segment: TranslationSegment? = null
        val pipeline = launch(Dispatchers.Default) {
            val seg = translator.openSegment().also { segment = it }
            try {
                seg.append(LONG_SENTENCE).collect { firstToken.complete(Unit) }
            } finally {
                // StreamingTranslationStage closes its segment when cancelled.
                seg.close()
            }
        }
        withTimeout(5_000) { firstToken.await() }

        // SublySession.close(): cancel the pipeline without joining, release.
        pipeline.cancel()
        translator.release()
        pipeline.join()
        segment?.close()

        assertEquals(emptyList<String>(), engine.violations.toList())
    }

    private companion object {
        const val TOKEN_MS = 5L

        /** The step in flight when a cancel arrives still runs to its end. */
        const val DECODE_STEP_AFTER_CANCEL_MS = 50L

        const val LONG_INPUT = 60
        const val SHORT_SENTENCE = "The meeting starts at nine tomorrow morning."
        const val LONG_SENTENCE = "He said the new policy would take effect at the start of next year, " +
            "once parliament approves it."
        val SHORT_REPLY = "Cuộc họp bắt đầu lúc chín giờ sáng mai.".split(" ").map { "$it " }

        fun longReply() = (1..400).map { "từ$it " }
    }
}
