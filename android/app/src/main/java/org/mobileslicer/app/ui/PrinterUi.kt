// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.mobileslicer.app.SliceState
import org.mobileslicer.app.SliceViewModel
import org.mobileslicer.app.UiState
import org.mobileslicer.app.printer.Link
import org.mobileslicer.app.printer.PrinterStatus
import org.mobileslicer.app.printer.PrinterUiState
import org.mobileslicer.app.printer.PrinterViewModel
import java.util.Locale

/** Printer card: set up the printer, see its status, send the sliced job and control the print. */
@Composable
fun PrinterCard(state: UiState, vm: SliceViewModel, p: PrinterUiState, pvm: PrinterViewModel) = Section("Printer") {
    val link = p.link
    if (link !is Link.Online || p.editing) {
        AddressForm(p, pvm)
        return@Section
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            link.hostname.ifEmpty { "Printer" } + " · " + link.baseUrl.substringAfter("://"),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { pvm.edit(true) }) { Text("Change") }
    }
    val st = p.status
    if (p.statusError != null) {
        Text(
            "Lost contact with the printer, retrying… (${p.statusError})",
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (st == null) {
        if (p.statusError == null) Text("Reading the printer's status…")
    } else StatusBlock(st, p, pvm)

    // Send the sliced job.
    val done = state.slice as? SliceState.Done
    val printable = done != null && done.result.check.temperatureProblems.isEmpty()
    val upload = p.upload
    if (upload != null) {
        LinearProgressIndicator(progress = { upload }, Modifier.fillMaxWidth())
        Text("Sending ${p.uploadName ?: "G-code"}… ${(upload * 100).toInt()}%")
    } else if (printable) {
        val name = vm.suggestedGcodeName()
        val ready = st?.ready == true
        val busy = st?.busy == true
        var confirm by remember { mutableStateOf(false) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { confirm = true }, enabled = ready && !busy) { Text("Print") }
            OutlinedButton(onClick = { pvm.send(done!!.result.gcode, name, print = false) }, enabled = st != null) { Text("Upload only") }
        }
        when {
            st == null -> {}
            !ready -> Text("The printer isn't ready (Klipper: ${st.klippyState}).", style = MaterialTheme.typography.bodySmall)
            busy -> Text("The printer is busy; you can still upload this job for later.", style = MaterialTheme.typography.bodySmall)
        }
        if (confirm) {
            AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text("Start printing?") },
                text = {
                    Text(
                        "$name goes to ${link.hostname.ifEmpty { "the printer" }} and starts right away. " +
                            "Make sure the bed is clear and the right filament is loaded."
                    )
                },
                confirmButton = {
                    TextButton(onClick = { confirm = false; pvm.send(done!!.result.gcode, name, print = true) }) { Text("Print") }
                },
                dismissButton = { TextButton(onClick = { confirm = false }) { Text("Not now") } },
            )
        }
    } else {
        Text("Slice to send a job to the printer.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun AddressForm(p: PrinterUiState, pvm: PrinterViewModel) {
    Text(
        "Connect to a Klipper printer with Moonraker (Fluidd or Mainsail), such as the Neptune 4 Pro. " +
            "Use the IP address shown on the printer's screen or in your router.",
        style = MaterialTheme.typography.bodySmall,
    )
    OutlinedTextField(
        value = p.addressText,
        onValueChange = pvm::setAddressText,
        label = { Text("Printer address") },
        placeholder = { Text("192.168.1.50") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth(),
    )
    if (p.showKey) {
        OutlinedTextField(
            value = p.apiKey,
            onValueChange = pvm::setApiKey,
            label = { Text("API key (only if the printer asks)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    when (val l = p.link) {
        is Link.Failed -> Text(l.message, color = MaterialTheme.colorScheme.error)
        Link.Connecting -> LinearProgressIndicator(Modifier.fillMaxWidth())
        else -> {}
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = pvm::connect, enabled = p.link != Link.Connecting && p.addressText.isNotBlank()) { Text("Connect") }
        if (p.editing) TextButton(onClick = { pvm.edit(false) }) { Text("Back") }
        if (p.link is Link.Online || p.editing) TextButton(onClick = pvm::forget) { Text("Forget printer") }
        if (!p.showKey) TextButton(onClick = pvm::showApiKey) { Text("API key") }
    }
}

@Composable
private fun StatusBlock(st: PrinterStatus, p: PrinterUiState, pvm: PrinterViewModel) {
    if (!st.ready) {
        Text(
            "Klipper is ${st.klippyState}" + (st.klippyMessage.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: "."),
            color = if (st.klippyState == "startup") MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
        )
        return
    }
    val heaters = listOfNotNull(
        st.nozzle?.let { "Nozzle ${temp(it.temperature)}" + if (it.target > 0f) " / ${temp(it.target)}" else "" },
        st.bed?.let { "Bed ${temp(it.temperature)}" + if (it.target > 0f) " / ${temp(it.target)}" else "" },
    )
    if (heaters.isNotEmpty()) Text(heaters.joinToString(" · "))
    val stateText = when (st.state) {
        "printing" -> "Printing"
        "paused" -> "Paused"
        "complete" -> "Finished"
        "cancelled" -> "Cancelled"
        "error" -> "Error"
        "standby", "" -> "Idle"
        else -> st.state.replaceFirstChar { it.uppercase() }
    }
    Text(stateText + if (st.filename.isNotEmpty() && st.state != "standby") ": ${st.filename}" else "", style = MaterialTheme.typography.titleSmall)
    if (st.state == "error" && st.message.isNotEmpty()) Text(st.message, color = MaterialTheme.colorScheme.error)
    if (st.busy) {
        LinearProgressIndicator(progress = { st.progress.coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
        val parts = mutableListOf("${(st.progress * 100).toInt()}%", "printing for ${hm(st.printDuration)}")
        p.estimate?.let { parts += "slicer estimate ${hm(it)}" }
        Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        var confirmCancel by remember { mutableStateOf(false) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (st.state == "printing") OutlinedButton(onClick = pvm::pause, enabled = !p.sending) { Text("Pause") }
            else Button(onClick = pvm::resume, enabled = !p.sending) { Text("Resume") }
            OutlinedButton(onClick = { confirmCancel = true }, enabled = !p.sending) { Text("Cancel print") }
        }
        if (confirmCancel) {
            AlertDialog(
                onDismissRequest = { confirmCancel = false },
                title = { Text("Cancel this print?") },
                text = { Text("${st.filename} stops now and can't be resumed.") },
                confirmButton = { TextButton(onClick = { confirmCancel = false; pvm.cancel() }) { Text("Cancel print") } },
                dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("Keep printing") } },
            )
        }
    } else if (st.state == "complete" && st.printDuration > 0f) {
        Text("Took ${hm(st.printDuration)}" + (p.estimate?.let { " (slicer estimate ${hm(it)})" } ?: ""), style = MaterialTheme.typography.bodySmall)
    }
}

private fun temp(c: Float) = String.format(Locale.ROOT, "%.0f °C", c)
