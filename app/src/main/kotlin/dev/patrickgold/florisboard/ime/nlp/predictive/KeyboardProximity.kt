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
 * Describes the physical keyboard geometry of a layout so that substitution errors can be
 * weighted by how likely they are to be an accidental adjacent-key hit.
 *
 * Layouts are modeled as rows of keys with an optional row offset (in key widths). Two keys
 * are considered adjacent when their geometric center distance is below [adjacencyRadius].
 */
class KeyboardProximity(
    rows: List<List<Char>>,
    rowOffsets: List<Double> = List(rows.size) { 0.0 },
    private val adjacencyRadius: Double = 1.9,
) {
    private val keyPositions = buildMap {
        rows.forEachIndexed { rowIndex, row ->
            row.forEachIndexed { colIndex, key ->
                if (key !in this) {
                    put(key, (rowOffsets[rowIndex] + colIndex) to rowIndex.toDouble())
                }
            }
        }
    }

    private val neighbors: Map<Char, Set<Char>> = buildMap {
        for ((a, posA) in keyPositions) {
            this[a] = keyPositions.filterKeys { it != a }
                .filter { (_, posB) -> distance(posA, posB) <= adjacencyRadius }
                .keys
                .toSet()
        }
    }

    /** Returns true if [a] and [b] are keys directly next to each other (including diagonals). */
    fun areAdjacent(a: Char, b: Char): Boolean {
        val an = neighbors[a.lowercaseChar()] ?: return false
        return b.lowercaseChar() in an
    }

    private fun distance(a: Pair<Double, Double>, b: Pair<Double, Double>): Double {
        val dx = a.first - b.first
        val dy = a.second - b.second
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    companion object {
        /** Standard English QWERTY rows (staggered offsets like a physical keyboard). */
        val Qwerty: KeyboardProximity by lazy {
            KeyboardProximity(
                rows = listOf(
                    "qwertyuiop".toList(),
                    "asdfghjkl".toList(),
                    "zxcvbnm".toList(),
                ),
                rowOffsets = listOf(0.0, 0.5, 1.5),
            )
        }
    }
}
