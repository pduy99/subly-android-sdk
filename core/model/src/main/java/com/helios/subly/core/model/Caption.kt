package com.helios.subly.core.model

/**
 * A single caption produced by the pipeline.
 *
 * Emitted on [com.helios.subly.sdk.SublySession.captions] — *not* on the
 * lifecycle [EngineState] flow — so that:
 *  - lifecycle observers (status bar copy, loading UI) aren't spammed by
 *    per-utterance updates, and
 *  - caption collectors receive every final sentence without lifecycle
 *    conflation dropping them.
 */
data class Caption(
    /** The transcribed text in the source language. */
    val originalText: String,
    /** The translated text in the target language. */
    val translatedText: String,
    /**
     * `false` for in-progress partial hypotheses (may be revised),
     * `true` for completed sentences (stable; safe to persist).
     */
    val isFinal: Boolean,
    /** Which capture pipeline produced this caption. */
    val mode: CaptureMode,
    /**
     * Which sentence this is. Ids grow in spoken order and are never reused
     * for another finished sentence, also across restarts of one session.
     *
     * A sentence is still being translated when the next one starts, so
     * partials of two sentences can be live at once: replace a partial only
     * with a caption of the same id. A final closes its own sentence and every
     * earlier one, because sentences that queue up are translated as one; a
     * partial that arrives after that is out of date.
     */
    val sentenceId: Long,
) {
    enum class CaptureMode { AUDIO, VISION }
}