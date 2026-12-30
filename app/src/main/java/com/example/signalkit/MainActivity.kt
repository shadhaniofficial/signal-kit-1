package com.example.signalkit

import android.Manifest.permission.*
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private lateinit var radio: Radio
    private val board = Board()
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { radio.startScan() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        radio = Radio(this)
        val needed = mutableListOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) needed += listOf(BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT)
        ask.launch(needed.toTypedArray())
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xFF8AB4F8))
                else lightColorScheme(primary = Color(0xFF174EA6), background = Color(0xFFF7F8FA), surface = Color(0xFFF7F8FA))
            MaterialTheme(colors) { Surface(Modifier.fillMaxSize()) { App() } }
        }
    }
    override fun onStart() { super.onStart(); radio.startScan() }
    override fun onStop() { radio.stopScan(); super.onStop() }
    override fun onDestroy() { radio.stopBeacon(); board.stop(); super.onDestroy() }

    @Composable
    private fun Item(title: String, detail: String, onClick: () -> Unit = {}) =
        OutlinedCard(onClick, Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
        }

    @Composable
    private fun App() {
        var page by remember { mutableStateOf("Signal Kit") }
        var target by remember { mutableStateOf<String?>(null) }
        var input by remember(page) { mutableStateOf("") }
        var reply by remember { mutableStateOf("") }
        val spots = remember { mutableStateListOf<Pair<String, Int>>() }
        BackHandler(page != "Signal Kit") { page = "Signal Kit" }

        // Proximity alert for the chosen device, while the app is open
        LaunchedEffect(target) {
            var near = true
            while (target != null) {
                delay(2000)
                val now = System.currentTimeMillis() - (radio.devices[target]?.seen ?: 0) < 15000
                if (now != near) {
                    near = now
                    ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80).apply { startTone(ToneGenerator.TONE_PROP_BEEP2); delay(500); release() }
                }
            }
        }

        Column(Modifier.systemBarsPadding().padding(20.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
            if (page != "Signal Kit") TextButton({ page = "Signal Kit" }) { Text("‹ Back") }
            Text(page, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            when (page) {
                "Signal Kit" -> listOf(
                    "Signal hunt" to "Find a Bluetooth device and get an alert if it leaves",
                    "Beacon" to "Broadcast a short message over Bluetooth",
                    "Wi-Fi survey" to "Record signal strength room by room",
                    "Local board" to "Offline chat over Wi-Fi or your hotspot",
                    "Remote control" to "Switch an ESP32 on your network"
                ).forEach { (t, d) -> Item(t, d) { page = t } }

                "Signal hunt" -> {
                    target?.let { key ->
                        val d = radio.devices[key]
                        val strength = (((d?.rssi ?: -100) + 100) / 60f).coerceIn(0f, 1f)
                        Text(d?.name ?: key, style = MaterialTheme.typography.titleLarge)
                        LinearProgressIndicator({ strength }, Modifier.fillMaxWidth().height(12.dp))
                        Text(if (strength > 0.75f) "Very close" else if (strength > 0.4f) "Getting warmer" else "Far or blocked")
                        TextButton({ target = null }) { Text("Stop tracking") }
                    }
                    Text(if (radio.devices.isEmpty()) "Searching… keep Bluetooth and Location on." else "Tap a device to track it.")
                    radio.devices.entries.sortedByDescending { it.value.rssi }.take(30).forEach { (k, d) ->
                        Item(d.name, "${d.rssi} dBm") { target = k }
                    }
                }

                "Beacon" -> {
                    OutlinedTextField(input, { if (it.encodeToByteArray().size <= 20) input = it }, Modifier.fillMaxWidth(), label = { Text("Message (up to 20 bytes)") })
                    Button({ if (radio.broadcasting) radio.stopBeacon() else if (input.isNotBlank()) radio.beacon(input) }, Modifier.fillMaxWidth()) { Text(if (radio.broadcasting) "Stop" else "Broadcast") }
                    Text(radio.status)
                }

                "Wi-Fi survey" -> {
                    var rssi by remember { mutableStateOf(-127) }
                    @Suppress("DEPRECATION")
                    LaunchedEffect(Unit) { while (true) { rssi = radio.wifi.connectionInfo.rssi; delay(1000) } }
                    val connected = rssi > -127
                    Text(if (connected) "$rssi dBm" else "Not connected to Wi-Fi", style = MaterialTheme.typography.displaySmall)
                    OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), label = { Text("Room name") })
                    Button({ spots.add(input to rssi); input = "" }, enabled = connected && input.isNotBlank()) { Text("Save reading") }
                    spots.sortedByDescending { it.second }.forEach { Item(it.first, "${it.second} dBm") }
                }

                "Local board" -> {
                    Button({ if (board.running) board.stop() else board.start() }) { Text(if (board.running) "Stop sharing" else "Start sharing") }
                    if (board.running) {
                        Text("Others on this Wi-Fi or hotspot can open:")
                        Text(board.address(), style = MaterialTheme.typography.titleMedium)
                        key(board.version) { board.messages.forEach { Item(it, "Received") } }
                    }
                }

                "Remote control" -> {
                    OutlinedTextField(input, { input = it.trim() }, Modifier.fillMaxWidth(), label = { Text("ESP32 IP address") })
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        listOf("on", "off").forEach { cmd ->
                            Button({
                                reply = "Sending…"
                                val host = input
                                thread {
                                    val r = runCatching {
                                        val c = URL("http://$host/$cmd").openConnection() as HttpURLConnection
                                        c.connectTimeout = 3000; c.readTimeout = 3000
                                        "Device replied ${c.responseCode}"
                                    }.getOrDefault("Could not reach the device")
                                    runOnUiThread { reply = r }
                                }
                            }, enabled = input.isNotBlank()) { Text("Turn $cmd") }
                        }
                    }
                    Text(reply)
                }
            }
        }
    }
}
