package dev.trooped.tvquickbars

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import dev.trooped.tvquickbars.camera.CameraPipController
import dev.trooped.tvquickbars.data.AppIdProvider
import dev.trooped.tvquickbars.persistence.AppPrefs
import dev.trooped.tvquickbars.persistence.SavedEntitiesManager
import dev.trooped.tvquickbars.utils.DemoModeManager
import dev.trooped.tvquickbars.utils.SecureStore
import dev.trooped.tvquickbars.utils.SharedHttpClients
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application class that provides global context access, asynchronously warms up
 * credential storage, HTTP pools, and entity cache off the main thread, and configures
 * a RAM-bounded Coil ImageLoader tuned for 2 GB Android TV devices.
 */
class QuickBarsApp : Application(), ImageLoaderFactory {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this

        appScope.launch {
            AppPrefs.ensureShowToastOnEntityTriggerDefault(this@QuickBarsApp)
            AppIdProvider.ensure(applicationContext)

            try {
                SecureStore.migrateFromOldPrefsIfNeeded(this@QuickBarsApp)
            } catch (e: Exception) {
                android.util.Log.e("QuickBarsApp", "Credential migration failed", e)
            }

            // Warm up keystore + dual-cache URL/Token off main thread to avoid cold-boot ANR
            SecureStore.getHAUrlAsync(this@QuickBarsApp)
            SecureStore.getHATokenAsync(this@QuickBarsApp)
            SharedHttpClients.base
            SavedEntitiesManager(this@QuickBarsApp).loadEntities()

            if (AppPrefs.isPersistentConnectionEnabled(this@QuickBarsApp)) {
                AppPrefs.setBootReceiverEnabled(this@QuickBarsApp, true)
            }
            DemoModeManager.checkAndEnableDemoMode(this@QuickBarsApp)
        }
    }

    override fun newImageLoader(): ImageLoader {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val isLowRamTv = (am?.isLowRamDevice == true) ||
            (mi.totalMem in 1..(2300L * 1024L * 1024L))

        val memBytes = if (isLowRamTv) 8 * 1024 * 1024 else 16 * 1024 * 1024
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizeBytes(memBytes)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(16L * 1024L * 1024L)
                    .build()
            }
            .allowRgb565(isLowRamTv)
            .crossfade(false)
            .okHttpClient { SharedHttpClients.mediaFetch }
            .build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            CameraPipController.clearPrefetchedSnapshots()
        }
    }

    companion object {
        private lateinit var instance: QuickBarsApp

        var showToastOnEntityTrigger: Boolean
            get() = AppPrefs.isShowToastOnEntityTriggerEnabled(instance.applicationContext)
            set(value) = AppPrefs.setShowToastOnEntityTriggerEnabled(instance.applicationContext, value)

        fun getAppContext(): Context = instance.applicationContext
    }
}
