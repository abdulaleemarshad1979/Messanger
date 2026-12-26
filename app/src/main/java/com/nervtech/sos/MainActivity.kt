package com.nervtech.sos

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.Image
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.nervtech.sos.core.Loc
import com.nervtech.sos.core.RelayWire
import com.nervtech.sos.core.Router
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val denied = res.filterValues { !it }.keys
        if (denied.isNotEmpty()) Mesh.log("Permissions denied (offline radios may fail): ${denied.joinToString { it.substringAfterLast('.') }}")
        startMesh()
    }

    private fun startMesh() = ContextCompat.startForegroundService(this, Intent(this, MeshService::class.java))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Mesh.init(this)
        setContent {
            NervTheme {
                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                    when {
                        !Mesh.loggedIn.value -> LoginScreen(::onLogin)
                        Mesh.role == Mesh.Role.ADMIN -> AdminScreen(::onLogout)
                        else -> UserScreen(::onLogout)
                    }
                }
            }
        }
        // Opening the app once is enough to make this phone a relay; no login needed.
        if (savedInstanceState == null) requestMeshPermissions()
    }

    // Position is read only while the user screen is on top.
    override fun onResume() {
        super.onResume()
        if (Mesh.loggedIn.value && Mesh.role == Mesh.Role.USER) Gps.start(this)
    }

    override fun onStop() {
        Recorder.finish() // leaving the app mid-recording sends what was captured
        if (!isChangingConfigurations) Call.onAppHidden()
        Gps.stop()
        super.onStop()
    }

    private fun onLogin() = requestMeshPermissions()

    private fun requestMeshPermissions() = askPermissions.launch(
        buildList {
            // Needed for BT/Wi-Fi discovery on many versions, and to attach the sender position to an SOS.
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= 31) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    )

    private fun onLogout() {
        Mesh.logout()
        startMesh() // refresh the notification text
    }
}

@Composable
private fun LoginScreen(onLoggedIn: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var block by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    Box(Modifier.fillMaxSize()) {
    Image(painterResource(R.drawable.hero_bg), null, Modifier.fillMaxSize().alpha(.22f), contentScale = ContentScale.Crop)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NervMark(Modifier.size(44.dp))
            Text("NERV SOS", fontSize = 28.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 1.sp)
        }
        Text("Offline emergency prototype. This device ID: ${Mesh.deviceId}")
        Text("This phone already relays SOS messages in the background. Log in only to send or receive.")
        Readiness()
        OutlinedTextField(name, { name = it }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            pass, { pass = it }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        OutlinedTextField(
            block, { block = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("Test aid: ignore device IDs (optional)") },
            supportingText = { Text("Comma-separated. Simulates those devices being out of range. Leave empty for real tests.") },
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button({ error = Mesh.login(name, pass, block); if (error == null) onLoggedIn() }, Modifier.fillMaxWidth()) {
            Text("Log in")
        }
    }
    }
}

// Android only lets a relay restarted at boot search for phones if location is allowed "all the time".
@Composable
private fun AllowAllTheTime() {
    val ctx = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    if (Mesh.backgroundLocation.value || Build.VERSION.SDK_INT < 29) return
    OutlinedButton({
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            ask.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else Mesh.log("Allow location first, then \"all the time\"")
    }, Modifier.fillMaxWidth()) { Text("Relay after restart: set location to \"Allow all the time\"") }
}

@Composable
private fun Readiness() {
    val peers = Mesh.peers.intValue
    val lan = Mesh.lanUp.value
    val ready = peers > 0
    val ctx = LocalContext.current
    if (!Mesh.locationOn.value) {
        Button(
            { ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) },
            colors = ButtonDefaults.buttonColors(containerColor = Nerv.Danger), modifier = Modifier.fillMaxWidth(),
        ) { Text("Location is OFF - phones cannot find each other. Tap to turn on.", color = Color.White) }
    }
    AllowAllTheTime()
    Card(
        colors = CardDefaults.cardColors(containerColor = if (ready) Nerv.Ok else Nerv.Warn),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(if (ready) "Ready - $peers phone(s) connected" else "Searching for nearby devices...", fontWeight = FontWeight.Bold)
            Text("Nearby: ${if (peers > 0) "$peers connected" else Mesh.nearbyState.value}")
            Text("Wi-Fi broadcast: ${if (lan) "on (reaches phones on the same Wi-Fi only)" else "off"}")
            if (Mesh.links.value.isNotEmpty()) Text(Mesh.links.value)
            if (Mesh.radios.value.isNotEmpty()) Text(Mesh.radios.value)
        }
    }
}

