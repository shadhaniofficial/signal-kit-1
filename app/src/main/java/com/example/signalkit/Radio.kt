package com.example.signalkit

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Context
import android.net.wifi.WifiManager
import androidx.compose.runtime.*
import java.net.*
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

data class Device(val name: String, val rssi: Int, val seen: Long)

@SuppressLint("MissingPermission")
class Radio(c: Context) {
    private val bt = c.getSystemService(BluetoothManager::class.java).adapter
    val wifi: WifiManager = c.applicationContext.getSystemService(WifiManager::class.java)
    val devices = mutableStateMapOf<String, Device>()
    var status by mutableStateOf("")
    var broadcasting by mutableStateOf(false)

    private val scan = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            val msg = r.scanRecord?.getManufacturerSpecificData(0xFFFF)?.decodeToString()
            val key = msg ?: r.device.address
            val old = devices[key]?.rssi ?: r.rssi
            devices[key] = Device(msg ?: r.scanRecord?.deviceName ?: r.device.address, (old * 2 + r.rssi) / 3, System.currentTimeMillis())
        }
    }
    private val advert = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings) { broadcasting = true; status = "Beacon is on" }
        override fun onStartFailure(code: Int) { status = "Beacon failed (code $code)" }
    }

    fun startScan() = runCatching { bt.bluetoothLeScanner.startScan(scan) }
        .onFailure { status = "Turn on Bluetooth and allow permissions" }
    fun stopScan() { runCatching { bt.bluetoothLeScanner.stopScan(scan) } }

    fun beacon(text: String) {
        runCatching {
            val settings = AdvertiseSettings.Builder().setConnectable(false).build()
            val data = AdvertiseData.Builder().addManufacturerData(0xFFFF, text.encodeToByteArray()).build()
            bt.bluetoothLeAdvertiser.startAdvertising(settings, data, advert)
        }.onFailure { status = "This phone can't broadcast right now" }
    }
    fun stopBeacon() { runCatching { bt.bluetoothLeAdvertiser.stopAdvertising(advert) }; broadcasting = false; status = "" }
}

/** Message board that anyone on the same Wi-Fi or hotspot can open in a browser. */
class Board {
    val messages = CopyOnWriteArrayList<String>()
    var version by mutableStateOf(0)
    var running by mutableStateOf(false)
    private var server: ServerSocket? = null

    fun address(): String = Collections.list(NetworkInterface.getNetworkInterfaces())
        .flatMap { Collections.list(it.inetAddresses) }
        .filter { it is Inet4Address && it.isSiteLocalAddress }
        .joinToString("\n") { "http://${it.hostAddress}:8080" }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    fun start() {
        val s = runCatching { ServerSocket(8080) }.getOrNull() ?: return
        server = s; running = true
        thread {
            while (!s.isClosed) runCatching {
                s.accept().use { client ->
                    client.soTimeout = 3000
                    val line = client.getInputStream().bufferedReader().readLine() ?: ""
                    if (line.startsWith("GET /?m=")) {
                        val text = URLDecoder.decode(line.substringAfter("m=").substringBefore(" "), "UTF-8").take(200)
                        if (text.isNotBlank()) { messages.add(text); version++ }
                    }
                    val page = "<meta charset=utf-8><meta name=viewport content='width=device-width'><body style='font-family:sans-serif;padding:16px'><h2>Local board</h2><form><input name=m maxlength=200> <button>Send</button></form>" +
                        messages.joinToString("") { "<p>${esc(it)}</p>" }
                    client.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nConnection: close\r\n\r\n$page".encodeToByteArray())
                }
            }
        }
    }
    fun stop() { server?.close(); running = false }
}
