/*
 * Copyright (C) 2026 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.ime.nlp.predictive

import kotlin.math.log10

/**
 * A single predictive-text result: a completion (word that extends the typed prefix) or a
 * correction (word that is close but not a prefix of what was typed).
 *
 * @property word        The candidate word, in its dictionary case.
 * @property confidence  0..1 relevance score used for ordering and auto-commit gating.
 * @property isExact     True when [word] equals the typed word.
 * @property isCompletion True when [word] starts with the typed word (prefix).
 */
data class Suggestion(
    val word: String,
    val confidence: Double,
    val isExact: Boolean = false,
    val isCompletion: Boolean = false,
    val isEligibleForAutoCommit: Boolean = false,
    val distance: Double = 0.0,
)

/**
 * Pure predictive-text / autocorrect engine for a single locale.
 *
 * Scoring model: a candidate's confidence is its log-scaled dictionary frequency minus a
 * penalty proportional to the weighted edit distance between the candidate and the word the
 * user is typing. Corrections (transpositions, adjacent-key hits, deletions/insertions) are
 * thereby preferred when they are both close and common, while rare or distant words lose.
 *
 * The engine is immutable: all dictionary data is captured at construction, so [suggest] is
 * safe to call concurrently from any coroutine.
 */
class SuggestionEngine(
    dictionary: Map<String, Int>,
    private val proximity: KeyboardProximity = KeyboardProximity.Qwerty,
) {
    private data class Entry(val word: String, val logFreq: Double)

    private val entries: Map<String, Entry> = buildMap {
        val base = if (dictionary.isEmpty()) FallbackWords else dictionary
        for ((word, freq) in base) {
            val w = word.lowercase()
            if (w.isBlank()) continue
            put(w, Entry(w, log10((freq.coerceIn(1, 255) + 1).toDouble())))
        }
        for ((word, freq) in FallbackWords) {
            putIfAbsent(word, Entry(word, log10((freq + 1).toDouble())))
        }
    }

    /** Highest raw log-frequency present, used to normalize confidence into 0..1. */
    private val maxLogFreq: Double = entries.values.maxOf { it.logFreq }

    private val editDistance = EditDistance(proximity)

    private fun normalized(raw: Double): Double = (raw / maxLogFreq).coerceIn(0.0, 1.0)

    /**
     * Produces up to [maxCount] suggestions for the current composing [rawQuery], best first.
     * Confidence values are normalized to 0..1 (1.0 only for an exact dictionary match).
     *
     * Ranking is tiered: exact matches first, then completions of the typed prefix, then
     * corrections — within each tier candidates are ordered by confidence. This keeps
     * "wor" -> "world" ahead of a frequent-but-distant correction like "of".
     */
    fun suggest(rawQuery: String, maxCount: Int = 8): List<Suggestion> {
        val query = rawQuery.lowercase()
        if (query.isEmpty()) return emptyList()

        val exact = entries[query]
        val scored = ArrayList<Suggestion>(maxCount * 2)

        if (exact != null) {
            scored.add(Suggestion(exact.word, confidence = 1.0, isExact = true))
        }

        for ((_, e) in entries) {
            if (e.word == query) continue
            val isCompletion = e.word.length > query.length && e.word.startsWith(query)
            val d = when {
                isCompletion -> 0.0
                else -> editDistance.distance(query, e.word, maxDistance = MaxCorrectionDistance) ?: continue
            }
            val raw = e.logFreq - if (isCompletion) CompletionPenalty else CorrectionPenalty * d
            scored.add(Suggestion(e.word, normalized(raw), isCompletion = isCompletion, distance = d))
        }

        val ranked = scored.distinctBy { it.word }
            .sortedWith(
                compareByDescending<Suggestion> { it.isExact }
                    .thenByDescending { it.isCompletion }
                    .thenByDescending { it.confidence },
            )
            .take(maxCount)

        // Auto-commit: best non-exact suggestion, gated on length, a single edit op and a clear
        // margin over the exact word's score, so we never fight the user on an intentional
        // short/rare word, an acronym or anything containing digits.
        val exactConfidence = exact?.let { normalized(it.logFreq) } ?: 0.0
        val auto = ranked.firstOrNull { c ->
            !c.isExact &&
                rawQuery.length >= AutoCommitMinWordLength &&
                c.distance <= MaxAutoCommitDistance &&
                rawQuery.none { it.isDigit() } &&
                rawQuery.drop(1).none { it.isUpperCase() } &&
                c.confidence >= exactConfidence + AutoCommitMargin
        }
        return ranked.map { c -> c.copy(isEligibleForAutoCommit = c === auto) }
    }

    /**
     * The most frequent dictionary words, best first. Used as next-word suggestions when no
     * word is currently being composed (unigram dictionary: no bigram context available).
     */
    fun topWords(maxCount: Int): List<Suggestion> {
        return entries.values.sortedByDescending { it.logFreq }
            .take(maxCount)
            .map { Suggestion(it.word, normalized(it.logFreq), isExact = true) }
    }

    companion object {
        /** Maximum weighted edit distance at which we treat a non-prefix word as a correction. */
        const val MaxCorrectionDistance = 1.35
        /** Frequency penalty per unit of weighted edit distance. */
        const val CorrectionPenalty = 1.1
        /** Small flat penalty for completions so exact words outrank pure extensions. */
        const val CompletionPenalty = 0.4
        /** Minimum typed-word length before we consider auto-correcting it. */
        const val AutoCommitMinWordLength = 3
        /** Confidence must exceed the exact word's by this margin (normalized 0..1) to auto-commit. */
        const val AutoCommitMargin = 0.25
        /** Only auto-commit corrections that are a single keyboard edit away (sub/adjacent/transposition/insert/delete). */
        const val MaxAutoCommitDistance = 1.05

        private val FallbackWords = mapOf(
            "a" to 6, "an" to 5, "and" to 5, "are" to 5, "as" to 5, "at" to 5, "be" to 5,
            "but" to 5, "by" to 5, "for" to 5, "from" to 5, "has" to 5, "have" to 5,
            "i" to 5, "in" to 5, "is" to 5, "it" to 5, "not" to 5, "of" to 5, "on" to 5,
            "or" to 5, "so" to 5, "that" to 5, "the" to 5, "to" to 5, "was" to 5,
            "we" to 5, "you" to 5, "he" to 5, "she" to 5, "this" to 4, "with" to 4,
            "her" to 4, "his" to 4, "they" to 4, "will" to 4, "would" to 4,
        )
    }
}