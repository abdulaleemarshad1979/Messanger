package com.nervtech.sos

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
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

/** Tap to record, tap again to send: to the other end of a push-to-talk call, otherwise to the nearest admin. */
@Composable
fun RecordButton() {
    val ctx = LocalContext.current
    val withMic = rememberWithMic()
    val recording = Recorder.recording.value
    OutlinedButton(
        { if (recording) Recorder.finish() else withMic { Recorder.start(ctx) } },
        Modifier.fillMaxWidth(),
    ) { Text(if (recording) "Recording... tap to stop and send" else "Record voice message (${Recorder.MAX_SECONDS} s max)") }
}

/** Talks while held. A screen reader's double tap starts and stops instead. */
@Composable
private fun TalkButton() {
    val talking = Call.talking.value
    DisposableEffect(Unit) { onDispose { Call.talk(false) } }
    Box(
        Modifier
            .fillMaxWidth()
            .height(96.dp)
            .background(if (talking) Nerv.Danger else MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp))
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    Call.talk(true)
                    try {
                        // Every movement is consumed, so scrolling the page cannot cut the talker off.
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                    } finally {
                        Call.talk(false)
                    }
                }
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                onClick(if (talking) "stop talking" else "start talking") { Call.talk(!talking); true }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (talking) "Talking... let go to listen" else "Hold to talk",
            color = if (talking) Color.White else MaterialTheme.colorScheme.onPrimary,
            fontWeight = FontWeight.Bold,
        )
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
    val red = ButtonDefaults.buttonColors(containerColor = Nerv.Danger)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val name = Call.peerName.value
            Text(
                when (state) {
                    Call.State.CALLING -> "Calling $name..."
                    Call.State.RINGING -> "Incoming call from $name"
                    Call.State.PTT -> "Push-to-talk with $name"
                    else -> if (Call.live.value) "Hold to talk with $name" else "In call with $name (speaker on)"
                },
                fontWeight = FontWeight.Bold,
            )
            if (state == Call.State.ACTIVE || state == Call.State.PTT) {
                val unverified = if (Call.live.value && state == Call.State.ACTIVE) "Unverified. " else "" // no pairing yet
                Text("${unverified}Encrypted. Code ${Call.code.value} - read it to each other, it must match.")
                Text(Call.info.value)
            }
            if (state == Call.State.ACTIVE && Call.live.value) TalkButton()
            if (state == Call.State.PTT) RecordButton()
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
