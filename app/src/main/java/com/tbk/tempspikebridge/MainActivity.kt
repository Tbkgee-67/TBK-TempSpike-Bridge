package com.tbk.tempspikebridge

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var readings: TextView
    private lateinit var log: TextView
    private val adapter by lazy { BluetoothAdapter.getDefaultAdapter() }
    private val handler = Handler(Looper.getMainLooper())
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var connecting = false
    private var hasValidTemperature = false
    private var temperatureDisplay = "BOTH"
    private var lastProbeC: Int? = null
    private var lastAmbientC: Int? = null
    private var lastBatteryMv: Int? = null

    private val serviceUuid = UUID.fromString("93bb7cab-eb14-c5a9-2354-a24f4df9330f")
    private val writeUuid = UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb")
    private val notifyUuid = UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb")
    private val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
    private val temperatureRequest = byteArrayOf(0x01, 0x00)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        temperatureDisplay = getSharedPreferences("tp960_settings", MODE_PRIVATE)
            .getString("temperature_display", "BOTH") ?: "BOTH"
        status = TextView(this).apply { textSize = 18f; text = "Ready to connect to TempSpike." }
        readings = TextView(this).apply { textSize = 21f; text = "Probe 1: --\nProbe 2: --\nProbe 3: --\nProbe 4: --\nAmbient: --\nBattery voltage: --" }
        log = TextView(this).apply { textSize = 13f; text = "TP960 bridge test build 0.3.0\nLive readings are not confirmed until a valid BLE notification arrives." }
        val unitsLabel = TextView(this).apply { text = "Temperature units"; textSize = 16f }
        val units = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            val celsius = RadioButton(this@MainActivity).apply { id = 1; text = "°C" }
            val fahrenheit = RadioButton(this@MainActivity).apply { id = 2; text = "°F" }
            val both = RadioButton(this@MainActivity).apply { id = 3; text = "Both" }
            addView(celsius); addView(fahrenheit); addView(both)
            check(when (temperatureDisplay) { "C" -> 1; "F" -> 2; else -> 3 })
            setOnCheckedChangeListener { _, checkedId ->
                temperatureDisplay = when (checkedId) { 1 -> "C"; 2 -> "F"; else -> "BOTH" }
                getSharedPreferences("tp960_settings", MODE_PRIVATE).edit()
                    .putString("temperature_display", temperatureDisplay).apply()
                renderReadings()
            }
        }
        val scan = Button(this).apply { text = "Connect to TP960"; setOnClickListener { requestAndScan() } }
        val stop = Button(this).apply { text = "Disconnect / Stop"; setOnClickListener { disconnectAndStop() } }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 32, 24, 24)
            addView(status); addView(unitsLabel); addView(units); addView(readings); addView(scan); addView(stop); addView(log)
        }
        setContentView(ScrollView(this).apply { addView(layout) })
    }

    private fun requestAndScan() {
        if (scanning || connecting || gatt != null) {
            status.text = "A scan or connection is already active. Tap Disconnect / Stop first."
            return
        }
        val permissions = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 41) else startScan()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 41 && results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) startScan()
        else status.text = "Bluetooth permission is required."
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            status.text = "Bluetooth LE is unavailable or Bluetooth is off."
            return
        }
        try {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            scanning = true
            status.text = "Scanning for TP960…"
            log.text = "Keep the powered-on TP960 receiver nearby. Close the official ThermoPro app while testing."
        } catch (e: SecurityException) {
            status.text = "Bluetooth permission error: \${e.message}"
        } catch (e: IllegalStateException) {
            status.text = "Bluetooth scanner is busy. Wait a moment, then try again."
        }
    }

    private fun stopScanOnly() {
        try { if (scanning) adapter.bluetoothLeScanner?.stopScan(callback) } catch (_: Exception) {}
        scanning = false
    }

    private fun disconnectAndStop() {
        stopScanOnly()
        handler.removeCallbacksAndMessages(null)
        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}
        gatt = null
        connecting = false
        status.text = "Disconnected. Ready for a new scan."
        log.text = "No live connection."
    }

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = try {
                result.scanRecord?.deviceName?.takeIf { it.isNotBlank() } ?: result.device.name.orEmpty()
            } catch (_: SecurityException) { "" }
            if (!name.startsWith("TP960", true) && !name.startsWith("TP96", true) && !name.contains("TempSpike", true)) return
            if (connecting || gatt != null) return
            stopScanOnly()
            runOnUiThread {
                status.text = "Found $name. Connecting…"
                log.text = "Opening the TP960 TempSpike GATT service."
            }
            tryConnect(result.device)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            runOnUiThread { status.text = "BLE scan failed ($errorCode). Tap Connect to TP960 to retry." }
        }
    }

    private fun tryConnect(device: BluetoothDevice) {
        try {
            connecting = true
            gatt = if (Build.VERSION.SDK_INT >= 23)
                device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            else device.connectGatt(this, false, gattCallback)
        } catch (e: SecurityException) {
            connecting = false
            runOnUiThread { status.text = "Bluetooth connect permission error: \${e.message}" }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                runOnUiThread { status.text = "Bluetooth connection error ($statusCode). Try again." }
                closeGatt(g)
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connecting = false
                runOnUiThread { status.text = "Connected. Discovering TP960 services…" }
                try { g.discoverServices() } catch (e: SecurityException) {
                    runOnUiThread { log.text = "Bluetooth permission error: \${e.message}" }
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                closeGatt(g)
                runOnUiThread {
                    status.text = if (hasValidTemperature) "Disconnected after receiving data." else "Disconnected before valid data arrived."
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                runOnUiThread { log.text = "Service discovery failed ($statusCode)." }
                return
            }
            val details = StringBuilder("Discovered BLE services and characteristics:\n")
            for (serviceItem in g.services) {
                details.append("SERVICE ").append(serviceItem.uuid).append('\n')
                for (characteristicItem in serviceItem.characteristics) {
                    val props = characteristicItem.properties
                    val flags = buildList {
                        if ((props and BluetoothGattCharacteristic.PROPERTY_READ) != 0) add("READ")
                        if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) add("WRITE")
                        if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) add("WRITE_NO_RESPONSE")
                        if ((props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) add("NOTIFY")
                        if ((props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) add("INDICATE")
                    }.joinToString(",")
                    details.append("  CHAR ").append(characteristicItem.uuid)
                        .append(" [").append(flags).append("]").append('\n')
                }
            }
            val service = g.getService(serviceUuid)
            val notifyChar = service?.getCharacteristic(notifyUuid)
            if (service == null || notifyChar == null) {
                runOnUiThread {
                    status.text = "Bluetooth connected. TP960 protocol identification needed."
                    log.text = details.toString()
                }
                return
            }
            try {
                g.setCharacteristicNotification(notifyChar, true)
                val descriptor = notifyChar.getDescriptor(cccdUuid)
                if (descriptor == null) {
                    runOnUiThread { log.text = details.append("\nExpected notification descriptor not found.").toString() }
                    return
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    val result = g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    if (result != BluetoothGatt.GATT_SUCCESS) runOnUiThread { log.text = details.append("\nCould not enable notifications ($result).").toString() }
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    if (!g.writeDescriptor(descriptor)) runOnUiThread { log.text = details.append("\nCould not enable notifications.").toString() }
                }
                runOnUiThread {
                    status.text = "Connected to TP960. Enabling live temperature notifications…"
                    log.text = details.append("\nWaiting for notification setup.").toString()
                }
            } catch (e: SecurityException) {
                runOnUiThread { log.text = details.append("\nBluetooth permission error: ${e.message}").toString() }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, statusCode: Int) {
            if (descriptor.uuid != cccdUuid) return
            if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                runOnUiThread { log.text = "Could not subscribe to TP960 notifications ($statusCode)." }
                return
            }
            runOnUiThread {
                status.text = "Notifications enabled. Requesting TP960 temperature…"
                log.text = "Sending documented temperature request 01 00 to FF02."
            }
            handler.postDelayed({ writeCommand(g, temperatureRequest) }, 250)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            handleNotification(characteristic.uuid, value)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleNotification(characteristic.uuid, value)
        }
    }

    private fun handleNotification(uuid: UUID, value: ByteArray) {
        if (uuid != notifyUuid || value.isEmpty()) return
        val raw = value.joinToString(" ") { "%02X".format(it.toInt() and 0xff) }

        // Observed TP960 8-byte response:
        // 10 00 [probe temperature + 30] 00 [battery mV, little-endian] [ambient temperature + 30] 00
        if (value.size == 8 &&
            (value[0].toInt() and 0xff) == 0x10 &&
            value[1].toInt() == 0 &&
            value[3].toInt() == 0 &&
            value[7].toInt() == 0) {
            val probeC = (value[2].toInt() and 0xff) - 30
            val batteryMv = (value[4].toInt() and 0xff) or
                ((value[5].toInt() and 0xff) shl 8)
            val ambientC = (value[6].toInt() and 0xff) - 30
            hasValidTemperature = true
            lastProbeC = probeC
            lastAmbientC = ambientC
            lastBatteryMv = batteryMv
            runOnUiThread {
                renderReadings()
                status.text = "Receiving TP960 temperature data."
                log.text = "Decoded observed 8-byte TP960 response. Raw FF01: $raw\n" +
                    "Probe and ambient readings should still be checked against a trusted thermometer."
            }
        } else {
            runOnUiThread {
                status.text = "TP960 notification received; packet format not yet recognized."
                log.text = "Raw FF01 notification (${value.size} bytes): $raw"
            }
        }
    }

    private fun renderReadings() {
        val probeC = lastProbeC
        val ambientC = lastAmbientC
        val batteryMv = lastBatteryMv
        fun formatTemperature(celsius: Int?): String {
            if (celsius == null) return "--"
            val fahrenheit = (celsius * 9.0 / 5.0 + 32.0).roundToInt()
            return when (temperatureDisplay) {
                "C" -> "$celsius °C"
                "F" -> "$fahrenheit °F"
                else -> "$celsius °C ($fahrenheit °F)"
            }
        }
        val batteryText = if (batteryMv == null) "--" else
            "${batteryMv / 1000}.${(batteryMv % 1000).toString().padStart(3, '0')} V ($batteryMv mV)"
        readings.text = "Probe 1: ${formatTemperature(probeC)}\n" +
            "Probe 2: --\nProbe 3: --\nProbe 4: --\n" +
            "Ambient: ${formatTemperature(ambientC)}\n" +
            "Battery voltage: $batteryText"
    }

    private fun writeCommand(g: BluetoothGatt, bytes: ByteArray) {
        try {
            val characteristic = g.getService(serviceUuid)?.getCharacteristic(writeUuid)
            if (characteristic == null) {
                runOnUiThread { log.text = "TP960 write characteristic not found." }
                return
            }
            if (Build.VERSION.SDK_INT >= 33) {
                val result = g.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                if (result != BluetoothGatt.GATT_SUCCESS) runOnUiThread { log.text = "TP960 command write failed ($result)." }
            } else {
                @Suppress("DEPRECATION")
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                characteristic.value = bytes
                @Suppress("DEPRECATION")
                if (!g.writeCharacteristic(characteristic)) runOnUiThread { log.text = "TP960 command write failed." }
            }
        } catch (e: SecurityException) {
            runOnUiThread { log.text = "Bluetooth permission error: \${e.message}" }
        }
    }

    private fun parseTemperaturePacket(data: ByteArray) {
        if (data.size < 7) {
            runOnUiThread { log.text = "Received a short temperature packet (\${data.size} bytes); ignoring it." }
            return
        }
        val battery = data[2].toInt() and 0xff
        val unitIsF = (data[3].toInt() and 0xff) == 0x0C
        val declaredCount = data[4].toInt() and 0xff
        val count = if (declaredCount == 0) 4 else declaredCount.coerceIn(1, 4)
        val output = StringBuilder()
        var validCount = 0
        for (i in 0 until count) {
            val offset = 5 + i * 2
            if (offset + 1 >= data.size) break
            val raw1 = data[offset].toInt() and 0xff
            val raw2 = data[offset + 1].toInt() and 0xff
            val temp = decodeBcdTemperature(raw1, raw2)
            output.append("Probe \${i + 1}: ")
            when {
                temp == null -> output.append("Not connected / unavailable")
                else -> {
                    validCount++
                    val c = if (unitIsF) (temp - 32.0) * 5.0 / 9.0 else temp
                    output.append("\${c.roundToInt()} °C (\${(c * 9.0 / 5.0 + 32.0).roundToInt()} °F)")
                }
            }
            output.append('\n')
        }
        output.append("Battery: $battery%")
        if (validCount == 0) {
            runOnUiThread {
                readings.text = output.toString()
                status.text = "Connected, but no probe temperature is available."
                log.text = "A valid temperature packet arrived, but no connected probe value was present."
            }
            return
        }
        hasValidTemperature = true
        runOnUiThread {
            readings.text = output.toString()
            status.text = "Receiving live TP960 temperature data."
            log.text = "Live notification received and decoded. Compare against a trusted thermometer before relying on it."
        }
        handler.postDelayed({ gatt?.let { writeCommand(it, byteArrayOf(0x20, 0x01, 0x0F, 0x30)) } }, 150)
        handler.postDelayed({ gatt?.let { writeCommand(it, createTimestampSync()) } }, 350)
    }

    private fun decodeBcdTemperature(first: Int, second: Int): Double? {
        if ((first == 0xff && second == 0xff) || (first == 0xdd && second == 0xdd) || (first == 0xee && second == 0xee)) return null
        val negative = (first and 0x80) != 0
        val hundreds = ((first and 0x70) ushr 4) * 100
        val tens = (first and 0x0f) * 10
        val ones = (second and 0xf0) ushr 4
        val decimal = (second and 0x0f) / 10.0
        val value = hundreds + tens + ones + decimal
        return if (negative) -value else value
    }

    private fun createTimestampSync(): ByteArray {
        val timestamp = (System.currentTimeMillis() / 1000L) - 1577808000L
        val bytes = byteArrayOf(
            0x28, 0x04,
            ((timestamp shr 24) and 0xff).toByte(),
            ((timestamp shr 16) and 0xff).toByte(),
            ((timestamp shr 8) and 0xff).toByte(),
            (timestamp and 0xff).toByte()
        )
        val checksum = bytes.sumOf { it.toInt() and 0xff } and 0xff
        return bytes + byteArrayOf(checksum.toByte())
    }

    private fun closeGatt(g: BluetoothGatt) {
        try { g.close() } catch (_: Exception) {}
        if (gatt === g) gatt = null
        connecting = false
    }

    override fun onDestroy() {
        stopScanOnly()
        handler.removeCallbacksAndMessages(null)
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        super.onDestroy()
    }
}
