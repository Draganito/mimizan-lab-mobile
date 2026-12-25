package ch.bojovic.mimizanlab.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ch.bojovic.mimizanlab.engine.Darkroom

@Composable
internal fun SeparationBenchmarkSection(darkroom: Darkroom, name: String?, busy: Boolean) {
    val run = darkroom.benchmark.collectAsStateWithLifecycle().value
    val report = run?.report
    var showReport by remember { mutableStateOf(false) }

    Text("Separation benchmark", style = MaterialTheme.typography.titleMedium)
    Text("CPU FP64 · CPU FP32 · GPU FP32 if available", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val label = when {
            run != null && run.running -> "Running on ${run.name}…"
            busy -> "Darkroom busy. Try again shortly."
            name == null -> "Take a RAW frame first."
            else -> name
        }
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        if (report != null) TextButton(onClick = { showReport = true }) { Text("Results") }
        TextButton(
            enabled = name != null && !busy && run?.running != true,
            onClick = {
                if (name != null) {
                    darkroom.runSeparationBenchmark(name)
                    showReport = true
                }
            },
        ) { Text("Run") }
    }

    if (!showReport || run == null) return
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = { showReport = false },
        title = { Text("Separation benchmark") },
        text = {
            if (report == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("Running on ${run.name}…", Modifier.padding(start = 12.dp))
                }
            } else {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectionContainer { Text(report, style = MaterialTheme.typography.bodySmall) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showReport = false }) { Text("Close") } },
        dismissButton = {
            if (report != null) {
                TextButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, report)
                    }
                    runCatching { context.startActivity(Intent.createChooser(send, "Share benchmark")) }
                        .onFailure { Toast.makeText(context, "Could not share the report.", Toast.LENGTH_SHORT).show() }
                }) { Text("Share") }
            }
        },
    )
}
