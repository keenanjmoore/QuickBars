package dev.antigravity.shieldlocator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service that connects to the bonded NVIDIA SHIELD Remote over BLE GATT
 * (`00002000`/`00002001-b89b-11e5-9912-ba0be0483c18`) and sends `CMD_IDENTIFY` (0x45).
 * Keeps the GATT link warm briefly after `start` so an immediate `stop` completes in <20 ms.
 */
class LocateService : Service() {

    private lateinit var locator: ShieldBleLocator
    private val mainHandler = Handler(Looper.getMainLooper())
    private val maxLifetimeRunnable = Runnable {
        Log.i(TAG, "Max service lifetime reached; cleaning up")
        locator.close()
        stopSelf()
    }

    override fun onCreate() {
        super.onCreate()
        locator = ShieldBleLocator(applicationContext) {
            mainHandler.removeCallbacks(maxLifetimeRunnable)
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        val mode = intent?.getStringExtra("mode")?.lowercase(Locale.US) ?: "start"
        val mac = intent?.getStringExtra("mac")
        mainHandler.removeCallbacks(maxLifetimeRunnable)
        mainHandler.postDelayed(maxLifetimeRunnable, MAX_LIFETIME_MS)
        locator.execute(startBeep = (mode != "stop"), targetMac = mac)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(maxLifetimeRunnable)
        locator.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Remote Locator",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Remote Locator")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notif,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        const val TAG = "ShieldLocator"
        private const val CHANNEL_ID = "shield_remote_locator"
        private const val NOTIF_ID = 1001
        private const val MAX_LIFETIME_MS = 16_000L
    }
}

