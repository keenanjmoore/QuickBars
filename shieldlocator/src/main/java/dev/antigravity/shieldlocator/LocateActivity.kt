package dev.antigravity.shieldlocator

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Invisible trampoline Activity (`Theme.NoDisplay`) invocable over ADB (`am start`)
 * to trigger or silence the bonded NVIDIA SHIELD Remote without stealing focus or waking UI.
 */
class LocateActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dispatchLocate(intent)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchLocate(intent)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun dispatchLocate(src: Intent?) {
        val mode = src?.getStringExtra("mode")?.lowercase() ?: "start"
        val mac = src?.getStringExtra("mac")
        val svcIntent = Intent(this, LocateService::class.java).apply {
            putExtra("mode", mode)
            if (!mac.isNullOrBlank()) {
                putExtra("mac", mac)
            }
        }
        runCatching {
            startForegroundService(svcIntent)
        }.onFailure {
            runCatching { startService(svcIntent) }
        }
    }
}
