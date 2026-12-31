package dev.trooped.tvquickbars.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import dev.trooped.tvquickbars.background.BackgroundHaConnectionManager
import dev.trooped.tvquickbars.data.AppIdProvider
import dev.trooped.tvquickbars.data.EntityItem
import dev.trooped.tvquickbars.persistence.AppPrefs
import dev.trooped.tvquickbars.persistence.SavedEntitiesManager
import dev.trooped.tvquickbars.services.HAConnectionService
import dev.trooped.tvquickbars.utils.SecureStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Headless ADB provisioning receiver (protected by `android.permission.DUMP`).
 * Applies Home Assistant credentials, stable App ID, device alias, seed entity,
 * and persistent background service state, then restarts the HA WebSocket manager.
 */
class AdbProvisionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_ADB_PROVISION) return

        val haUrl = intent.getStringExtra(EXTRA_HA_URL)?.trim()
        val haToken = intent.getStringExtra(EXTRA_HA_TOKEN)?.trim()
        val appId = intent.getStringExtra(EXTRA_APP_ID)?.trim()
        val deviceAlias = intent.getStringExtra(EXTRA_DEVICE_ALIAS)?.trim()
        val seedEntityId = intent.getStringExtra(EXTRA_SEED_ENTITY_ID)?.trim()
        val seedEntityName = intent.getStringExtra(EXTRA_SEED_ENTITY_NAME)?.trim()
        val persistent = intent.getBooleanExtra(EXTRA_PERSISTENT, true)

        val pendingResult = goAsync()
        val appCtx = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!appId.isNullOrBlank()) {
                    runCatching { AppIdProvider.set(appCtx, appId) }
                        .onFailure { Log.w(TAG, "Ignoring invalid app_id '$appId': ${it.message}") }
                }
                if (!haUrl.isNullOrBlank()) {
                    SecureStore.setHAUrlAsync(appCtx, haUrl)
                }
                if (!haToken.isNullOrBlank()) {
                    SecureStore.setHATokenAsync(appCtx, haToken)
                }
                if (!deviceAlias.isNullOrBlank()) {
                    AppPrefs.setHaDeviceAlias(appCtx, deviceAlias)
                }
                if (!seedEntityId.isNullOrBlank()) {
                    val mgr = SavedEntitiesManager(appCtx)
                    val existing = mgr.loadEntities()
                    if (existing.none { it.id == seedEntityId }) {
                        mgr.saveEntity(
                            EntityItem(
                                id = seedEntityId,
                                friendlyName = seedEntityName.orEmpty().ifEmpty { seedEntityId },
                                category = seedEntityId.substringBefore('.'),
                                isSaved = true
                            )
                        )
                    }
                }

                AppPrefs.setFirstTimeSetupInProgress(appCtx, false)
                AppPrefs.setLastSeenVersion(appCtx, AppPrefs.getCurrentAppVersion(appCtx))
                AppPrefs.setPersistentConnectionEnabled(appCtx, persistent)

                val credsOrIdChanged = !appId.isNullOrBlank() || !haUrl.isNullOrBlank() || !haToken.isNullOrBlank()
                if (BackgroundHaConnectionManager.isRunning() && (credsOrIdChanged || !persistent)) {
                    BackgroundHaConnectionManager.stop()
                }
                if (persistent) {
                    try {
                        val svc = Intent(appCtx, HAConnectionService::class.java)
                        ContextCompat.startForegroundService(appCtx, svc)
                    } catch (t: Throwable) {
                        Log.w(TAG, "startForegroundService failed, starting manager directly: ${t.message}")
                        BackgroundHaConnectionManager.start(appCtx)
                    }
                }

                Log.i(
                    TAG,
                    "Provisioned appId=${AppIdProvider.get(appCtx)} url=${haUrl ?: "<unchanged>"} " +
                        "alias=${deviceAlias ?: "<unchanged>"} persistent=$persistent hasToken=${!haToken.isNullOrBlank()}"
                )
            } catch (t: Throwable) {
                Log.e(TAG, "ADB provisioning failed: ${t.message}", t)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AdbProvision"
        const val ACTION_ADB_PROVISION = "dev.trooped.tvquickbars.ADB_PROVISION"
        const val EXTRA_HA_URL = "ha_url"
        const val EXTRA_HA_TOKEN = "ha_token"
        const val EXTRA_APP_ID = "app_id"
        const val EXTRA_DEVICE_ALIAS = "device_alias"
        const val EXTRA_SEED_ENTITY_ID = "seed_entity_id"
        const val EXTRA_SEED_ENTITY_NAME = "seed_entity_name"
        const val EXTRA_PERSISTENT = "persistent"
    }
}
