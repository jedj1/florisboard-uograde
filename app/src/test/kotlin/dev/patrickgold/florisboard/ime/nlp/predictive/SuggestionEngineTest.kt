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

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe

class SuggestionEngineTest : FunSpec({

    val dictionary = mapOf(
        "the" to 255, "of" to 254, "to" to 254, "and" to 254, "a" to 254, "i" to 254,
        "is" to 254, "in" to 254, "world" to 200, "word" to 150, "work" to 140,
        "were" to 120, "where" to 110, "them" to 100, "there" to 95, "hello" to 90,
        "write" to 90, "help" to 80, "right" to 80, "type" to 70, "light" to 70,
        "night" to 65, "worm" to 60, "how" to 60, "typed" to 60, "wrong" to 60,
        "here" to 55, "tight" to 55, "worth" to 55, "your" to 40, "you" to 40,
        "trick" to 50, "tried" to 45,
    )
    val engine = SuggestionEngine(dictionary)

    test("exact word ranks first with full confidence and no auto-commit") {
        val suggestions = engine.suggest("the")
        val top = suggestions.first()
        top.word shouldBe "the"
        top.isExact shouldBe true
        top.confidence shouldBe 1.0
        suggestions.none { it.isEligibleForAutoCommit } shouldBe true
    }

    test("transposed hte corrects to the") {
        val top = engine.suggest("hte").first()
        top.word shouldBe "the"
        top.isEligibleForAutoCommit shouldBe true
    }

    test("transposed teh corrects to the") {
        engine.suggest("teh").first().word shouldBe "the"
    }

    test("adjacent-key typo tpe corrects to the") {
        engine.suggest("tpe").first().word shouldBe "the"
    }

    test("transposed wrold corrects to world") {
        engine.suggest("wrold").first().word shouldBe "world"
    }

    test("deletion typo wrod corrects to word") {
        engine.suggest("wrod").first().word shouldBe "word"
    }

    test("transposed rigth corrects to right") {
        engine.suggest("rigth").first().word shouldBe "right"
    }

    test("prefix query wo completes to world") {
        val top = engine.suggest("wo").first()
        top.word shouldBe "world"
        top.isCompletion shouldBe true
    }

    test("short words are never auto-committed") {
        engine.suggest("go").none { it.isEligibleForAutoCommit } shouldBe true
        engine.suggest("an").none { it.isEligibleForAutoCommit } shouldBe true
    }

    test("word with no close dictionary match yields nothing") {
        engine.suggest("mispel").shouldBeEmpty()
    }

    test("completions rank above more frequent corrections") {
        val e = SuggestionEngine(mapOf("ax" to 255, "abc" to 3))
        val top = e.suggest("ab").first()
        top.word shouldBe "abc"
        top.isCompletion shouldBe true
    }

    test("two-edit corrections are never auto-committed") {
        // gjs -> his is two adjacent-key substitutions (1.1 weighted distance)
        engine.suggest("gjs").none { it.isEligibleForAutoCommit } shouldBe true
    }

    test("queries with digits are never auto-committed") {
        engine.suggest("w2rd").none { it.isEligibleForAutoCommit } shouldBe true
    }

    test("mixed-case queries are never auto-committed") {
        // iPhone-style words: uppercase beyond the first letter
        engine.suggest("WOod").none { it.isEligibleForAutoCommit } shouldBe true
        // A capitalized typo is still corrected (case restored by the provider)
        engine.suggest("Wrod").first().word shouldBe "word"
    }

    test("topWords returns the most frequent words") {
        engine.topWords(3).map { it.word } shouldBe listOf("the", "of", "to")
    }
})