@Composable
private fun Header(title: String, onLogout: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text("${Mesh.user} on device ${Mesh.deviceId}")
        }
        OutlinedButton(onLogout) { Text("Log out") }
    }
}

// Short texts, also carried by IoT relays.
@Composable
private fun Messages(defaultTo: String) {
    var to by rememberSaveable { mutableStateOf(defaultTo) }
    var text by rememberSaveable { mutableStateOf("") }
    val target = if (to.isBlank() && defaultTo.isEmpty()) null else RelayWire.parseTo(to, Mesh.deviceId)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Messages", fontWeight = FontWeight.Bold)
        OutlinedTextField(
            to, { to = it.take(8) }, label = { Text(if (defaultTo.isEmpty()) "To (device ID)" else "To (Admin or device ID)") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), isError = target == null && to.isNotBlank(),
            supportingText = { if (target == null) Text("Enter another phone's 6-character device ID") },
        )
        val max = Mesh.maxText()
        OutlinedTextField(
            text, { text = RelayWire.fit(it, max) }, label = { Text("Short message") }, modifier = Modifier.fillMaxWidth(),
            supportingText = { Text("${text.toByteArray().size}/$max bytes") },
        )
        Button({ target?.let { Mesh.sendText(it, text); text = "" } }, enabled = target != null && text.isNotBlank()) { Text("Send") }
        if (BleSos.problem.value.isNotEmpty()) Text(BleSos.problem.value)
        Mesh.messages.take(5).forEach { m ->
            val d = m.delivery
            Text("${Mesh.fmt(m.at)}  ${if (d == null) "From" else "To"} ${m.peer}: ${Mesh.readable(m.text)}" + (d?.let { "  [${it.label}]" } ?: ""))
        }
    }
}

@Composable
private fun LogList(modifier: Modifier) {
    Column(modifier) {
        Text("Communication log (duplicates suppressed: ${Mesh.duplicates.intValue})", fontWeight = FontWeight.Bold)
        LazyColumn { items(Mesh.log) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp) } }
    }
}

