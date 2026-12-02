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

package dev.patrickgold.florisboard.app.settings.localization

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.LocalNavController
import dev.patrickgold.florisboard.app.components.FlorisScreen
import dev.patrickgold.florisboard.ime.core.Subtype
import dev.patrickgold.florisboard.ime.core.subtypeManager
import dev.patrickgold.florisboard.lib.FlorisLocale
import org.florisboard.lib.compose.stringRes

/**
 * Add / edit a keyboard subtype. The list shows every language for which the
 * org.florisboard.k3.foundation extension currently ships a layout. Tapping a language
 * either adds it as a new subtype or, in edit mode, changes the edited subtype's language.
 */
@Composable
fun SubtypeEditorScreen(id: Long?) = FlorisScreen {
    title = stringRes(
        if (id == null) {
            R.string.settings__localization__subtype_add_title
        } else {
            R.string.settings__localization__subtype_edit_title
        },
    )
    iconSpaceReserved = false

    val navController = LocalNavController.current
    val context = LocalContext.current
    val subtypeManager by context.subtypeManager()

    val availableLanguages = remember {
        listOf(
            FlorisLocale.from("en", "US") to "English (QWERTY)",
            FlorisLocale.from("de", "DE") to "Deutsch (QWERTZ)",
        )
    }

    content {
        LazyColumn {
            itemsIndexed(availableLanguages) { _, (locale, label) ->
                Text(
                    text = label,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            val subtype = Subtype(
                                id = id ?: System.currentTimeMillis(),
                                primaryLocale = locale,
                                secondaryLocales = emptyList(),
                            )
                            if (id == null) {
                                subtypeManager.addSubtype(subtype)
                            } else {
                                subtypeManager.modifySubtypeWithSameId(subtype)
                            }
                            navController.popBackStack()
                        }
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                )
            }
        }
    }
}
