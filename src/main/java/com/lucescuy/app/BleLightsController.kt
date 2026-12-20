package com.lucescuy.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import java.util.ArrayDeque
import java.util.UUID

enum class BleConnectionState {
    DISCONNECTED,
    SCANNING,
    CONNECTED
}

data class LightsState(
    val kitchenOn: Boolean = false,
    val livingOn: Boolean = false,
    val light3On: Boolean = false
)

object BleSpec {
    const val DEVICE_NAME = "Luces-Cuy"
    val SERVICE_UUID: UUID = UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b")
    val CHARACTERISTIC_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // Comandos UTF-8 exactos del ESP32-S3
    const val CMD_KITCHEN_ON = "1:1"
    const val CMD_KITCHEN_OFF = "1:0"
    const val CMD_KITCHEN_TOGGLE = "1:T"

    const val CMD_LIVING_ON = "2:1"
    const val CMD_LIVING_OFF = "2:0"
    const val CMD_LIVING_TOGGLE = "2:T"

    const val CMD_LIGHT3_ON = "3:1"
    const val CMD_LIGHT3_OFF = "3:0"
    const val CMD_LIGHT3_TOGGLE = "3:T"

    const val CMD_ALL_ON = "ALL:1"
    const val CMD_ALL_OFF = "ALL:0"
    const val CMD_QUERY_STATUS = "?"

    const val INACTIVITY_TIMEOUT_MS = 60_000L
    const val SCAN_TIMEOUT_MS = 12_000L
    const val CONNECT_TIMEOUT_MS = 10_000L
    const val OP_WATCHDOG_MS = 1_500L
    const val POST_WRITE_SYNC_DELAY_MS = 400L
}

