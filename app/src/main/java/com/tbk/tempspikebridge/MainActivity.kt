package com.tbk.tempspikebridge

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var readings: TextView
    private lateinit var log: TextView
    private val adapter by lazy { BluetoothAdapter.getDefaultAdapter() }
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private val gattService = UUID.fromString("1086FFF0-3343-4817-8BB2-B32206336CE8")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { textSize = 18f; text = "Ready to scan for TempSpike." }
        readings = TextView(this).apply { textSize = 22f; text = "Meat: -- °C\nAmbient: -- °C\nProbe battery: --" }
        log = TextView(this).apply { textSize = 13f; text = "TP960 bridge test build 0.1.0" }
        val scan = Button(this).apply { text = "Scan for TP960"; setOnClickListener { requestAndScan() } }
        val stop = Button(this).apply { text = "Stop scan"; setOnClickListener { stopScan() } }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 32, 24, 24)
            addView(status); addView(readings); addView(scan); addView(stop); addView(log)
        }
        setContentView(ScrollView(this).apply { addView(layout) })
    }

    private fun requestAndScan() {
        val permissions = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 41) else startScan()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 41 && results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) startScan()
        else status.text = "Bluetooth permission is required to scan."
    }

    private fun startScan() {
        if (adapter == null || adapter.bluetoothLeScanner == null) {
            status.text = "Bluetooth LE is unavailable or Bluetooth is off."
            return
        }
        try {
            adapter.bluetoothLeScanner.startScan(null,
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            scanning = true
            status.text = "Scanning… Turn on the TP960 booster and keep it nearby."
        } catch (e: SecurityException) {
            status.text = "Bluetooth permission error: ${e.message}"
        }
    }

    private fun stopScan() {
        try { if (scanning) adapter.bluetoothLeScanner?.stopScan(callback) } catch (_: SecurityException) {}
        scanning = false
        status.text = "Scan stopped."
    }

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = try { result.scanRecord?.deviceName ?: result.device.name ?: "" } catch (_: SecurityException) { "" }
            if (!name.startsWith("TP96", true) && !name.contains("TempSpike", true)) return
            runOnUiThread {
                status.text = "Found $name (${result.rssi} dBm)"
                log.text = "Bluetooth device detected. Checking advertised temperature data…"
            }
            val manufacturer = result.scanRecord?.manufacturerSpecificData
            if (manufacturer != null) {
                for (i in 0 until manufacturer.size()) {
                    val id = manufacturer.keyAt(i)
                    val payload = manufacturer.valueAt(i)
                    val frame = byteArrayOf((id and 0xff).toByte(), ((id shr 8) and 0xff).toByte()) + payload
                    val decoded = decodeTp96(frame)
                    if (decoded != null) runOnUiThread {
                        readings.text = "Meat: ${decoded.meatC} °C (${cToF(decoded.meatC)} °F)\n" +
                            "Ambient: ${decoded.ambientC} °C (${cToF(decoded.ambientC)} °F)\n" +
                            "Probe: ${decoded.probe}   Battery: ${decoded.batteryPct}%"
                        log.text = "Broadcast frame decoded; verify readings against a calibrated thermometer."
                        status.text = "Receiving temperature broadcasts."
                    }
                }
            }
            if (name.startsWith("TP960", true) && gatt == null) tryConnect(result.device)
        }

        override fun onScanFailed(errorCode: Int) {
            runOnUiThread { status.text = "BLE scan failed ($errorCode)." }
        }
    }

    private data class Temps(val probe: Int, val meatC: Int, val ambientC: Int, val batteryPct: Int)

    private fun decodeTp96(frame: ByteArray): Temps? {
        if (frame.size < 7) return null
        val b = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        val probe = b.get(0).toInt() and 0xff
        val meatRaw = b.getShort(1).toInt() and 0xffff
        val batteryRaw = b.getShort(3).toInt() and 0xffff
        val ambientRaw = b.getShort(5).toInt() and 0xffff
        if (meatRaw == 0xffff || ambientRaw == 0xffff || meatRaw > 1000 || ambientRaw > 1000) return null
        val battery = (52.317286 * kotlin.math.tanh(batteryRaw / 273.624277936 - 8.76485439394) + 51.06925)
            .coerceIn(0.0, 100.0).roundToInt()
        return Temps(probe + 1, meatRaw - 30, ambientRaw - 30, battery)
    }

    private fun cToF(c: Int) = (c * 9.0 / 5.0 + 32).roundToInt()

    private fun tryConnect(device: BluetoothDevice) {
        try {
            status.text = "Found ${device.name ?: "TP960"}; checking active Bluetooth service…"
            gatt = device.connectGatt(this, false, object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) g.discoverServices()
                    else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        g.close()
                        if (gatt === g) gatt = null
                    }
                }
                override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
                    val service = g.getService(gattService)
                    runOnUiThread {
                        log.text = if (service != null)
                            "Active TP960 GATT service detected. Live readings still need handshake verification on this exact unit."
                        else "Device found, but no known active service. Waiting for broadcast data."
                    }
                }
            }, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            runOnUiThread { log.text = "Connect permission error: ${e.message}" }
        }
    }

    override fun onDestroy() {
        stopScan()
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        super.onDestroy()
    }
}
