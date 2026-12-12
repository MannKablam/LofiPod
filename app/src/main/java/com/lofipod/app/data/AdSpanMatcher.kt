package com.lofipod.app.data

import com.lofipod.app.audio.AudioFingerprint

/**
 * Cross-episode shared-audio matcher: given two episodes' fingerprint
 * token streams ([AudioFingerprint], one byte per 100 ms), find the
 * stretches that occur VERBATIM in both. Produced sponsor reads,
 * promos, and theme music repeat across a feed's episodes; interviews
 * and sermons never do — so shared stretches are precisely-bounded
 * skippable sections, the exact spans the >| button wants.
 *
 * Method (validated offline 2026-07-17 against real canon audio; the
 * pipeline found NTWAF's repeated 138 s intro sponsor block and 29 s
 * mid-roll across independently encoded episodes, matched nothing
 * between different shows, and matched only the show theme between
 * Compelled episodes):
 *   - [SHINGLE] consecutive tokens (1.2 s) packed into a 60-bit key;
 *   - episode B's shingles hashed; A's probed against the index;
 *   - hits voted into 2 s offset-delta bins — dynamic ad insertion
 *     places the same ad at different offsets per episode, and each
 *     shared instance produces its own offset peak;
 *   - bins with enough hits are split into runs (gap ≤ [RUN_GAP_MS]),
 *     runs ≥ [MIN_SEG_MS] become spans in BOTH episodes;
 *   - per-episode overlapping spans merge.
 *
 * Pure function, no I/O — the repository owns partner discovery and
 * persistence.
 *
 * **Bounded memory (v0.11.6).** The first version indexed B in a
 * `HashMap<Long, MutableList<Int>>` and collected every vote as an
 * `IntArray(2)` in boxed lists: ~100+ bytes per shingle of B, ~40 per
 * vote — and votes are the product of a key's occurrence counts in A
 * and B. Digital silence tokenizes to all zeros, so two episodes with a
 * few minutes of silence each (padding, a dead-air intro, an ad slot
 * left empty) produced millions of votes: tens of MB of short-lived
 * garbage on a phone that is playing audio, i.e. GC pauses right next
 * to the audio thread. Now:
 *   - the index is two primitive arrays (an open-addressing table of
 *     keys -> first occurrence, chained through a per-position next
 *     array), about 20 bytes per shingle;
 *   - the all-zero key (silence) is never indexed — silence is not
 *     shared CONTENT, and the run logic already bridges short gaps;
 *   - "stop-word" keys occurring more than [MAX_KEY_OCCURRENCES] times
 *     in B are dropped — a shingle that repeats that often is a
 *     stationary signal (a tone, a steady bed), not a verbatim
 *     segment, and its votes scatter over every offset bin anyway;
 *   - votes are packed `(i shl 32) or j` into per-bin primitive
 *     growable arrays, with a global ceiling of [MAX_TOTAL_VOTES]
 *     (4 MB) after which probing stops.
 * Matching semantics are unchanged for real shared segments: each bin's
 * votes are still visited in ascending (i, j) order — the order the old
 * stable sort-by-i produced — and the run / span logic is identical.
 */
object AdSpanMatcher {

    const val SHINGLE = 12
    private const val HOP_MS = AudioFingerprint.HOP_MS
    private const val OFFSET_BIN_MS = 2_000L
    private const val MIN_SEG_MS = 12_000L
    private const val RUN_GAP_MS = 4_000L

    /** Fraction of a minimum segment's shingles that must match for its
     *  offset bin to be considered at all — tolerant of token dropout
     *  at splice seams and codec variance. */
    private const val VOTE_FRACTION = 0.25

    /** Occurrences in B above which a shingle key is a stop-word. A real
     *  shared segment appears in B once per insertion — a handful of
     *  times at most, even with an ad re-inserted at every break. */
    private const val MAX_KEY_OCCURRENCES = 64

    /** Global vote ceiling (8 bytes each). Far above any real pair — a
     *  wholly identical two-hour re-upload is ~72k votes. */
    private const val MAX_TOTAL_VOTES = 500_000

    data class SpanMs(val startMs: Long, val endMs: Long)

    class MatchResult(val inA: List<SpanMs>, val inB: List<SpanMs>)

