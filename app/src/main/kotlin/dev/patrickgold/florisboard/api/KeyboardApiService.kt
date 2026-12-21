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

package dev.patrickgold.florisboard.api

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import dev.patrickgold.florisboard.FlorisApplication
import dev.patrickgold.florisboard.ime.keyboard3.ImeController
import dev.patrickgold.florisboard.ime.keyboard3.ImeEditor
import org.k3lp.lib.text.asK3String
import org.k3lp.model.key.K3KeyId
import org.k3lp.runtime.K3Content
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * The agent-keyboard remote API. A trusted client app (the RikkaHub agent) binds this service
 * (action [ACTION_BIND], package must be this app's applicationId) and drives the active text
 * field through the [IKeyboardApi] AIDL surface. Access is gated by the AGENT_KEYBOARD_API
 * permission declared in the manifest.
 *
 * Session model: [IKeyboardApi.connect] hands out a random session token valid for the lifetime
 * of this service instance; every other call requires it. All operations are forwarded to the
 * ImeController's emit machinery, so typed text passes the same transform/composition pipeline
 * as physical key presses.
 */
class KeyboardApiService : Service() {

    private val sessions = ConcurrentHashMap<String, Long>()

    private val stub = object : IKeyboardApi.Stub() {
        override fun connect(): String? {
            val token = newToken()
            sessions[token] = System.currentTimeMillis()
            return token
        }

        override fun getApiVersion(): Int = API_VERSION

        override fun typeText(token: String?, text: String?): Boolean = withSession(token) {
            if (text.isNullOrEmpty()) {
                false
            } else {
                controller().updateStateBlocking { emitText(text.asK3String()) }
                true
            }
        }

        override fun pressKey(token: String?, keyCode: Int): Boolean = withSession(token) {
            when (keyCode) {
                KeyEvent.KEYCODE_ENTER -> controller().updateStateBlocking { emitKeyById(K3KeyId("enter")) }
                KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL ->
                    controller().updateStateBlocking { emitKeyById(K3KeyId("bksp")) }
                KeyEvent.KEYCODE_SPACE -> controller().updateStateBlocking { emitText(" ".asK3String()) }
                else -> return false
            }
            true
        }

        override fun deleteChars(token: String?, count: Int): Boolean = withSession(token) {
            if (count <= 0) return false
            controller().updateStateBlocking { repeat(count) { emitBackspace() } }
            true
        }

        override fun clearField(token: String?): Boolean = withSession(token) {
            val editor = controller().snapshotState().editor as? ImeEditor ?: return false
            if (!editor.performSelectAll()) return false
            controller().updateStateBlocking { emitBackspace() }
            true
        }

        override fun getCurrentText(token: String?): String? = readState(token) { content ->
            content.surroundingText.textBefore +
                content.surroundingText.textSelected +
                content.surroundingText.textAfter
        }

        override fun getSelectedText(token: String?): String? = readState(token) { content ->
            content.surroundingText.textSelected
        }

        override fun getEditorInfo(token: String?): EditorInfoBundle? = readState(token) { content ->
            val info = (controller().snapshotState().editor as? ImeEditor)?.info
            val inputType = info?.base?.inputType ?: 0
            EditorInfoBundle(
                packageName = info?.base?.packageName?.toString(),
                fieldHint = info?.base?.hintText?.toString(),
                inputType = inputType,
                imeOptions = info?.base?.imeOptions ?: 0,
                isPassword = isPasswordInputType(inputType),
                isMultiLine = (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0,
                selectionStart = content.selection.start,
                selectionEnd = content.selection.end,
            )
        }

        override fun setCursorPosition(token: String?, pos: Int): Boolean = withSession(token) {
            editInputConnection { it.setSelection(pos, pos) }
        }

        override fun selectRange(token: String?, start: Int, end: Int): Boolean = withSession(token) {
            editInputConnection { it.setSelection(start, end) }
        }
    }

    override fun onBind(intent: Intent?): IBinder = stub

    override fun onDestroy() {
        sessions.clear()
        super.onDestroy()
    }

    // -- helpers -----------------------------------------------------------------------

    private fun controller(): ImeController = FlorisApplication.getHack().imeController

    private inline fun withSession(token: String?, block: () -> Boolean): Boolean {
        if (token == null || !sessions.containsKey(token)) return false
        return try {
            block()
        } catch (_: Exception) {
            false
        }
    }

    private inline fun <T> readState(token: String?, block: (K3Content) -> T?): T? {
        if (token == null || !sessions.containsKey(token)) return null
        return try {
            block(controller().snapshotState().content)
        } catch (_: Exception) {
            null
        }
    }

    private fun editInputConnection(block: (InputConnection) -> Boolean): Boolean {
        val editor = controller().snapshotState().editor as? ImeEditor ?: return false
        val ic = editor.ic.get() ?: return false
        return try {
            ic.beginBatchEdit()
            block(ic)
        } finally {
            ic.endBatchEdit()
        }
    }

    private fun isPasswordInputType(inputType: Int): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }

    private fun newToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val ACTION_BIND = "dev.patrickgold.florisboard.api.action.BIND"
        const val API_VERSION = 1
    }
}
