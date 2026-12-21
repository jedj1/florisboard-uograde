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
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import dev.patrickgold.florisboard.FlorisApplication
import dev.patrickgold.florisboard.subtypeManager
import org.k3lp.lib.text.asK3String
import org.k3lp.model.key.K3KeyId

/**
 * Lightweight control surface so a trusted client app (e.g. the RikkaHub agent) can drive the
 * keyboard: type text, press keys and switch the active subtype. Access is guarded by the
 * AGENT_KEYBOARD_API permission declared in the manifest.
 *
 * Commands can be sent in two ways:
 *  - Messenger binding: bind this service (action [ACTION_BIND]) and send messages whose `what`
 *    is one of the MSG_* codes with the required extras in `msg.data`.
 *  - Started-service intents: start this service with one of the ACTION_* intents and the
 *    required extras (also works via `adb shell am startservice`).
 *
 * The command stream mirrors the IME's own emit machinery, so typed text goes through the same
 * transform/composition pipeline as physical key presses.
 */
class KeyboardApiService : Service() {

    private val worker = HandlerThread("KeyboardApiService").apply { start() }
    private val commandHandler = Handler(worker.looper)
    private val messenger = Messenger(object : Handler(worker.looper) {
        override fun handleMessage(msg: Message) {
            dispatchMessage(msg.what, msg.data)
        }
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            val what = when (intent.action) {
                ACTION_TYPE -> MSG_TYPE
                ACTION_KEY -> MSG_KEY
                ACTION_SUBTYPE_NEXT -> MSG_SUBTYPE_NEXT
                ACTION_SUBTYPE_PREV -> MSG_SUBTYPE_PREV
                else -> null
            }
            if (what != null) {
                commandHandler.post { dispatchMessage(what, intent.extras ?: Bundle.EMPTY) }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        worker.quitSafely()
        super.onDestroy()
    }

    private fun dispatchMessage(what: Int, extras: Bundle?) {
        try {
            val app = FlorisApplication.getHack()
            val controller = app.imeController
            when (what) {
                MSG_TYPE -> {
                    val text = extras?.getString(EXTRA_TEXT) ?: return
                    controller.updateStateBlocking { emitText(text.asK3String()) }
                }
                MSG_KEY -> {
                    val keyId = extras?.getString(EXTRA_KEY) ?: return
                    controller.updateStateBlocking { emitKeyById(K3KeyId(keyId)) }
                }
                MSG_SUBTYPE_NEXT -> app.subtypeManager().value.switchToNextSubtype()
                MSG_SUBTYPE_PREV -> app.subtypeManager().value.switchToPrevSubtype()
            }
        } catch (_: UninitializedPropertyAccessException) {
            // ImeController not initialized yet (no IME session created): drop the command.
        } catch (_: IllegalStateException) {
            // Ditto.
        }
    }

    companion object {
        const val ACTION_BIND = "dev.patrickgold.florisboard.api.action.BIND"
        const val ACTION_TYPE = "dev.patrickgold.florisboard.api.action.TYPE"
        const val ACTION_KEY = "dev.patrickgold.florisboard.api.action.KEY"
        const val ACTION_SUBTYPE_NEXT = "dev.patrickgold.florisboard.api.action.SUBTYPE_NEXT"
        const val ACTION_SUBTYPE_PREV = "dev.patrickgold.florisboard.api.action.SUBTYPE_PREV"

        const val MSG_TYPE = 1
        const val MSG_KEY = 2
        const val MSG_SUBTYPE_NEXT = 3
        const val MSG_SUBTYPE_PREV = 4

        const val EXTRA_TEXT = "text"
        const val EXTRA_KEY = "key"
    }
}
