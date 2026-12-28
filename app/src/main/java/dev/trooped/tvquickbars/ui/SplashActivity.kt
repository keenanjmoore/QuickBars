package dev.trooped.tvquickbars.ui

import android.content.Intent
import android.graphics.drawable.Animatable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import dev.trooped.tvquickbars.R
import dev.trooped.tvquickbars.persistence.AppPrefs
import dev.trooped.tvquickbars.persistence.SavedEntitiesManager
import dev.trooped.tvquickbars.persistence.SecurePrefsManager
import dev.trooped.tvquickbars.services.HAConnectionService
import dev.trooped.tvquickbars.utils.DemoModeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * TV SplashActivity
 * Routes deep links immediately (0 ms) and accelerates warm/configured launches (~0.6 s)
 * while showing the full animated splash only during initial onboarding.
 */
class SplashActivity : ComponentActivity() {

    private var animTotalMs = 2360L
    private var lingerMs = 1500L
    private var fadeOutMs = 1200L
    private var skipSplashDelay = false

    @Volatile private var animDone = false
    @Volatile private var nextReady = false
    @Volatile private var nextActivity: Class<*>? = null
    @Volatile private var fadingOut = false
    @Volatile private var deepLinkAction: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        deepLinkAction = intent?.data?.host?.lowercase()?.takeIf { it.isNotBlank() }
        val hasUrl = !SecurePrefsManager.getHAUrl(this).isNullOrEmpty()
        if (deepLinkAction != null) {
            skipSplashDelay = true
            animDone = true
        } else if (hasUrl) {
            animTotalMs = 400L
            lingerMs = 50L
            fadeOutMs = 150L
        }

        if (!skipSplashDelay) {
            setContentView(R.layout.activity_splash)
            val logo = findViewById<ImageView>(R.id.animated_logo)
            val title = findViewById<TextView>(R.id.app_name)

            val surfaceVariantColor = ContextCompat.getColor(this, R.color.md_theme_surfaceContainerHigh)
            val surfaceColor = ContextCompat.getColor(this, R.color.md_theme_surface)
            val gradient = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    ColorUtils.setAlphaComponent(surfaceVariantColor, 240),
                    surfaceColor
                )
            )
            findViewById<View>(R.id.splash_root).background = gradient

            logo.post {
                (logo.drawable as? Animatable)?.start()
                title.animate()
                    .alpha(1f)
                    .setStartDelay(if (hasUrl) 100L else 1000L)
                    .setDuration(if (hasUrl) 250L else 900L)
                    .start()

                logo.postDelayed({
                    animDone = true
                    maybeGo()
                }, animTotalMs + lingerMs)
            }
        }

        if (!AppPrefs.hasPersistentConnectionFlag(this)) {
            AppPrefs.setPersistentConnectionEnabled(this, false)
        } else if (AppPrefs.isPersistentConnectionEnabled(this)) {
            try {
                Log.d("SplashActivity", "Starting background connection service from SplashActivity")
                val serviceIntent = Intent(applicationContext, HAConnectionService::class.java)
                ContextCompat.startForegroundService(applicationContext, serviceIntent)
            } catch (e: Exception) {
                Log.e("SplashActivity", "Failed to start background service", e)
            }
        }

        DemoModeManager.checkAndEnableDemoMode(this)

        lifecycleScope.launch {
            val next = withContext(Dispatchers.IO) { determineStartActivity() }
            nextActivity = next
            nextReady = true
            maybeGo()
        }
    }

    private fun maybeGo() {
        if (!animDone || !nextReady || nextActivity == null || fadingOut) return
        fadingOut = true

        val targetIntent = Intent(this, nextActivity).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            deepLinkAction?.let { putExtra("deep_link_action", it) }
        }

        if (skipSplashDelay) {
            startActivity(targetIntent)
            overridePendingTransition(0, 0)
            finish()
            return
        }

        val root = findViewById<View>(R.id.splash_root)
        val scrim = findViewById<View>(R.id.fade_scrim)
        scrim.setBackgroundColor(ContextCompat.getColor(this, R.color.md_theme_onPrimaryContainer_highContrast))
        root.animate().alpha(0.75f).setDuration(fadeOutMs).start()
        scrim.animate()
            .alpha(1f)
            .setDuration(fadeOutMs)
            .withEndAction {
                startActivity(targetIntent)
                overridePendingTransition(0, 0)
                finish()
            }
            .start()
    }

    private suspend fun determineStartActivity(): Class<*> {
        val url = SecurePrefsManager.getHAUrl(this@SplashActivity)
        val token = SecurePrefsManager.getHAToken(this@SplashActivity)

        return if (url.isNullOrEmpty() || token.isNullOrEmpty()) {
            OnboardingActivity::class.java
        } else {
            if (AppPrefs.isFirstTimeSetupInProgress(this@SplashActivity)) {
                EntityImporterActivity::class.java
            } else {
                val saved = SavedEntitiesManager(this@SplashActivity).loadEntities()
                if (saved.isEmpty()) {
                    AppPrefs.setFirstTimeSetupInProgress(this@SplashActivity, true)
                    EntityImporterActivity::class.java
                } else {
                    ComposeMainActivity::class.java
                }
            }
        }
    }
}