private class ShieldBleLocator(
    private val appContext: Context,
    private val onFinished: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val txSeq = AtomicInteger(1)

    private var gatt: BluetoothGatt? = null
    private var inChar: BluetoothGattCharacteristic? = null
    private var outChar: BluetoothGattCharacteristic? = null
    private var currentDevice: BluetoothDevice? = null

    private var pendingStartBeep: Boolean = true
    private var ackOrWriteDone: Boolean = false
    private var writeRetriesRemaining: Int = 0
    private var reconnectAttempted: Boolean = false
    private var ready: Boolean = false

    private val shutdownRunnable = Runnable {
        close()
        onFinished()
    }

    private val retryWriteRunnable = Runnable {
        if (!ackOrWriteDone && writeRetriesRemaining > 0) {
            writeRetriesRemaining--
            sendIdentify(pendingStartBeep, "retry")
        }
    }

    fun execute(startBeep: Boolean, targetMac: String?) {
        mainHandler.removeCallbacks(shutdownRunnable)
        mainHandler.removeCallbacks(retryWriteRunnable)

        val dev = findTargetDevice(targetMac)
        if (dev == null) {
            Log.e(LocateService.TAG, "No bonded NVIDIA SHIELD Remote found (targetMac=$targetMac)")
            mainHandler.postDelayed(shutdownRunnable, 200L)
            return
        }

        val modeLabel = if (startBeep) "start" else "stop"
        val devName = runCatching { dev.name }.getOrNull() ?: "unknown"
        Log.i(LocateService.TAG, "TARGET_DEVICE name=$devName addr=${dev.address} mode=$modeLabel")

        pendingStartBeep = startBeep
        ackOrWriteDone = false
        writeRetriesRemaining = 2

        val existingGatt = gatt
        val existingOut = outChar
        if (existingGatt != null && currentDevice?.address == dev.address) {
            if (existingOut != null && ready) {
                Log.i(LocateService.TAG, "Reusing warm GATT connection for $modeLabel")
                sendIdentify(startBeep, "warm")
                scheduleKeepAliveOrStop(startBeep)
                return
            } else {
                Log.i(LocateService.TAG, "Updated in-flight GATT target mode=$modeLabel")
                return
            }
        }

        closeGattOnly()
        currentDevice = dev
        reconnectAttempted = false
        connectFresh(dev)
    }

    private fun findTargetDevice(targetMac: String?): BluetoothDevice? {
        val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return null
        val adapter: BluetoothAdapter = bm.adapter ?: return null
        val bonded = try {
            adapter.bondedDevices
        } catch (se: SecurityException) {
            Log.e(LocateService.TAG, "Missing BLUETOOTH_CONNECT permission", se)
            return null
        } ?: return null

        if (!targetMac.isNullOrBlank()) {
            bonded.firstOrNull { it.address.equals(targetMac.trim(), ignoreCase = true) }?.let { return it }
        }
        return bonded.firstOrNull { dev ->
            val name = runCatching { dev.name }.getOrNull()
            ShieldBleProtocol.matchesShieldRemoteName(name)
        }
    }

    private fun connectFresh(dev: BluetoothDevice) {
        try {
            ready = false
            inChar = null
            outChar = null
            Log.i(LocateService.TAG, "Connecting GATT TRANSPORT_LE to ${dev.address}")
            gatt = dev.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (se: SecurityException) {
            Log.e(LocateService.TAG, "SecurityException on connectGatt", se)
            mainHandler.postDelayed(shutdownRunnable, 200L)
        }
    }

    private fun scheduleKeepAliveOrStop(startBeep: Boolean) {
        mainHandler.removeCallbacks(shutdownRunnable)
        val delayMs = if (startBeep) WARM_HOLD_AFTER_START_MS else STOP_SETTLE_MS
        mainHandler.postDelayed(shutdownRunnable, delayMs)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Log.i(LocateService.TAG, "GATT_CONN_STATE status=$status newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                try {
                    val ok = gatt.discoverServices()
                    Log.i(LocateService.TAG, "discoverServices started=$ok")
                } catch (se: SecurityException) {
                    Log.e(LocateService.TAG, "SecurityException on discoverServices", se)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                ready = false
                inChar = null
                outChar = null
                if (!ackOrWriteDone && !reconnectAttempted && currentDevice != null) {
                    reconnectAttempted = true
                    val dev = currentDevice!!
                    mainHandler.post {
                        closeGattOnly()
                        connectFresh(dev)
                    }
                } else if (!ackOrWriteDone) {
                    mainHandler.postDelayed(shutdownRunnable, 200L)
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            var foundIn: BluetoothGattCharacteristic? = null
            var foundOut: BluetoothGattCharacteristic? = null
            for (svc in gatt.services) {
                for (ch in svc.characteristics) {
                    when (ch.uuid.toString().lowercase(Locale.US)) {
                        ShieldBleProtocol.IN_CHAR_UUID -> foundIn = ch
                        ShieldBleProtocol.OUT_CHAR_UUID -> foundOut = ch
                    }
                }
            }
            inChar = foundIn
            outChar = foundOut
            Log.i(
                LocateService.TAG,
                "SERVICES_DISCOVERED status=$status inFound=${foundIn != null} outFound=${foundOut != null}"
            )
            if (status != BluetoothGatt.GATT_SUCCESS || foundIn == null || foundOut == null) {
                mainHandler.postDelayed(shutdownRunnable, 250L)
                return
            }

            try {
                gatt.setCharacteristicNotification(foundIn, true)
                val cccd = foundIn.getDescriptor(UUID.fromString(ShieldBleProtocol.CCCD_UUID))
                if (cccd != null) {
                    val wrote = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                            BluetoothGatt.GATT_SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        run {
                            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            gatt.writeDescriptor(cccd)
                        }
                    }
                    Log.i(LocateService.TAG, "CCCD_WRITE_INIT started=$wrote")
                    if (!wrote) {
                        ready = true
                        sendIdentify(pendingStartBeep, "cccd-fallback")
                        scheduleKeepAliveOrStop(pendingStartBeep)
                    }
                } else {
                    ready = true
                    sendIdentify(pendingStartBeep, "no-cccd")
                    scheduleKeepAliveOrStop(pendingStartBeep)
                }
            } catch (se: SecurityException) {
                Log.e(LocateService.TAG, "SecurityException enabling notifications", se)
                mainHandler.postDelayed(shutdownRunnable, 200L)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            Log.i(LocateService.TAG, "CCCD_WRITTEN status=$status")
            inChar?.let {
                runCatching { gatt.setCharacteristicNotification(it, true) }
            }
            ready = true
            sendIdentify(pendingStartBeep, "cccd-ok")
            scheduleKeepAliveOrStop(pendingStartBeep)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            Log.i(LocateService.TAG, "CHAR_WRITE_CB status=$status uuid=${characteristic.uuid}")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                ackOrWriteDone = true
                mainHandler.removeCallbacks(retryWriteRunnable)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            val bytes = characteristic.value ?: ByteArray(0)
            logRemoteAck(bytes)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            logRemoteAck(value)
        }
    }

    private fun logRemoteAck(bytes: ByteArray) {
        val hex = bytes.joinToString("") { "%02x".format(it) }
        Log.i(LocateService.TAG, "REMOTE_ACK bytes=$hex")
        ackOrWriteDone = true
        mainHandler.removeCallbacks(retryWriteRunnable)
    }

    private fun sendIdentify(startBeep: Boolean, origin: String) {
        val g = gatt ?: return
        val ch = outChar ?: return
        val nextId = ((txSeq.getAndIncrement() - 1) % 127 + 1).toByte()
        val pkt = ShieldBleProtocol.buildIdentifyPacket(startBeep, nextId)
        val modeLabel = if (startBeep) "start" else "stop"
        try {
            val writeOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val writeType = ch.writeType
                g.writeCharacteristic(ch, pkt, writeType) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    ch.value = pkt
                    g.writeCharacteristic(ch)
                }
            }
            Log.i(
                LocateService.TAG,
                "IDENTIFY_WRITE mode=$modeLabel origin=$origin tx=${nextId.toInt()} ok=$writeOk"
            )
            if (!ackOrWriteDone && writeRetriesRemaining > 0) {
                mainHandler.removeCallbacks(retryWriteRunnable)
                mainHandler.postDelayed(retryWriteRunnable, RETRY_WRITE_DELAY_MS)
            }
        } catch (se: SecurityException) {
            Log.e(LocateService.TAG, "SecurityException writing identify packet", se)
        }
    }

    fun close() {
        mainHandler.removeCallbacks(shutdownRunnable)
        mainHandler.removeCallbacks(retryWriteRunnable)
        closeGattOnly()
        currentDevice = null
    }

    private fun closeGattOnly() {
        ready = false
        inChar = null
        outChar = null
        val g = gatt
        gatt = null
        if (g != null) {
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
    }

    companion object {
        private const val WARM_HOLD_AFTER_START_MS = 14_000L
        private const val STOP_SETTLE_MS = 400L
        private const val RETRY_WRITE_DELAY_MS = 650L
    }
}
