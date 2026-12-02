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

/**
 * Weighted Optimal String Alignment (restricted Damerau-Levenshtein) distance.
 *
 * Costs are tuned for keyboard typo likelihood:
 * - substituting a key with a physically adjacent key is the most common typing error,
 *   so it costs less than a full substitution
 * - transposing two adjacent characters (e.g. "hte" -> "the") is the second most common
 * - insertions and deletions cost a full unit
 */
class EditDistance(private val proximity: KeyboardProximity) {

    /**
     * Computes the weighted edit distance between [a] and [b], or `null` when the distance
     * provably exceeds [maxDistance] (early exit).
     *
     * Both inputs are compared case-insensitively; callers handle case restoration separately.
     */
    fun distance(a: String, b: String, maxDistance: Double): Double? {
        val n = a.length
        val m = b.length
        if (kotlin.math.abs(n - m) > maxDistance) return null
        if (n == 0) return if (m <= maxDistance) m.toDouble() else null
        if (m == 0) return if (n <= maxDistance) n.toDouble() else null

        val sa = a.lowercase()
        val sb = b.lowercase()

        // Rolling rows: previous-previous (for transpositions), previous, current.
        var prevPrev = DoubleArray(m + 1)
        var prev = DoubleArray(m + 1)
        var curr = DoubleArray(m + 1)

        for (j in 0..m) prev[j] = j.toDouble()

        for (i in 1..n) {
            curr[0] = i.toDouble()
            val ca = sa[i - 1]
            var rowMin = curr[0]
            for (j in 1..m) {
                val cb = sb[j - 1]
                var cost = curr[j - 1] + 1.0 // deletion
                val insertion = prev[j] + 1.0
                if (insertion < cost) cost = insertion
                val substitutionCost = when {
                    ca == cb -> 0.0
                    proximity.areAdjacent(ca, cb) -> CostAdjSubstitution
                    else -> CostSubstitution
                }
                val substitution = prev[j - 1] + substitutionCost
                if (substitution < cost) cost = substitution
                if (i > 1 && j > 1 && ca == sb[j - 2] && sa[i - 2] == cb) {
                    val transposition = prevPrev[j - 2] + CostTransposition
                    if (transposition < cost) cost = transposition
                }
                curr[j] = cost
                if (cost < rowMin) rowMin = cost
            }
            if (rowMin > maxDistance) return null
            // rotate rows
            val tmp = prevPrev
            prevPrev = prev
            prev = curr
            curr = tmp
        }
        return if (prev[m] <= maxDistance) prev[m] else null
    }

    companion object {
        const val CostSubstitution = 1.0
        const val CostAdjSubstitution = 0.55
        const val CostTransposition = 0.85
        const val CostInsertion = 1.0
        const val CostDeletion = 1.0
    }
}
