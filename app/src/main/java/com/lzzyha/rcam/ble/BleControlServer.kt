package com.lzzyha.rcam.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.lzzyha.rcam.node.NodeState
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * GATT peripheral that lets a WeChat mini program (or any BLE central) control the camera.
 *
 * Only control and metadata travel over BLE; photos, videos and the live preview are fetched
 * over the node's HTTP server, because BLE tops out around 1 kB/s.
 */
@SuppressLint("MissingPermission")
class BleControlServer(
    private val context: Context,
    private val protocol: BleProtocol,
) {

    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter get() = manager?.adapter

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var eventChar: BluetoothGattCharacteristic? = null

    private val worker = Executors.newSingleThreadExecutor()
    private val sessions = ConcurrentHashMap<String, BleProtocol.Session>()
    private val notifyEnabled = CopyOnWriteArraySet<String>()
    private val connecting = AtomicBoolean(false)

    @Volatile
    private var lastEvent: String = "ST {}"

    var isRunning: Boolean = false
        private set

    var lastError: String = ""
        private set

    fun canRun(): Boolean {
        val a = adapter ?: return false
        if (!a.isEnabled) {
            lastError = "蓝牙未开启"
            return false
        }
        if (!a.isMultipleAdvertisementSupported) {
            lastError = "本机不支持 BLE 外设广播"
            return false
        }
        if (!hasPermissions()) {
            lastError = "缺少蓝牙权限"
            return false
        }
        return true
    }

    fun start(): Boolean {
        if (isRunning) return true
        if (!canRun()) {
            Log.w(TAG, "ble start refused: $lastError")
            return false
        }
        val server = manager?.openGattServer(context, serverCallback)
        if (server == null) {
            lastError = "无法创建 GATT 服务"
            return false
        }

        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val command = BluetoothGattCharacteristic(
            COMMAND_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val event = BluetoothGattCharacteristic(
            EVENT_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        event.addDescriptor(
            BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            ),
        )
        service.addCharacteristic(command)
        service.addCharacteristic(event)

        if (!server.addService(service)) {
            server.close()
            lastError = "注册 GATT 服务失败"
            return false
        }
        gattServer = server
        eventChar = event
        startAdvertising()
        isRunning = true
        lastError = ""
        Log.i(TAG, "BLE control ready as $SERVICE_UUID")
        return true
    }

    fun stop() {
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        advertiser = null
        runCatching { gattServer?.close() }
        gattServer = null
        eventChar = null
        notifyEnabled.clear()
        sessions.clear()
        publishRemote()
        runCatching { worker.shutdownNow() }
        isRunning = false
    }

    private fun startAdvertising() {
        val adv = adapter?.bluetoothLeAdvertiser ?: run {
            lastError = "系统未提供 BLE 广播"
            return
        }
        advertiser = adv
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()
        runCatching { adv.startAdvertising(settings, data, scanResponse, advertiseCallback) }
            .onFailure {
                lastError = "广播启动失败：${it.message}"
                Log.w(TAG, lastError)
            }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            Log.i(TAG, "advertising started")
        }

        override fun onStartFailure(errorCode: Int) {
            lastError = "广播失败码 $errorCode"
            Log.w(TAG, lastError)
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                sessions[device.address] = BleProtocol.Session()
                Log.i(TAG, "central connected ${device.address}")
            } else {
                sessions.remove(device.address)
                notifyEnabled.remove(device.address)
                Log.i(TAG, "central disconnected ${device.address}")
            }
            publishRemote()
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            Log.d(TAG, "mtu ${device.address} -> $mtu")
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
            if (preparedWrite || value == null) return
            if (characteristic.uuid != COMMAND_UUID) return
            val text = String(value, Charsets.UTF_8)
            worker.execute { dispatch(device, text) }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (characteristic.uuid != EVENT_UUID) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return
            }
            val bytes = (lastEvent + "\n").toByteArray(Charsets.UTF_8)
            val slice = if (offset >= bytes.size) ByteArray(0) else bytes.copyOfRange(offset, bytes.size)
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) {
            val enabled = notifyEnabled.contains(device.address)
            gattServer?.sendResponse(
                device,
                requestId,
                BluetoothGatt.GATT_SUCCESS,
                offset,
                byteArrayOf(if (enabled) 0x01 else 0x00),
            )
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (descriptor.uuid == CCCD_UUID) {
                val enabled = value?.isNotEmpty() == true && value[0].toInt() == 0x01
                if (enabled) notifyEnabled.add(device.address) else notifyEnabled.remove(device.address)
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
        }
    }

    private fun dispatch(device: BluetoothDevice, text: String) {
        val session = sessions.getOrPut(device.address) { BleProtocol.Session() }
        Log.d(TAG, "rx ${device.address} <- ${text.take(24)}")
        val result = runCatching { protocol.handle(session, text) }
            .getOrElse {
                Log.w(TAG, "protocol error: ${it.message}")
                BleProtocol.Result(listOf("ERR INTERNAL"))
            }
        result.lines.forEach { line ->
            lastEvent = line
            notifyLine(device, line)
        }
        if (result.close) {
            runCatching { Thread.sleep(120) }
            runCatching { gattServer?.cancelConnection(device) }
        }
        publishRemote()
    }

    /** 把「已授权的遥控端数量」同步到全局状态，网页端和本机界面都能显示。 */
    private fun publishRemote() {
        val n = sessions.values.count { it.authorized }
        NodeState.remoteCount.value = n
        NodeState.remoteOn.value = n > 0
    }

    private fun notifyLine(device: BluetoothDevice, line: String) {
        if (!notifyEnabled.contains(device.address)) return
        val char = eventChar ?: return
        val bytes = line.toByteArray(Charsets.UTF_8)
        var pos = 0
        while (pos < bytes.size) {
            val end = minOf(pos + CHUNK_BYTES, bytes.size)
            val slice = bytes.copyOfRange(pos, end)
            val payload = if (end >= bytes.size) slice + byteArrayOf(0x0A) else slice
            sendNotification(device, char, payload)
            pos = end
            if (pos < bytes.size) runCatching { Thread.sleep(10) }
        }
    }

    private fun sendNotification(device: BluetoothDevice, char: BluetoothGattCharacteristic, payload: ByteArray) {
        val server = gattServer ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server.notifyCharacteristicChanged(device, char, false, payload)
            } else {
                @Suppress("DEPRECATION")
                run {
                    char.value = payload
                    server.notifyCharacteristicChanged(device, char, false)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "notify failed: ${e.message}")
        }
    }

    private fun hasPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val connect = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
        val advertise = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE)
        return connect == PackageManager.PERMISSION_GRANTED && advertise == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val TAG = "RCam-BLE"
        private const val CHUNK_BYTES = 120

        val SERVICE_UUID: UUID = UUID.fromString("7a1c0001-5b6e-4d2a-9f10-2c8a1b3d4e5f")
        val COMMAND_UUID: UUID = UUID.fromString("7a1c0002-5b6e-4d2a-9f10-2c8a1b3d4e5f")
        val EVENT_UUID: UUID = UUID.fromString("7a1c0003-5b6e-4d2a-9f10-2c8a1b3d4e5f")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val SERVICE_UUID_TEXT = "7A1C0001-5B6E-4D2A-9F10-2C8A1B3D4E5F"
        const val COMMAND_UUID_TEXT = "7A1C0002-5B6E-4D2A-9F10-2C8A1B3D4E5F"
        const val EVENT_UUID_TEXT = "7A1C0003-5B6E-4D2A-9F10-2C8A1B3D4E5F"
    }
}