/*
 * Copyright (C) 2022-2025 The FlorisBoard Contributors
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

package dev.patrickgold.florisboard.ime.nlp.latin

import android.content.Context
import dev.patrickgold.florisboard.appContext
import dev.patrickgold.florisboard.ime.core.Subtype
import dev.patrickgold.florisboard.ime.nlp.PersonalLanguageModel
import dev.patrickgold.florisboard.ime.nlp.SpellingProvider
import dev.patrickgold.florisboard.ime.nlp.SpellingResult
import dev.patrickgold.florisboard.ime.nlp.SuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.SuggestionProvider
import dev.patrickgold.florisboard.ime.nlp.WordSuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.predictive.SuggestionEngine
import dev.patrickgold.florisboard.lib.devtools.flogDebug
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.florisboard.lib.android.readText
import org.florisboard.lib.kotlin.guardedByLock
import org.k3lp.runtime.K3Content

class LatinLanguageProvider(context: Context) : SpellingProvider, SuggestionProvider {
    companion object {
        // Default user ID used for all subtypes, unless otherwise specified.
        // See `ime/core/Subtype.kt` Line 210 and 211 for the default usage
        const val ProviderId = "org.florisboard.nlp.providers.latin"

        /**
         * Minimum normalized confidence for a word to be reported as a spelling error.
         */
        const val SpellingThreshold = 0.45
    }

    private val appContext by context.appContext()

    private val wordData = guardedByLock { mutableMapOf<String, Int>() }
    private val wordDataSerializer = MapSerializer(String.serializer(), Int.serializer())

    // Predictive engine built lazily from the loaded dictionary. Rebuilt whenever the dictionary
    // is (re)loaded, so user additions take effect on the next input session.
    @Volatile
    private var predictiveEngine: SuggestionEngine? = null

    override val providerId = ProviderId

    override suspend fun create() {
        // Here we initialize our provider, set up all things which are not language dependent.
    }

    override suspend fun preload(subtype: Subtype) = withContext(Dispatchers.IO) {
        // Here we have the chance to preload dictionaries and prepare a neural network for a specific language.
        // Is kept in sync with the active keyboard subtype of the user, however a new preload does not necessary mean
        // the previous language is not needed anymore (e.g. if the user constantly switches between two subtypes)

        // To read a file from the APK assets the following methods can be used:
        // appContext.assets.open()
        // appContext.assets.reader()
        // appContext.assets.bufferedReader()
        // appContext.assets.readText()
        // To copy an APK file/dir to the file system cache (appContext.cacheDir), the following methods are available:
        // appContext.assets.copy()
        // appContext.assets.copyRecursively()

        // The subtype we get here contains a lot of data, however we are only interested in subtype.primaryLocale and
        // subtype.secondaryLocales.

        wordData.withLock { wordData ->
            if (wordData.isEmpty()) {
                // Here we use readText() because the test dictionary is a json dictionary
                val rawData = appContext.assets.readText("ime/dict/data.json")
                val jsonData = Json.decodeFromString(wordDataSerializer, rawData)
                wordData.putAll(jsonData)
            }
        }
    }

    override suspend fun spell(
        subtype: Subtype,
        word: String,
        precedingWords: List<String>,
        followingWords: List<String>,
        maxSuggestionCount: Int,
        allowPossiblyOffensive: Boolean,
        isPrivateSession: Boolean,
    ): SpellingResult {
        val suggestions = suggestionEngine().suggest(word, maxSuggestionCount)
            .filter { it.confidence >= SpellingThreshold }
            .map { it.word }
        return when {
            suggestions.isEmpty() -> SpellingResult.validWord()
            else -> SpellingResult.typo(suggestions.toTypedArray())
        }
    }

    override suspend fun suggest(
        subtype: Subtype,
        content: K3Content,
        maxCandidateCount: Int,
        allowPossiblyOffensive: Boolean,
        isPrivateSession: Boolean,
    ): List<SuggestionCandidate> {
        // The word currently being composed. If the composing region is empty there is no word
        // to suggest for, so fall back to next-word suggestions from the dictionary's most
        // frequent words (capitalized when the cursor sits at a sentence start).
        val word = content.compositionText
        if (word.isNullOrBlank()) {
            val textBefore = content.surroundingText.textBefore
            val atSentenceStart = textBefore.isBlank() ||
                textBefore.trimEnd().lastOrNull() in setOf('.', '!', '?')
            // Next-word prediction: personal bigrams for the previous word take priority (they are
            // the user's own phrasings), the dictionary's most frequent words fill the remainder.
            val personal = PersonalLanguageModel.get(appContext)
            val prevWord = textBefore.trimEnd().substringAfterLast(' ', "").lowercase()
            val personalNext = if (atSentenceStart) {
                emptyList()
            } else {
                personal?.nextWords(prevWord, maxCandidateCount).orEmpty()
            }
            return buildList {
                personalNext.forEach { w ->
                    add(WordSuggestionCandidate(
                        text = w.capitalizeFirstIf(isCapitalizedWord = false),
                        confidence = 1.0,
                        isEligibleForAutoCommit = false,
                        sourceProvider = this@LatinLanguageProvider,
                    ))
                }
                if (size < maxCandidateCount) {
                    suggestionEngine().topWords(maxCandidateCount - size).forEach { s ->
                        add(WordSuggestionCandidate(
                            text = s.word.capitalizeFirstIf(atSentenceStart),
                            confidence = s.confidence,
                            isEligibleForAutoCommit = false,
                            sourceProvider = this@LatinLanguageProvider,
                        ))
                    }
                }
            }
        }

        val isCapitalized = word.first().isUpperCase()
        val probe = word.lowercase()
        val personal = PersonalLanguageModel.get(appContext)
        // Words the user types often rank above equally-likely dictionary alternatives.
        val personalBoost = personal?.let { 0.2 * minOf(1.0, it.count(probe) / 5.0) } ?: 0.0
        val engineSuggestions = suggestionEngine().suggest(word, maxCandidateCount)
            .map { suggestion ->
                if (personalBoost > 0.0) suggestion.copy(confidence = suggestion.confidence + personalBoost) else suggestion
            }
            .sortedByDescending { it.confidence }
        return buildList {
            engineSuggestions.forEach { suggestion ->
                add(WordSuggestionCandidate(
                    text = suggestion.word.capitalizeFirstIf(isCapitalized),
                    confidence = suggestion.confidence,
                    isEligibleForAutoCommit = suggestion.isEligibleForAutoCommit,
                    sourceProvider = this@LatinLanguageProvider,
                ))
            }
            // Personal vocabulary absent from the dictionary (pidgin, names, habitual spellings)
            // still deserves a slot as a low-confidence completion.
            if (personal != null && size < maxCandidateCount) {
                personal.wordsWithPrefix(probe, maxCandidateCount - size).forEach { w ->
                    if (none { it.text.toString().equals(w, ignoreCase = true) }) {
                        add(WordSuggestionCandidate(
                            text = w.capitalizeFirstIf(isCapitalized),
                            confidence = 0.3 + 0.1 * minOf(1.0, personal.count(w) / 5.0),
                            isEligibleForAutoCommit = false,
                            sourceProvider = this@LatinLanguageProvider,
                        ))
                    }
                }
            }
        }
    }

    private fun String.capitalizeFirstIf(isCapitalizedWord: Boolean): String =
        if (isCapitalizedWord) capitalizeFirst() else this

    /**
     * Returns the predictive engine for the loaded dictionary, building it on first use.
     * Rebuilt whenever the dictionary is reloaded so runtime additions are picked up.
     */
    private suspend fun suggestionEngine(): SuggestionEngine {
        predictiveEngine?.let { return it }
        val snapshot = wordData.withLock { it.toMap() }
        if (snapshot.isEmpty()) {
            // Dictionary not preloaded yet: serve a fallback engine without caching it,
            // so the real one is built as soon as the dictionary is available.
            return SuggestionEngine(snapshot)
        }
        return SuggestionEngine(snapshot).also { predictiveEngine = it }
    }

    private fun String.capitalizeFirst(): String =
        if (isEmpty()) this else replaceFirstChar { it.titlecase() }

    override suspend fun notifySuggestionAccepted(subtype: Subtype, candidate: SuggestionCandidate) {
        // We can use flogDebug, flogInfo, flogWarning and flogError for debug logging, which is a wrapper for Logcat
        flogDebug { candidate.toString() }
    }

    override suspend fun notifySuggestionReverted(subtype: Subtype, candidate: SuggestionCandidate) {
        flogDebug { candidate.toString() }
    }

    override suspend fun removeSuggestion(subtype: Subtype, candidate: SuggestionCandidate): Boolean {
        flogDebug { candidate.toString() }
        return false
    }

    override suspend fun getListOfWords(subtype: Subtype): List<String> {
        return wordData.withLock { it.keys.toList() }
    }

    override suspend fun getFrequencyForWord(subtype: Subtype, word: String): Double {
        return wordData.withLock { it.getOrDefault(word, 0) / 255.0 }
    }

    override suspend fun destroy() {
        // Here we have the chance to de-allocate memory and finish our work. However this might never be called if
        // the app process is killed (which will most likely always be the case).
    }
}
