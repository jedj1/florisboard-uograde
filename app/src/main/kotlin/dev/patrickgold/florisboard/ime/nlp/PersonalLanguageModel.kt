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
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap

/**
 * Personal language model: word unigram frequencies and bigram next-word tables.
 *
 * Two sources are merged at query time:
 *  - the **base** model, trained offline from the user's own writing and imported as a binary
 *    (never shipped in the repo or the APK),
 *  - the **learned** overlay, grown continuously on-device by [learn] as the user commits words
 *    while typing, and persisted atomically to its own file (same FLPLM binary format).
 *
 * When neither file exists every query is a no-op, so the keyboard behaves exactly like upstream.
 *
 * Binary format (little-endian):
 *   magic "FLPLM\0", version u8=1,
 *   wordCount u32, then wordCount entries of (utf8len u8, utf8 bytes, count u32) sorted by count desc,
 *   bigramCount u32, then bigramCount entries of (w1 u32, w2 u32, count u32).
 */
class PersonalLanguageModel private constructor(
    baseWords: List<Pair<String, Int>>,
    baseBigrams: List<Triple<String, String, Int>>,
    learnedWords: List<Pair<String, Int>>,
    learnedBigrams: List<Triple<String, String, Int>>,
    private val learnedFile: File?,
) {
    /** Merged unigram view: word -> count. */
    private val uni = ConcurrentHashMap<String, Int>()

    /** Merged bigram view: w1 -> (w2 -> count). */
    private val bi = ConcurrentHashMap<String, MutableMap<String, Int>>()

    /** Learned-only state, the source of truth for [persist]. */
    private val learnedUni = ConcurrentHashMap<String, Int>()
    private val learnedBi = ConcurrentHashMap<String, MutableMap<String, Int>>()

    init {
        baseWords.forEach { (w, c) -> uni.merge(w, c, Int::plus) }
        baseBigrams.forEach { (a, b, c) -> bi.getOrPut(a) { ConcurrentHashMap() }.merge(b, c, Int::plus) }
        learnedWords.forEach { (w, c) -> uni.merge(w, c, Int::plus) }
        learnedBigrams.forEach { (a, b, c) -> bi.getOrPut(a) { ConcurrentHashMap() }.merge(b, c, Int::plus) }
        learnedWords.forEach { (w, c) -> learnedUni[w] = c }
        learnedBigrams.forEach { (a, b, c) -> learnedBi.getOrPut(a) { ConcurrentHashMap() }[b] = c }
    }

    val wordCount: Int get() = uni.size

    /** Usage count of [word] in base + learned state, or 0. */
    fun count(word: String): Int = uni[word.lowercase()] ?: 0

    /** Next words previously seen after [previous], most frequent first, at most [limit]. */
    fun nextWords(previous: String, limit: Int): List<String> {
        if (previous.isEmpty() || limit <= 0) return emptyList()
        val w1 = previous.lowercase()
        val base = bi[w1]
        val learned = learnedBi[w1]
        if (base.isNullOrEmpty() && learned.isNullOrEmpty()) return emptyList()
        val combined = HashMap<String, Int>(8)
        base?.forEach { (w, c) -> combined[w] = c }
        learned?.forEach { (w, c) -> combined.merge(w, c, Int::plus) }
        return combined.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }
    }

    /** Vocabulary entries starting with [prefix] (excluding the prefix itself). */
    fun wordsWithPrefix(prefix: String, limit: Int): List<String> {
        if (prefix.isEmpty() || limit <= 0) return emptyList()
        return uni.keys.asSequence()
            .filter { it != prefix && it.startsWith(prefix) }
            .take(limit)
            .toList()
    }

    /**
     * Records that the user committed [word] (previously [previousWord], if any). Thread-safe and
     * cheap; the on-disk update is debounced onto a background thread.
     */
    fun learn(word: String, previousWord: String?) {
        if (word.isEmpty() || word.length > MAX_WORD_LENGTH) return
        synchronized(persistLock) {
            learnedUni.merge(word.lowercase(), 1, Int::plus)
            uni.merge(word.lowercase(), 1, Int::plus)
            if (!previousWord.isNullOrEmpty()) {
                val p = previousWord.lowercase()
                learnedBi.getOrPut(p) { ConcurrentHashMap() }.merge(word.lowercase(), 1, Int::plus)
                bi.getOrPut(p) { ConcurrentHashMap() }.merge(word.lowercase(), 1, Int::plus)
            }
            dirtyCount++
            val now = System.currentTimeMillis()
            if (dirtyCount >= PERSIST_EVERY_COMMITS || now - lastPersistMs >= PERSIST_EVERY_MS) {
                schedulePersistLocked()
            }
        }
    }

    private fun schedulePersistLocked() {
        if (persistScheduled) return
        persistScheduled = true
        persistExecutor.execute {
            try {
                val snapshot: Pair<Map<String, Int>, Map<String, Map<String, Int>>>
                synchronized(persistLock) {
                    snapshot = learnedUni.toMap() to learnedBi.mapValues { it.value.toMap() }
                    dirtyCount = 0
                    lastPersistMs = System.currentTimeMillis()
                    persistScheduled = false
                }
                persistSnapshot(snapshot.first, snapshot.second, learnedFile ?: return@execute)
            } catch (_: Exception) {
                // Persistence is best-effort; the in-memory state keeps working.
            }
        }
    }

    private fun persistSnapshot(words: Map<String, Int>, bigrams: Map<String, Map<String, Int>>, target: File) {
        val vocab = words.entries.sortedByDescending { it.value }.map { it.key }
        val index = HashMap<String, Int>(vocab.size * 2)
        vocab.forEachIndexed { i, w -> index[w] = i }
        val tmp = File(target.parentFile, target.name + ".tmp")
        DataOutputStream(tmp.outputStream().buffered()).use { d ->
            d.write(MAGIC.toByteArray(Charsets.US_ASCII))
            d.writeByte(VERSION)
            d.writeInt(vocab.size)
            vocab.forEach { w ->
                val wb = w.toByteArray(Charsets.UTF_8)
                d.writeByte(wb.size)
                d.write(wb)
                d.writeInt(words.getValue(w))
            }
            val entries = bigrams.flatMap { (a, m) -> m.map { (b, c) -> Triple(a, b, c) } }
            d.writeInt(entries.size)
            entries.forEach { (a, b, c) ->
                d.writeInt(index.getValue(a))
                d.writeInt(index.getValue(b))
                d.writeInt(c)
            }
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    companion object {
        private const val MAGIC = "FLPLM\u0000"
        private const val VERSION = 1
        private const val MODEL_FILE_NAME = "personal_lm.bin"
        private const val LEARNED_FILE_NAME = "personal_lm_learned.bin"
        private const val MAX_WORD_LENGTH = 64
        private const val PERSIST_EVERY_COMMITS = 20
        private const val PERSIST_EVERY_MS = 30_000L

        private val persistExecutor = Executors.newSingleThreadExecutor()
        private val persistLock = Any()
        private var dirtyCount = 0
        private var lastPersistMs = 0L
        private var persistScheduled = false

        @Volatile
        private var cached: Pair<Long, PersonalLanguageModel>? = null

        /**
         * Returns the model merged from filesDir/externalFilesDir personal_lm.bin and the learned
         * overlay personal_lm_learned.bin, or null when neither exists. Reloads automatically when
         * either file changes on disk.
         */
        fun get(context: Context): PersonalLanguageModel? {
            val base = File(context.filesDir, MODEL_FILE_NAME)
                .takeIf { it.exists() && it.length() > 0L }
                ?: File(context.getExternalFilesDir(null), MODEL_FILE_NAME)
                    .takeIf { it.exists() && it.length() > 0L }
            val learned = File(context.filesDir, LEARNED_FILE_NAME)
                .takeIf { it.exists() && it.length() > 0L }
            if (base == null && learned == null) return null
            val stamp = maxOf(base?.lastModified() ?: 0L, learned?.lastModified() ?: 0L)
            cached?.takeIf { it.first == stamp }?.let { return it.second }
            val model = runCatching { load(base, learned) }.getOrNull()?.also { cached = stamp to it }
            return model
        }

        private fun parse(file: File): Pair<List<Pair<String, Int>>, List<Triple<String, String, Int>>> {
            DataInputStream(file.inputStream().buffered()).use { d ->
                val magic = ByteArray(MAGIC.length).also { d.readFully(it) }.toString(Charsets.US_ASCII)
                check(magic == MAGIC) { "Not a personal language model file" }
                val version = d.readByte().toInt()
                check(version == VERSION) { "Unsupported personal model version: $version" }

                val wordCount = d.readInt()
                val words = ArrayList<Pair<String, Int>>(wordCount)
                repeat(wordCount) {
                    val len = d.readUnsignedByte()
                    val buf = ByteArray(len).also { d.readFully(it) }
                    words.add(String(buf, Charsets.UTF_8) to d.readInt())
                }
                val bigramCount = d.readInt()
                val bigrams = ArrayList<Triple<String, String, Int>>(bigramCount)
                repeat(bigramCount) {
                    val a = d.readInt()
                    val b = d.readInt()
                    val c = d.readInt()
                    val wa = words.getOrNull(a)?.first
                    val wb = words.getOrNull(b)?.first
                    if (wa != null && wb != null) {
                        bigrams.add(Triple(wa, wb, c))
                    }
                }
                return words to bigrams
            }
        }

        private fun load(base: File?, learned: File?): PersonalLanguageModel {
            val (bw, bb) = base?.let {
                runCatching { parse(it) }
                    .getOrDefault(emptyList<Pair<String, Int>>() to emptyList<Triple<String, String, Int>>())
            } ?: (emptyList<Pair<String, Int>>() to emptyList())
            val (lw, lb) = learned?.let {
                runCatching { parse(it) }
                    .getOrDefault(emptyList<Pair<String, Int>>() to emptyList<Triple<String, String, Int>>())
            } ?: (emptyList<Pair<String, Int>>() to emptyList())
            return PersonalLanguageModel(bw, bb, lw, lb, learned)
        }
    }
}
