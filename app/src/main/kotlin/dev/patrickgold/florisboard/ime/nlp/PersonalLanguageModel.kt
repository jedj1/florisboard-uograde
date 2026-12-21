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

package dev.patrickgold.florisboard.ime.nlp

import android.content.Context
import java.io.DataInputStream
import java.io.File

/**
 * Personal language model: word unigram frequencies and bigram next-word tables trained offline
 * from the user's own writing, delivered as a small binary the user imports onto the device. The
 * file is NOT part of the repo or the APK; it is loaded at runtime from the app's internal or
 * external files dir. When absent every query is a no-op, so the keyboard behaves exactly like
 * upstream without it.
 *
 * Binary format (little-endian):
 *   magic "FLPLM\0", version u8=1,
 *   wordCount u32, then wordCount entries of (utf8len u8, utf8 bytes, count u32) sorted by count desc,
 *   bigramCount u32, then bigramCount entries of (w1 u32, w2 u32, count u32),
 *   with all bigrams of a given w1 contiguous and ordered by count desc.
 */
class PersonalLanguageModel private constructor(
    private val words: List<String>,
    private val counts: IntArray,
    private val wordIndex: Map<String, Int>,
    private val bigrams: Map<Int, Map<Int, Int>>,
    val loadedFrom: File,
) {
    val wordCount: Int get() = words.size

    /** Usage count of [word] in the personal corpus, or 0. */
    fun count(word: String): Int = wordIndex[word.lowercase()]?.let { counts[it] } ?: 0

    /** Next words previously seen after [previous], most frequent first, at most [limit]. */
    fun nextWords(previous: String, limit: Int): List<String> {
        if (previous.isEmpty() || limit <= 0) return emptyList()
        val w1 = wordIndex[previous.lowercase()] ?: return emptyList()
        return bigrams[w1]?.keys?.take(limit).orEmpty().map { words[it] }
    }

    /** Personal vocabulary entries starting with [prefix] (excluding the prefix itself). */
    fun wordsWithPrefix(prefix: String, limit: Int): List<String> {
        if (prefix.isEmpty() || limit <= 0) return emptyList()
        return words.asSequence()
            .filter { it != prefix && it.startsWith(prefix) }
            .take(limit)
            .toList()
    }

    companion object {
        private const val MAGIC = "FLPLM\0"
        private const val VERSION = 1
        private const val MODEL_FILE_NAME = "personal_lm.bin"

        @Volatile
        private var cached: Pair<Long, PersonalLanguageModel>? = null

        /** Returns the model from filesDir/personal_lm.bin or externalFilesDir/personal_lm.bin, or null. */
        fun get(context: Context): PersonalLanguageModel? {
            val file = File(context.filesDir, MODEL_FILE_NAME)
                .takeIf { it.exists() && it.length() > 0L }
                ?: File(context.getExternalFilesDir(null), MODEL_FILE_NAME)
                    .takeIf { it.exists() && it.length() > 0L }
                ?: return null
            val stamp = file.lastModified()
            cached?.takeIf { it.first == stamp }?.let { return it.second }
            return runCatching { load(file) }.getOrNull()?.also { cached = stamp to it }
        }

        private fun load(file: File): PersonalLanguageModel {
            DataInputStream(file.inputStream().buffered()).use { d ->
                val magic = ByteArray(MAGIC.length).also { d.readFully(it) }.toString(Charsets.UTF_8)
                check(magic == MAGIC) { "Not a personal language model file" }
                val version = d.readByte().toInt()
                check(version == VERSION) { "Unsupported personal model version: $version" }

                val wordCount = d.readInt()
                val words = ArrayList<String>(wordCount)
                val counts = IntArray(wordCount)
                val index = HashMap<String, Int>(wordCount * 2)
                repeat(wordCount) { i ->
                    val len = d.readUnsignedByte()
                    val buf = ByteArray(len).also { d.readFully(it) }
                    val w = String(buf, Charsets.UTF_8)
                    val c = d.readInt()
                    words.add(w)
                    counts[i] = c
                    index[w] = i
                }

                val bigramCount = d.readInt()
                val bigrams = HashMap<Int, MutableMap<Int, Int>>(1024)
                repeat(bigramCount) {
                    val a = d.readInt()
                    val b = d.readInt()
                    val c = d.readInt()
                    bigrams.getOrPut(a) { LinkedHashMap() }[b] = c
                }
                return PersonalLanguageModel(words, counts, index, bigrams, file)
            }
        }
    }
}
