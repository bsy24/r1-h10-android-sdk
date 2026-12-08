package com.ringfitness.capture.demo

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject

@SuppressLint("MissingPermission")
class NearbyDevices(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val found = linkedMapOf<String, JSONObject>()
    private var active: ScanCallback? = null
    private var message = ""

    @Synchronized fun snapshot(): JSONObject = JSONObject()
        .put("busy", active != null).put("message", message)
        .put("items", JSONArray(found.values.map { JSONObject(it.toString()) }))

    @Synchronized fun stop() {
        val callback = active ?: return
        active = null
        runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner?.stopScan(callback) }
    }

    @Synchronized fun begin(kind: String, configuredAddress: String) {
        stop()
        found.clear()
        message = ""
        val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
        if (scanner == null) { message = "请先打开手机蓝牙"; return }
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) {
                synchronized(this@NearbyDevices) {
                    if (active !== this) return
                    val address = result.device.address
                    val name = result.scanRecord?.deviceName ?: result.device.name ?: ""
                    val matches = if (kind == "ring") Regex("R1[0-9A-F]{4}", RegexOption.IGNORE_CASE).matches(name)
                        else name.startsWith("Polar H10", ignoreCase = true)
                    if (matches || address.equals(configuredAddress, true)) {
                        found[address] = JSONObject().put("address", address).put("name", name.ifBlank { address })
                    }
                }
            }
            override fun onScanFailed(code: Int) {
                synchronized(this@NearbyDevices) {
                    if (active !== this) return
                    active = null
                    message = "扫描失败（" + code + "），也可以手动输入地址"
                }
            }
        }
        active = callback
        try {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        } catch (exception: Exception) {
            stop()
            throw exception
        }
        handler.postDelayed({
            synchronized(this) {
                if (active === callback) {
                    stop()
                    if (found.isEmpty()) message = "未发现匹配设备，可重新扫描或输入蓝牙地址"
                }
            }
        }, 9000)
    }
}
