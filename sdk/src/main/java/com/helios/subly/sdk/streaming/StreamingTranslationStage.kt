package com.helios.subly.sdk.streaming

import android.util.Log
import com.helios.subly.translator.api.IncrementalTranslator
import com.helios.subly.translator.api.TranslationSegment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

/**
 * What the translation stage shows for the sentence being spoken.
 */
sealed interface TranslationState {
    /** Nothing translated yet in this stream. */
    data object Idle : TranslationState

    /**
     * A sentence in progress.
     *
     * @property text translation so far. The first [stableLength] characters
     *   are completed clause translations and will not change again for this
     *   sentence; only the rest is still being generated. UIs should render
     *   the two separately so settled text never reflows.
     * @property sentenceId see [com.helios.subly.core.model.Caption.sentenceId].
     */
    data class Partial(
        val source: String,
        val text: String,
        val stableLength: Int,
        val sentenceId: Long,
    ) : TranslationState

    /**
     * A completed sentence and its translation, or several that were
     * translated as one, under the [sentenceId] of the last.
     */
    data class Finalized(val source: String, val text: String, val sentenceId: Long) : TranslationState

    /** Translating [source] failed; the stream carries on with the next sentence. */
    data class Failed(val source: String, val error: Throwable) : TranslationState
}

/** One timing measured by the stage, for logs and the benchmark harness. */
data class StageMetric(val kind: Kind, val ms: Long, val sourceChars: Int) {
    enum class Kind {
        /** Piece committed (or sentence finalised) -> first translated token. */
        TTFT,

        /** Piece committed -> its translation complete. */
        PIECE,

        /** ASR final -> Finalized translation published. The end-of-speech latency. */
        FINAL,

        /**
         * Continuous speech hit the wait-k cap and a piece was committed with
         * no clause boundary. [StageMetric.ms] is 0; the count is the signal.
         */
        FORCED_COMMIT,

        /**
         * ASR final -> first token of that sentence's final translation, or
         * to its publication when no generation was left to do. What the
         * reader waits for after the speaker stops.
         */
        FINAL_TTFT,

        /**
         * Queued finals translated as one generation; [StageMetric.ms] is the
         * number merged.
         */
        MERGED_FINALS,

        /** A live preview's first token: [StageMetric.ms] from its start. */
        PREVIEW_TTFT,

        /** A live preview was cancelled because committed work arrived. */
        PREVIEW_CANCELLED,
    }
}

/**
 * Translates a stream of ASR hypotheses off the caller's thread.
 *
 * The caller (the ASR collector) only ever calls [onPartial] and [onFinal],
 * which run the [WaitKBuffer] and enqueue work. Neither blocks on the
 * translator, so a multi-second LLM generation can no longer back-pressure
 * the recogniser and, through it, audio capture: the problem that kept
 * LLM translation finals-only before.
 *
 * [run] is the worker: one sentence is one [TranslationSegment], each
 * committed piece one append, streamed token by token into [state]. Work
 * that queues up while a generation runs is merged before the next one
 * starts, so falling behind costs fewer, larger appends rather than an
 * ever-growing backlog: the queue holds at most one pending piece per
 * sentence plus the sentence's final.
 *
 * With [livePreview], the worker uses the time it would otherwise sit idle:
 * it translates the sentence still being spoken, as a whole, and shows that
 * as the live translation, so a long sentence is translated while it is
 * spoken rather than only after it ends. A preview is throwaway: it is
 * cancelled the moment committed work arrives, and the sentence's final
 * translation replaces it. Neither restarts the text on screen, and a preview
 * adds only words the one before it also had: see [showStreaming].
 */
