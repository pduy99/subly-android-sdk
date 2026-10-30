package com.helios.subly.translator.litertlm

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback

/**
 * The part of LiteRT-LM that [LiteRtLmTranslator] drives.
 *
 * An interface so JVM tests can stand in for the native engine. The
 * translator's lifecycle races (released while the engine initialises, a
 * conversation closed while it generates) cannot be timed on a device: engine
 * init took 3.5-8.7 s on a Galaxy S25 Ultra, so a release lands inside it only
 * by luck.
 */
internal interface LlmEngine : AutoCloseable {
    /** Loads the weights and compiles the graph; blocks for seconds. */
    fun initialize()

    fun createConversation(config: ConversationConfig): LlmConversation
}

internal interface LlmConversation : AutoCloseable {
    /** Generates the whole reply, blocking until it is done. */
    fun sendMessage(text: String): String

    /** Streams the reply from LiteRT-LM's own thread. */
    fun sendMessageAsync(text: String, callback: Callback)

    fun cancelProcess()

    interface Callback {
        fun onText(text: String)
        fun onDone()
        fun onError(throwable: Throwable)
    }
}

internal fun interface LlmEngineFactory {
    /** An engine for [config], not yet initialised. */
    fun create(config: EngineConfig): LlmEngine
}

/** The real LiteRT-LM runtime. */
internal object LiteRtLmEngineFactory : LlmEngineFactory {
    override fun create(config: EngineConfig): LlmEngine = NativeEngine(Engine(config))
}

private class NativeEngine(private val engine: Engine) : LlmEngine {
    override fun initialize() = engine.initialize()

    override fun createConversation(config: ConversationConfig): LlmConversation =
        NativeConversation(engine.createConversation(config))

    override fun close() = engine.close()
}

private class NativeConversation(private val conversation: Conversation) : LlmConversation {
    override fun sendMessage(text: String): String = textOf(conversation.sendMessage(text))

    override fun sendMessageAsync(text: String, callback: LlmConversation.Callback) {
        conversation.sendMessageAsync(
            text,
            object : MessageCallback {
                override fun onMessage(message: Message) = callback.onText(textOf(message))
                override fun onDone() = callback.onDone()
                override fun onError(throwable: Throwable) = callback.onError(throwable)
            },
        )
    }

    override fun cancelProcess() = conversation.cancelProcess()

    override fun close() = conversation.close()
}

/** Concatenates the text parts of a model reply, ignoring other content. */
private fun textOf(message: Message): String =
    message.contents.contents
        .filterIsInstance<Content.Text>()
        .joinToString(separator = "") { it.text }