    /** Minimal growable LongArray for one offset bin's votes. */
    private class VoteList {
        var data = LongArray(16)
        var size = 0
        fun add(v: Long) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }
    }

    fun match(tokensA: ByteArray, tokensB: ByteArray): MatchResult {
        val na = tokensA.size - SHINGLE + 1
        val nb = tokensB.size - SHINGLE + 1
        if (na <= 0 || nb <= 0) return MatchResult(emptyList(), emptyList())

        val mask = (1L shl (5 * SHINGLE)) - 1L

        // B's shingle keys by start position (rolling 5-bit pack).
        val keysB = LongArray(nb)
        var key = 0L
        for (j in 0 until tokensB.size) {
            key = ((key shl 5) or (tokensB[j].toLong() and 0x1FL)) and mask
            if (j >= SHINGLE - 1) keysB[j - SHINGLE + 1] = key
        }

        // Index B: open addressing, key 0 doubles as the empty marker
        // (the all-zero key is never indexed). Positions are inserted
        // from the END so each chain, walked head -> next, visits
        // positions in ascending order — the old list order.
        var cap = Integer.highestOneBit((nb * 2).coerceAtLeast(16))
        if (cap < nb * 2) cap = cap shl 1
        val slotMask = cap - 1
        val slotKey = LongArray(cap)
        val slotHead = IntArray(cap)
        val slotCount = IntArray(cap)
        val next = IntArray(nb)
        for (j in nb - 1 downTo 0) {
            val k = keysB[j]
            if (k == 0L) continue
            var s = slotOf(k, slotMask)
            while (slotKey[s] != 0L && slotKey[s] != k) s = (s + 1) and slotMask
            if (slotKey[s] == 0L) {
                slotKey[s] = k
                slotHead[s] = j
                slotCount[s] = 1
                next[j] = -1
            } else {
                next[j] = slotHead[s]
                slotHead[s] = j
                slotCount[s]++
            }
        }

        // Probe A; vote (i - j) offset bins.
        val votes = HashMap<Long, VoteList>()
        var totalVotes = 0
        key = 0L
        probe@ for (t in 0 until tokensA.size) {
            key = ((key shl 5) or (tokensA[t].toLong() and 0x1FL)) and mask
            if (t < SHINGLE - 1) continue
            if (key == 0L) continue
            val i = t - SHINGLE + 1
            var s = slotOf(key, slotMask)
            while (slotKey[s] != 0L && slotKey[s] != key) s = (s + 1) and slotMask
            if (slotKey[s] == 0L) continue
            if (slotCount[s] > MAX_KEY_OCCURRENCES) continue
            var j = slotHead[s]
            while (j >= 0) {
                if (totalVotes >= MAX_TOTAL_VOTES) break@probe
                val bin = Math.floorDiv((i - j) * HOP_MS, OFFSET_BIN_MS)
                votes.getOrPut(bin) { VoteList() }.add((i.toLong() shl 32) or j.toLong())
                totalVotes++
                j = next[j]
            }
        }

        val minHits = (MIN_SEG_MS / HOP_MS * VOTE_FRACTION).toInt()
        val gapHops = (RUN_GAP_MS / HOP_MS).toInt()
        val minSegHops = (MIN_SEG_MS / HOP_MS).toInt()

        val spansA = ArrayList<SpanMs>()
        val spansB = ArrayList<SpanMs>()
        for (bin in votes.values) {
            val n = bin.size
            if (n < minHits) continue
            // Appended in ascending i (A is probed front to back) and, per
            // i, ascending j (chains are ascending) — already sorted.
            val pairs = bin.data
            var runStart = 0
            for (p in 1..n) {
                val broke = p == n ||
                    voteI(pairs[p]) - voteI(pairs[p - 1]) > gapHops
                if (!broke) continue
                val first = pairs[runStart]
                val last = pairs[p - 1]
                if (voteI(last) - voteI(first) >= minSegHops) {
                    spansA.add(SpanMs(
                        voteI(first) * HOP_MS,
                        (voteI(last) + SHINGLE) * HOP_MS,
                    ))
                    spansB.add(SpanMs(
                        voteJ(first) * HOP_MS,
                        (voteJ(last) + SHINGLE) * HOP_MS,
                    ))
                }
                runStart = p
            }
        }
        return MatchResult(mergeSpans(spansA), mergeSpans(spansB))
    }

    private fun voteI(v: Long): Int = (v ushr 32).toInt()
    private fun voteJ(v: Long): Int = (v and 0xFFFFFFFFL).toInt()

    /** Fibonacci hash of a shingle key into the table. */
    private fun slotOf(k: Long, slotMask: Int): Int =
        ((k * -0x61c8864680b583ebL) ushr 32).toInt() and slotMask

    /** Sort + merge overlapping/adjacent (≤2 s apart) spans. */
    fun mergeSpans(spans: List<SpanMs>): List<SpanMs> {
        if (spans.size <= 1) return spans
        val sorted = spans.sortedBy { it.startMs }
        val out = ArrayList<SpanMs>()
        var cur = sorted[0]
        for (k in 1 until sorted.size) {
            val s = sorted[k]
            cur = if (s.startMs <= cur.endMs + 2_000L) {
                SpanMs(cur.startMs, maxOf(cur.endMs, s.endMs))
            } else {
                out.add(cur)
                s
            }
        }
        out.add(cur)
        return out
    }
}