class StreamingTranslationStage(
    private val translator: IncrementalTranslator,
    private val policy: WaitKPolicy,
    private val livePreview: Boolean = false,
    firstSentenceId: Long = 0,
    private val onState: suspend (TranslationState) -> Unit = {},
    private val onMetric: (StageMetric) -> Unit = {},
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private sealed interface Event {
        val sentenceId: Long
        val enqueuedAt: Long
    }

    private data class Commit(
        val delta: String,
        val hypothesis: String,
        override val sentenceId: Long,
        override val enqueuedAt: Long,
    ) : Event

    private data class Final(
        val sentence: String,
        val delta: FinalDelta,
        override val sentenceId: Long,
        override val enqueuedAt: Long,
    ) : Event

    private val buffer = WaitKBuffer(policy)
    private val lock = Any()
    private val queue = ArrayDeque<Event>()
    private val wakeUp = Channel<Unit>(Channel.CONFLATED)
    private var finished = false

    /** Sentence the recogniser is on. Advances on every [onFinal]. */
    private var inputSentenceId = firstSentenceId

    /**
     * Newest sentence the recogniser has produced a hypothesis for. A sentence
     * stays "on screen" until speech for a later one begins, so its final
     * translation still streams live after its ASR final.
     */
    private var liveSentenceId = firstSentenceId

    /** Sentence the worker is on, and its translation so far. Worker only. */
    private var workerSentenceId = firstSentenceId
    private var workerTranslation = ""

    private var segment: TranslationSegment? = null

    /** Latest hypothesis of the sentence being spoken, for previews. */
    private var previewSource = ""
    private var previewSourceSentenceId = -1L

    /** What the last preview translated, and for which sentence. */
    private var previewedSource = ""
    private var previewedSentenceId = -1L

    /** The live translation last put on screen, and its sentence. */
    private var shownTranslation = ""
    private var shownSentenceId = -1L

    /** The last translation generated to its end, and its sentence. Worker only. */
    private var generatedTranslation = ""
    private var generatedSentenceId = -1L

    /** A piece of the worker's sentence failed, so its segment is incomplete. */
    private var pieceFailed = false

    private val _state = MutableStateFlow<TranslationState>(TranslationState.Idle)
    val state: StateFlow<TranslationState> = _state.asStateFlow()

    /** How often continuous speech forced a commit with no clause boundary. */
    val forcedCommits: Int get() = synchronized(lock) { buffer.forcedCommits }

    /**
     * Live translation of [sentenceId], for callers that render a partial
     * caption on every hypothesis. Empty while the worker has not reached that
     * sentence, or once it has moved on to a later one.
     */
    fun translationFor(sentenceId: Long): String = synchronized(lock) {
        if (shownSentenceId == sentenceId) shownTranslation else ""
    }

    /**
     * Feeds the latest hypothesis of the sentence being spoken. Never blocks.
     *
     * @return the id of that sentence.
     */
    fun onPartial(hypothesis: String): Long {
        val sentenceId: Long
        synchronized(lock) {
            sentenceId = inputSentenceId
            if (finished) return sentenceId
            liveSentenceId = inputSentenceId
            previewSource = hypothesis
            previewSourceSentenceId = inputSentenceId
            val forcedBefore = buffer.forcedCommits
            val delta = buffer.onPartial(hypothesis) ?: run {
                // Nothing to commit, but an idle worker may preview it.
                if (livePreview) wakeUp.trySend(Unit)
                return sentenceId
            }
            queue.addLast(Commit(delta, hypothesis, inputSentenceId, nanoTime()))
            if (buffer.forcedCommits > forcedBefore) {
                onMetric(StageMetric(StageMetric.Kind.FORCED_COMMIT, 0, delta.length))
            }
        }
        wakeUp.trySend(Unit)
        return sentenceId
    }

    /**
     * Closes the current sentence with its final text. Never blocks.
     *
     * @return the id of that sentence, or null if there was nothing to close.
     */
    fun onFinal(sentence: String): Long? {
        if (sentence.isBlank()) return null
        val sentenceId: Long
        synchronized(lock) {
            if (finished) return null
            sentenceId = inputSentenceId
            queue.addLast(Final(sentence, buffer.onFinal(sentence), inputSentenceId, nanoTime()))
            inputSentenceId++
            previewSource = ""
        }
        wakeUp.trySend(Unit)
        return sentenceId
    }

    /** No more input. [run] returns once the queue is drained. */
    fun finish() {
        synchronized(lock) { finished = true }
        wakeUp.trySend(Unit)
    }

    /**
     * The worker loop. Launch it once, on a background dispatcher, in the
     * scope that should own translation. Returns after [finish] once all
     * queued work is done; cancelling it abandons the queue.
     */
    suspend fun run() {
        try {
            while (true) {
                val work = synchronized(lock) { nextWork() }
                if (work == null) {
                    if (synchronized(lock) { finished && queue.isEmpty() }) return
                    val preview = synchronized(lock) { nextPreview() }
                    if (preview != null) {
                        runPreview(preview)
                        continue
                    }
                    wakeUp.receive()
                    continue
                }
                when (work) {
                    is Commit -> translatePiece(work)
                    is Final -> finishSentence(work)
                }
            }
        } finally {
            segment?.close()
            segment = null
        }
    }

    /**
     * Takes the next unit of work, merging what queued up behind it: runs of
     * commits for one sentence collapse into one, and a run of commits
     * followed by that sentence's final collapses into the final.
     */
    private fun nextWork(): Event? {
        val first = queue.removeFirstOrNull() ?: return null
        if (first is Final) return mergeQueuedFinals(first)
        if (first !is Commit) return first

        var merged: Commit = first
        while (true) {
            val next = queue.firstOrNull() ?: return merged
            if (next.sentenceId != merged.sentenceId) return merged
            when (next) {
                is Commit -> {
                    queue.removeFirst()
                    merged = merged.copy(delta = "${merged.delta} ${next.delta}", hypothesis = next.hypothesis)
                }
                is Final -> {
                    queue.removeFirst()
                    val delta = when (val d = next.delta) {
                        is FinalDelta.Continue -> FinalDelta.Continue("${merged.delta} ${d.delta}".trim())
                        FinalDelta.Diverged -> FinalDelta.Diverged
                    }
                    return next.copy(delta = delta, enqueuedAt = next.enqueuedAt).also {
                        pendingTtftStart = merged.enqueuedAt
                    }
                }
            }
        }
    }

    /**
     * Without drafts, finals that queued up behind a running generation are
     * translated as one: each generation pays ~1.5 s before its first token
     * on the measured device, and fast dialogue produced lines faster than
     * that, so latency grew line by line (1.8 s to 13.4 s over a minute).
     * Merging caps the backlog at one generation. Merged sentences become
     * one caption, and the merge stops at [MERGE_MAX_CHARS] so a translation
     * never gets long enough to be slow for its own sake.
     *
     * With drafts on, sentences have pieces in their own segments and are
     * not merged.
     */
    private fun mergeQueuedFinals(first: Final): Final {
        if (policy.drafts) return first
        var merged = first
        var count = 1
        while (true) {
            val next = queue.firstOrNull() as? Final ?: break
            val joined = joinSentences(merged.sentence, next.sentence)
            if (joined.length > MERGE_MAX_CHARS) break
            queue.removeFirst()
            merged = Final(joined, FinalDelta.Continue(joined), next.sentenceId, first.enqueuedAt)
            count++
        }
        if (count > 1) onMetric(StageMetric(StageMetric.Kind.MERGED_FINALS, count.toLong(), merged.sentence.length))
        return merged
    }

    /** Joins two sentences, without a space between unspaced-script text. */
    private fun joinSentences(a: String, b: String): String {
        val unspaced = a.isNotEmpty() && b.isNotEmpty() &&
            isUnspaced(a.last()) && isUnspaced(b.first())
        return if (unspaced) a + b else "$a $b"
    }

    private fun isUnspaced(ch: Char): Boolean {
        val script = Character.UnicodeScript.of(ch.code)
        return script == Character.UnicodeScript.HAN || script == Character.UnicodeScript.HIRAGANA ||
            script == Character.UnicodeScript.KATAKANA || script == Character.UnicodeScript.THAI ||
            ch in "。！？，、；：…"
    }

    private data class Preview(val source: String, val sentenceId: Long)

    /**
     * The sentence being spoken, when it has grown enough since its last
     * preview to be worth translating again; null otherwise.
     */
    private fun nextPreview(): Preview? {
        if (!livePreview || finished) return null
        val source = previewSource
        val id = previewSourceSentenceId
        if (id != inputSentenceId || source.isBlank()) return null
        val letters = source.count { it.isLetterOrDigit() }
        if (letters < PREVIEW_MIN_CHARS) return null
        if (id == previewedSentenceId &&
            letters - previewedSource.count { it.isLetterOrDigit() } < PREVIEW_MIN_GROWTH
        ) return null
        previewedSource = source
        previewedSentenceId = id
        return Preview(source, id)
    }

    /**
     * Translates [preview] as a throwaway segment, publishing it as the live
     * translation, until it finishes or committed work arrives.
     */
    private suspend fun runPreview(preview: Preview) = coroutineScope {
        val startedAt = nanoTime()
        val job = launch {
            try {
                translator.openSegment().use { seg ->
                    var first = true
                    val texts = seg.append(preview.source).onEach {
                        if (first) {
                            first = false
                            onMetric(StageMetric(StageMetric.Kind.PREVIEW_TTFT, elapsedMs(startedAt), preview.source.length))
                        }
                    }
                    showStreaming(preview.sentenceId, preview.source, settled = "", isFinal = false, texts)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Live preview failed; the final will translate the sentence", e)
            }
        }
        while (job.isActive) {
            select<Unit> {
                job.onJoin {}
                wakeUp.onReceive {
                    if (synchronized(lock) { queue.isNotEmpty() || finished }) {
                        onMetric(StageMetric(StageMetric.Kind.PREVIEW_CANCELLED, elapsedMs(startedAt), preview.source.length))
                        job.cancelAndJoin()
                    }
                }
            }
        }
        // A wake-up consumed above may have been for new work: look again.
        wakeUp.trySend(Unit)
    }

    /** Earliest enqueue time of commits folded into a final, for its TTFT. */
    private var pendingTtftStart: Long? = null

    private suspend fun translatePiece(commit: Commit) {
        enterSentence(commit.sentenceId)
        try {
            appendStreaming(commit.delta, commit.hypothesis, commit.sentenceId, commit.enqueuedAt, isFinal = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed piece is not a failed sentence: the final will
            // translate whatever is left (or diverge and redo it all), so drop
            // the segment and carry on.
            Log.w(TAG, "Piece translation failed; the final will retry it", e)
            segment?.close()
            segment = null
            pieceFailed = true
        }
    }

    private suspend fun finishSentence(final: Final) {
        enterSentence(final.sentenceId)
        val ttftStart = pendingTtftStart ?: final.enqueuedAt
        pendingTtftStart = null
        try {
            val delta = final.delta
            var finalTtftReported = false
            val reportFinalTtft = {
                if (!finalTtftReported) {
                    finalTtftReported = true
                    onMetric(StageMetric(StageMetric.Kind.FINAL_TTFT, elapsedMs(final.enqueuedAt), final.sentence.length))
                }
            }
            val hadPieces = segment != null || workerTranslation.isNotEmpty()
            if (delta is FinalDelta.Diverged || pieceFailed || policy.restructureOnFinal && hadPieces) {
                // The recogniser rewrote committed text, the segment was
                // dropped after a failed piece, or the pieces are in source
                // order (SOV) and the target needs the sentence restructured:
                // translate the whole sentence.
                segment?.close()
                segment = null
                workerTranslation = ""
                appendStreaming(final.sentence, final.sentence, final.sentenceId, ttftStart, isFinal = true, reportFinalTtft)
            } else if (delta is FinalDelta.Continue && delta.delta.isNotBlank()) {
                appendStreaming(delta.delta, final.sentence, final.sentenceId, ttftStart, isFinal = true, reportFinalTtft)
            }
            reportFinalTtft()
            val text = segment?.translation ?: workerTranslation
            onMetric(StageMetric(StageMetric.Kind.FINAL, elapsedMs(final.enqueuedAt), final.sentence.length))
            publish(TranslationState.Finalized(final.sentence, text, final.sentenceId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            publish(TranslationState.Failed(final.sentence, e))
        } finally {
            segment?.close()
            segment = null
            pieceFailed = false
            workerSentenceId = final.sentenceId + 1
            workerTranslation = ""
        }
    }

    private fun enterSentence(sentenceId: Long) {
        if (sentenceId == workerSentenceId) return
        segment?.close()
        segment = null
        pieceFailed = false
        workerSentenceId = sentenceId
        workerTranslation = ""
    }

    private suspend fun appendStreaming(
        delta: String,
        source: String,
        sentenceId: Long,
        startedAt: Long,
        isFinal: Boolean,
        onFirstToken: () -> Unit = {},
    ) {
        val seg = segment ?: translator.openSegment().also { segment = it }
        val settled = seg.translation
        var firstToken = true
        val texts = seg.append(delta).map { pieceSoFar ->
            if (firstToken) {
                firstToken = false
                onMetric(StageMetric(StageMetric.Kind.TTFT, elapsedMs(startedAt), delta.length))
                onFirstToken()
            }
            join(settled, pieceSoFar).also { workerTranslation = it }
        }
        showStreaming(sentenceId, source, settled, isFinal, texts)
        workerTranslation = seg.translation
        onMetric(StageMetric(StageMetric.Kind.PIECE, elapsedMs(startedAt), delta.length))
    }

    /**
     * Shows one generation, [texts], as it streams, a whole word at a time.
     *
     * A sentence is translated several times over: a preview each time it
     * grows, then the final. Each one may word it differently, so a preview
     * shows only the words it shares with the generation before it. A word
     * two generations agree on is rarely taken back, and it costs the reader
     * one preview of delay. Nothing is held back from:
     *  - the first generation of a sentence, which has nothing to agree with,
     *    and which the reader is waiting for;
     *  - a piece that continues [settled] text, translated only this once;
     *  - the final, which no later generation will reword.
     *
     * Measured in docs/realtime-translation.md, "Steady captions".
     */
    private suspend fun showStreaming(
        sentenceId: Long,
        source: String,
        settled: String,
        isFinal: Boolean,
        texts: Flow<String>,
    ) {
        val previous = if (isFinal || settled.isNotEmpty()) null else previousTranslation(sentenceId)
        fun steady(text: String) = if (previous == null) text else SteadyText.agreedPrefix(text, previous)

        var generated = ""
        texts.collect { text ->
            generated = text
            show(sentenceId, source, steady(SteadyText.wholeWords(text)), settled.length, complete = false)
        }
        show(sentenceId, source, steady(generated), settled.length, complete = true)
        generatedTranslation = generated
        generatedSentenceId = sentenceId
    }

    /**
     * What an earlier generation made of this sentence, or null if this is
     * the first. One that was cut short left only what it had put on screen.
     */
    private fun previousTranslation(sentenceId: Long): String? = when (sentenceId) {
        generatedSentenceId -> generatedTranslation
        else -> synchronized(lock) { shownTranslation.takeIf { shownSentenceId == sentenceId } }
    }

    /**
     * Puts [text] on screen as the live translation of [sentenceId], unless
     * that would take words away from the reader for nothing.
     *
     * Each generation begins again at its first word, so showing it from there
     * would cut the caption down to one word and regrow it. It therefore
     * replaces what is on screen only once it is at least as long, or when it
     * is [complete] and says something else.
     *
     * Only while no later sentence has started. A worker that is behind stays
     * quiet until that sentence's final, rather than pulling the live caption
     * back to an older sentence; a sentence still on screen streams its final
     * translation.
     */
    private suspend fun show(
        sentenceId: Long,
        source: String,
        text: String,
        stableLength: Int,
        complete: Boolean,
    ) {
        synchronized(lock) {
            if (sentenceId < liveSentenceId) return
            val onScreen = if (shownSentenceId == sentenceId) shownTranslation else ""
            if (text == onScreen) return
            val contradicts = complete && !onScreen.startsWith(text)
            if (text.length < onScreen.length && !contradicts) return
            shownTranslation = text
            shownSentenceId = sentenceId
        }
        publish(TranslationState.Partial(source, text, stableLength.coerceAtMost(text.length), sentenceId))
    }

    private suspend fun publish(state: TranslationState) {
        _state.value = state
        onState(state)
    }

    private fun elapsedMs(since: Long): Long = (nanoTime() - since) / 1_000_000

    private fun join(a: String, b: String): String = when {
        a.isEmpty() -> b
        b.isEmpty() -> a
        else -> "$a $b"
    }

    private companion object {
        const val TAG = "StreamingTranslation"

        /**
         * Longest merged sentence: about two short subtitle lines in Chinese,
         * a long one in English. Long enough to clear a backlog, short enough
         * that one generation stays a couple of seconds.
         */
        const val MERGE_MAX_CHARS = 60

        /** A sentence this short is not worth a preview: its final comes soon. */
        const val PREVIEW_MIN_CHARS = 6

        /**
         * Letters a sentence must grow by before it is previewed again:
         * about a word in English, a few characters in Chinese. Bounds
         * re-translation to what changes the meaning.
         */
        const val PREVIEW_MIN_GROWTH = 4
    }
}