@Composable
private fun UserScreen(onLogout: () -> Unit) {
    var msg by remember { mutableStateOf("") }
    val ctx = LocalContext.current
    DisposableEffect(Unit) {
        Gps.start(ctx)
        onDispose { Gps.stop() }
    }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Header("User", onLogout)
        Readiness()
        OutlinedTextField(msg, { msg = RelayWire.fit(it, Mesh.maxText()) }, label = { Text("Message (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Button(
            onClick = { Mesh.sendSos(msg) },
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(containerColor = Nerv.Danger),
            modifier = Modifier.size(200.dp).semantics { contentDescription = "Send SOS emergency alert" },
        ) { Text("SOS", fontSize = 48.sp, fontWeight = FontWeight.Black, color = Color.White) }
        CallPanel()
        val withMic = rememberWithMic()
        val idle = Call.state.value == Call.State.IDLE
        if (idle) Button({ withMic { Recorder.finish(); Call.start(Router.ANY_ADMIN) } }, Modifier.fillMaxWidth()) { Text("Call admin") }
        if (idle) RecordButton()
        Mesh.lastClip.value?.let { id -> OutlinedButton({ Mesh.playVoice(id) }, Modifier.fillMaxWidth(), enabled = !Recorder.recording.value) { Text("Play last voice message") } }
        Text("Your location is sent with the SOS and voice messages.")
        Text(Mesh.status.value, fontWeight = FontWeight.SemiBold)
        if (BleSos.state.value.isNotEmpty()) Text(BleSos.state.value)
        Messages("Admin")
        LogList(Modifier.height(240.dp).fillMaxWidth()) // fixed: the screen above now scrolls
    }
}

/** Two taps, as a cleared SOS cannot be brought back. */
@Composable
private fun ClearButton(label: String, onClear: () -> Unit) {
    var sure by remember { mutableStateOf(false) }
    LaunchedEffect(sure) { if (sure) { delay(4_000); sure = false } }
    OutlinedButton({ if (sure) { sure = false; onClear() } else sure = true }) { Text(if (sure) "Tap again to clear" else label) }
}

@Composable
private fun AdminScreen(onLogout: () -> Unit) {
    val ctx = LocalContext.current
    val withMic = rememberWithMic()
    val pickKey = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) Mesh.loadAuthorityKey(
            runCatching { ctx.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() } }.getOrDefault(""),
        )
    }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Pinned: alarm and call must stay on screen however far the list is scrolled.
        Header("Admin", onLogout)
        CallPanel()
        if (Mesh.alarming.value) {
            Button(Mesh::silence, colors = ButtonDefaults.buttonColors(containerColor = Nerv.Danger), modifier = Modifier.fillMaxWidth()) {
                Text("SOS RECEIVED - tap to silence alarm", color = Color.White, fontWeight = FontWeight.Bold)
            }
        }
        // One scrolling list, so the status card cannot squeeze the received cards.
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text(if (Mesh.peers.intValue > 0 || Mesh.lanUp.value) "Listening for SOS" else "Listening - no nearby devices yet", fontWeight = FontWeight.Bold) }
            item { Readiness() }
            if (!Mesh.canRead.value) item {
                Column {
                    Text("SOS and messages arrive encrypted. Load the authority key to read them.", fontWeight = FontWeight.Bold, color = Nerv.Danger)
                    Button({ pickKey.launch(arrayOf("*/*")) }) { Text("Load authority key") }
                }
            }
            item { Text(Mesh.status.value, fontWeight = FontWeight.SemiBold) }
            item { Messages("") }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Received SOS (${Mesh.received.size})", Modifier.weight(1f), fontWeight = FontWeight.Bold)
                    if (Mesh.received.isNotEmpty()) ClearButton("Clear all") { Mesh.clear(Mesh.received.toList()) }
                }
            }
            items(Mesh.received, key = { it.id }) { r ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text("${r.sender}: ${Mesh.readable(r.msg)}", fontWeight = FontWeight.Bold)
                        Text("Received ${Mesh.fmt(r.receivedAt)} (sent ${Mesh.fmt(r.createdAt)})")
                        Text("App relays: ${r.appHops}  |  path ${r.path}")
                        Text("Last link: ${r.via}")
                        var reply by rememberSaveable(r.id) { mutableStateOf("") }
                        OutlinedTextField(reply, { reply = RelayWire.fit(it, Mesh.maxText()) }, label = { Text("Reply") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedButton({ Mesh.sendReply(r.sender, reply); reply = "" }, enabled = reply.isNotBlank()) { Text("Send reply") }
                        if (Call.state.value == Call.State.IDLE) {
                            OutlinedButton({ withMic { Mesh.silence(); Call.start(r.sender.substringAfterLast('@')) } }) { Text("Call back") }
                        }
                        if (Mesh.voiceFile(r.id).exists()) {
                            Button({ Mesh.playVoice(r.id) }, enabled = !Recorder.recording.value) { Text("Play voice message") }
                        }
                        val loc = Loc.parse(r.loc)
                        Text("Location: ${loc?.describe(r.receivedAt) ?: "not available"}")
                        if (loc != null) OutlinedButton({
                            val uri = Uri.parse("geo:${loc.lat},${loc.lon}?q=${loc.lat},${loc.lon}(SOS)")
                            runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                                .onFailure { Mesh.log("No map app installed to open ${loc.lat}, ${loc.lon}") }
                        }) { Text("Open in map") }
                        ClearButton("Clear") { Mesh.clear(listOf(r)) }
                    }
                }
            }
        }
        LogList(Modifier.height(130.dp).fillMaxWidth())
    }
}