class BleLightsController(
    context: Context,
    private val onConnectionStateChanged: (BleConnectionState) -> Unit,
    private val onLightsStateChanged: (LightsState) -> Unit,
    private val onIssueDetected: () -> Unit
) {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private var activeScanner: BluetoothLeScanner? = null
    private var isScanning = false
    private var bluetoothGatt: BluetoothGatt? = null
    private var lightsCharacteristic: BluetoothGattCharacteristic? = null

    var connectionState: BleConnectionState = BleConnectionState.DISCONNECTED
        private set

    var lightsState: LightsState = LightsState()
        private set

    private sealed class GattOp {
        object EnableNotifications : GattOp()
        data class WriteUtf8(val command: String) : GattOp()
        object ReadCharacteristic : GattOp()
    }

    private val opQueue = ArrayDeque<GattOp>()
    private var isOpInProgress = false

    private val inactivityRunnable = Runnable {
        // Libera el cupo BLE tras 60 segundos sin interacción para otros usuarios
        releaseBleSlot()
    }

    private val scanTimeoutRunnable = Runnable {
        if (isScanning) {
            stopScanInternal()
            updateConnectionState(BleConnectionState.DISCONNECTED)
            onIssueDetected()
        }
    }

    private val connectTimeoutRunnable = Runnable {
        if (connectionState == BleConnectionState.SCANNING) {
            releaseBleSlot()
        }
    }

    private val opWatchdogRunnable = Runnable {
        completeCurrentOp()
    }

    private val postWriteSyncRunnable = Runnable {
        if (connectionState == BleConnectionState.CONNECTED) {
            enqueueOp(GattOp.WriteUtf8(BleSpec.CMD_QUERY_STATUS))
            enqueueOp(GattOp.ReadCharacteristic)
        }
    }

    fun isBleSupported(): Boolean =
        bluetoothAdapter != null &&
            appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    fun isLocationEnabledForLegacyScan(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return true
        val locationManager =
            appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            locationManager.isLocationEnabled
        } else {
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    fun hasRequiredPermissions(): Boolean {
        return requiredPermissions().all { perm ->
            ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * Reinicia el temporizador de 60 s de inactividad cada vez que el usuario interactúa.
     */
    fun notifyUserInteraction() {
        mainHandler.removeCallbacks(inactivityRunnable)
        if (connectionState != BleConnectionState.DISCONNECTED) {
            mainHandler.postDelayed(inactivityRunnable, BleSpec.INACTIVITY_TIMEOUT_MS)
        }
    }

    /**
     * Inicia o fuerza la reconexión al ESP32-S3 "Luces-Cuy".
     */
    @SuppressLint("MissingPermission")
    fun connectOrReconnect() {
        if (!isBleSupported() || !hasRequiredPermissions() || !isBluetoothEnabled()) {
            releaseBleSlot()
            onIssueDetected()
            return
        }
        if (!isLocationEnabledForLegacyScan()) {
            releaseBleSlot()
            onIssueDetected()
            return
        }

        // Cerrar cualquier sesión previa antes de abrir una nueva
        cleanupCurrentSessionWithoutCallback()

        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            updateConnectionState(BleConnectionState.DISCONNECTED)
            onIssueDetected()
            return
        }

        updateConnectionState(BleConnectionState.SCANNING)
        notifyUserInteraction()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        activeScanner = scanner
        isScanning = true
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        mainHandler.postDelayed(scanTimeoutRunnable, BleSpec.SCAN_TIMEOUT_MS)

        runCatching {
            scanner.startScan(null, settings, scanCallback)
        }.onFailure {
            isScanning = false
            activeScanner = null
            mainHandler.removeCallbacks(scanTimeoutRunnable)
            updateConnectionState(BleConnectionState.DISCONNECTED)
            onIssueDetected()
        }
    }

    /**
     * Desconecta limpiamente el GATT (disconnect + close) para liberar de inmediato
     * uno de los 3 cupos simultáneos del ESP32-S3.
     */
    @SuppressLint("MissingPermission")
    fun releaseBleSlot() {
        cleanupCurrentSessionWithoutCallback()
        updateConnectionState(BleConnectionState.DISCONNECTED)
    }

    @SuppressLint("MissingPermission")
    private fun cleanupCurrentSessionWithoutCallback() {
        mainHandler.removeCallbacks(inactivityRunnable)
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        mainHandler.removeCallbacks(opWatchdogRunnable)
        mainHandler.removeCallbacks(postWriteSyncRunnable)

        stopScanInternal()

        opQueue.clear()
        isOpInProgress = false
        lightsCharacteristic = null

        val gattToClose = bluetoothGatt
        bluetoothGatt = null
        if (gattToClose != null) {
            if (hasConnectPermission()) {
                runCatching { gattToClose.disconnect() }
            }
            mainHandler.postDelayed({
                runCatching { gattToClose.close() }
            }, 200L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        val scanner = activeScanner
        activeScanner = null
        if (isScanning) {
            isScanning = false
            if (scanner != null && hasScanPermission() && isBluetoothEnabled()) {
                runCatching { scanner.stopScan(scanCallback) }
            }
        }
    }

    // Acciones de control de luces (envían comandos UTF-8 exactos)
    fun toggleChannel(channel: Int): Boolean {
        val cmd = when (channel) {
            1 -> BleSpec.CMD_KITCHEN_TOGGLE
            2 -> BleSpec.CMD_LIVING_TOGGLE
            3 -> BleSpec.CMD_LIGHT3_TOGGLE
            else -> return false
        }
        return sendCommand(cmd)
    }

    fun setChannelState(channel: Int, turnOn: Boolean): Boolean {
        val cmd = when (channel) {
            1 -> if (turnOn) BleSpec.CMD_KITCHEN_ON else BleSpec.CMD_KITCHEN_OFF
            2 -> if (turnOn) BleSpec.CMD_LIVING_ON else BleSpec.CMD_LIVING_OFF
            3 -> if (turnOn) BleSpec.CMD_LIGHT3_ON else BleSpec.CMD_LIGHT3_OFF
            else -> return false
        }
        return sendCommand(cmd)
    }

    fun turnAllOn(): Boolean = sendCommand(BleSpec.CMD_ALL_ON)

    fun turnAllOff(): Boolean = sendCommand(BleSpec.CMD_ALL_OFF)

    fun requestCurrentStatus(): Boolean = sendCommand(BleSpec.CMD_QUERY_STATUS)

    private fun sendCommand(command: String): Boolean {
        notifyUserInteraction()
        if (connectionState != BleConnectionState.CONNECTED ||
            bluetoothGatt == null ||
            lightsCharacteristic == null
        ) {
            return false
        }
        enqueueOp(GattOp.WriteUtf8(command))
        if (command != BleSpec.CMD_QUERY_STATUS) {
            // Respaldo de sincronización por si la notificación tarda o se pierde
            mainHandler.removeCallbacks(postWriteSyncRunnable)
            mainHandler.postDelayed(postWriteSyncRunnable, BleSpec.POST_WRITE_SYNC_DELAY_MS)
        }
        return true
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val advertisedName = result.scanRecord?.deviceName
            val deviceName = if (hasConnectPermission()) runCatching { device.name }.getOrNull() else null
            val hasTargetService = result.scanRecord?.serviceUuids
                ?.contains(ParcelUuid(BleSpec.SERVICE_UUID)) == true

            val isMatch = deviceName == BleSpec.DEVICE_NAME ||
                advertisedName == BleSpec.DEVICE_NAME ||
                hasTargetService

            if (!isMatch) return

            mainHandler.post {
                if (!isScanning) return@post
                stopScanInternal()
                connectToDevice(device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            mainHandler.post {
                stopScanInternal()
                updateConnectionState(BleConnectionState.DISCONNECTED)
                onIssueDetected()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        if (!hasConnectPermission()) {
            updateConnectionState(BleConnectionState.DISCONNECTED)
            onIssueDetected()
            return
        }
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        mainHandler.postDelayed(connectTimeoutRunnable, BleSpec.CONNECT_TIMEOUT_MS)

        bluetoothGatt = runCatching {
            device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()

        if (bluetoothGatt == null) {
            mainHandler.removeCallbacks(connectTimeoutRunnable)
            updateConnectionState(BleConnectionState.DISCONNECTED)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post {
                if (gatt !== bluetoothGatt) {
                    runCatching { gatt.close() }
                    return@post
                }

                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    val started = runCatching { gatt.discoverServices() }.getOrDefault(false)
                    if (!started) {
                        releaseBleSlot()
                    }
                } else {
                    mainHandler.removeCallbacks(connectTimeoutRunnable)
                    mainHandler.removeCallbacks(inactivityRunnable)
                    mainHandler.removeCallbacks(opWatchdogRunnable)
                    mainHandler.removeCallbacks(postWriteSyncRunnable)
                    opQueue.clear()
                    isOpInProgress = false
                    lightsCharacteristic = null
                    bluetoothGatt = null
                    runCatching { gatt.close() }
                    updateConnectionState(BleConnectionState.DISCONNECTED)
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                mainHandler.removeCallbacks(connectTimeoutRunnable)

                if (status != BluetoothGatt.GATT_SUCCESS) {
                    releaseBleSlot()
                    return@post
                }

                val service = gatt.getService(BleSpec.SERVICE_UUID)
                val characteristic = service?.getCharacteristic(BleSpec.CHARACTERISTIC_UUID)
                if (characteristic == null) {
                    releaseBleSlot()
                    return@post
                }

                lightsCharacteristic = characteristic
                opQueue.clear()
                isOpInProgress = false

                updateConnectionState(BleConnectionState.CONNECTED)
                notifyUserInteraction()

                // 1) Activar notificaciones en CCCD, 2) solicitar estado "?" y 3) leer característica
                enqueueOp(GattOp.EnableNotifications)
                enqueueOp(GattOp.WriteUtf8(BleSpec.CMD_QUERY_STATUS))
                enqueueOp(GattOp.ReadCharacteristic)
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                completeCurrentOp()
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                completeCurrentOp()
            }
        }

        // Android 13+ (API 33+)
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS &&
                    characteristic.uuid == BleSpec.CHARACTERISTIC_UUID
                ) {
                    handleIncomingPayload(value)
                }
                completeCurrentOp()
            }
        }

        // Android 8 a 12 (API 26 a 32)
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            val bytes = characteristic.value?.clone()
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS &&
                    characteristic.uuid == BleSpec.CHARACTERISTIC_UUID
                ) {
                    handleIncomingPayload(bytes)
                }
                completeCurrentOp()
            }
        }

        // Android 13+ (API 33+)
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid != BleSpec.CHARACTERISTIC_UUID) return
            val bytes = value.clone()
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                handleIncomingPayload(bytes)
            }
        }

        // Android 8 a 12 (API 26 a 32)
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            if (characteristic.uuid != BleSpec.CHARACTERISTIC_UUID) return
            val bytes = characteristic.value?.clone()
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                handleIncomingPayload(bytes)
            }
        }
    }

    private fun enqueueOp(op: GattOp) {
        opQueue.addLast(op)
        processNextOp()
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun processNextOp() {
        if (isOpInProgress || opQueue.isEmpty()) return
        val gatt = bluetoothGatt
        val characteristic = lightsCharacteristic
        if (gatt == null || characteristic == null || !hasConnectPermission()) {
            opQueue.clear()
            isOpInProgress = false
            return
        }

        val op = opQueue.removeFirst()
        isOpInProgress = true
        mainHandler.removeCallbacks(opWatchdogRunnable)
        mainHandler.postDelayed(opWatchdogRunnable, BleSpec.OP_WATCHDOG_MS)

        val started: Boolean = when (op) {
            is GattOp.EnableNotifications -> {
                gatt.setCharacteristicNotification(characteristic, true)
                val descriptor = characteristic.getDescriptor(BleSpec.CCCD_UUID)
                if (descriptor == null) {
                    false
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(
                        descriptor,
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    ) == BluetoothStatusCodes.SUCCESS
                } else {
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    gatt.writeDescriptor(descriptor)
                }
            }

            is GattOp.WriteUtf8 -> {
                val payload = op.command.toByteArray(Charsets.UTF_8)
                val props = characteristic.properties
                val writeType = if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(
                        characteristic,
                        payload,
                        writeType
                    ) == BluetoothStatusCodes.SUCCESS
                } else {
                    characteristic.writeType = writeType
                    characteristic.value = payload
                    gatt.writeCharacteristic(characteristic)
                }
            }

            is GattOp.ReadCharacteristic -> {
                val canRead = (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0
                if (canRead) gatt.readCharacteristic(characteristic) else false
            }
        }

        if (!started) {
            completeCurrentOp()
        }
    }

    private fun completeCurrentOp() {
        mainHandler.removeCallbacks(opWatchdogRunnable)
        isOpInProgress = false
        processNextOp()
    }

    private fun handleIncomingPayload(bytes: ByteArray?) {
        val parsed = parseStatusPayload(bytes) ?: return
        mainHandler.removeCallbacks(postWriteSyncRunnable)
        lightsState = parsed
        onLightsStateChanged(parsed)
    }

    private fun parseStatusPayload(bytes: ByteArray?): LightsState? {
        if (bytes == null || bytes.isEmpty()) return null
        val text = bytes.toString(Charsets.UTF_8)
            .trim { it <= ' ' || it == '\u0000' }
        if (!text.startsWith("S:", ignoreCase = true)) return null

        val parts = text.substring(2).split(",")
        if (parts.size < 3) return null

        val c1 = parts[0].trim()
        val c2 = parts[1].trim()
        val c3 = parts[2].trim()
        if ((c1 != "0" && c1 != "1") || (c2 != "0" && c2 != "1") || (c3 != "0" && c3 != "1")) {
            return null
        }

        return LightsState(
            kitchenOn = c1 == "1",
            livingOn = c2 == "1",
            light3On = c3 == "1"
        )
    }

    private fun updateConnectionState(newState: BleConnectionState) {
        if (connectionState == newState) return
        connectionState = newState
        if (newState == BleConnectionState.DISCONNECTED) {
            mainHandler.removeCallbacks(inactivityRunnable)
        }
        onConnectionStateChanged(newState)
    }
}
