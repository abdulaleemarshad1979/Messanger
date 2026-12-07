package com.nervtech.sos

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

/** Returns a runner that performs an action only once the microphone is allowed. */
@Composable
fun rememberWithMic(): (() -> Unit) -> Unit {
    val ctx = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Mesh.log("Microphone denied - calls and voice messages need it")
    }
    return { action ->
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) action()
        else ask.launch(Manifest.permission.RECORD_AUDIO) // tap again after allowing
    }
}

/** Shows the current call; nothing when there is none, apart from why the last one ended. */
@Composable
fun CallPanel() {
    val state = Call.state.value
    val withMic = rememberWithMic()
    val view = LocalView.current
    DisposableEffect(state != Call.State.IDLE) {
        view.keepScreenOn = state != Call.State.IDLE
        onDispose { view.keepScreenOn = false }
    }
    if (state == Call.State.IDLE) {
        if (Call.info.value.isNotEmpty()) Text(Call.info.value)
        return
    }
    val red = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828))
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val name = Call.peerName.value
            Text(
                when (state) {
                    Call.State.CALLING -> "Calling $name..."
                    Call.State.RINGING -> "Incoming call from $name"
                    else -> "In call with $name (speaker on)"
                },
                fontWeight = FontWeight.Bold,
            )
            if (state == Call.State.ACTIVE) Text(Call.info.value)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state == Call.State.RINGING) {
                    Button({ withMic { Mesh.silence(); Call.accept() } }) { Text("Accept") }
                    OutlinedButton({ Call.end("Call declined") }) { Text("Decline") }
                } else {
                    Button({ Call.end() }, colors = red) { Text("End call", color = Color.White) }
                }
            }
        }
    }
}
