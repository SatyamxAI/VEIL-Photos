package com.veil.cloud.poc

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.veil.cloud.rclone.GomobileRcTransport
import kotlinx.coroutines.launch

/**
 * Interactive Phase 1 (P0) validation screen for testing librclone, ContentResolver streaming,
 * async job cancellation, log redaction, and optional Drime + Crypt uploads on real hardware.
 */
@Composable
fun Phase1PocScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runner = remember(context) { Phase1PocRunner(context, GomobileRcTransport(context)) }

    var running by remember { mutableStateOf(false) }
    var drimeToken by remember { mutableStateOf("") }
    var cryptPass by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<Phase1PocRunner.StepResult>>(emptyList()) }

    fun execute(block: suspend () -> Phase1PocRunner.StepResult) {
        if (running) return
        running = true
        scope.launch {
            val step = runCatching { block() }.getOrElse {
                Phase1PocRunner.StepResult("Unexpected Error", false, it.message ?: it::class.java.simpleName)
            }
            results = results + step
            running = false
        }
    }

    val mediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            execute { runner.benchmarkContentUri(uri) }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("VEIL Cloud Engine PoC (Phase 1)", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            OutlinedButton(onClick = onBack) { Text("Close") }
        }

        if (running) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = !running,
                onClick = {
                    execute {
                        val r1 = runner.probeRcEndpoints()
                        val r2 = runner.verifyLogRedaction()
                        Phase1PocRunner.StepResult(
                            "P1.3 + P1.7 Probe & Security",
                            r1.passed && r2.passed,
                            "${r1.summary}\n---\n${r2.summary}",
                        )
                    }
                },
                modifier = Modifier.weight(1f),
            ) {
                Text("1. RC & Log Check")
            }

            Button(
                enabled = !running,
                onClick = { execute { runner.runLocalRoundtripAndCancellation(sizeMiB = 24) } },
                modifier = Modifier.weight(1f),
            ) {
                Text("2. Upload + Cancel")
            }
        }

        Button(
            enabled = !running,
            onClick = { mediaPicker.launch(arrayOf("image/*", "video/*")) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("3. Pick Phone Photo/Video & Benchmark Streaming")
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("4. Drime (+ Optional Crypt) Smoke Test", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = drimeToken,
                    onValueChange = { drimeToken = it },
                    label = { Text("Drime Developer API Token") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = cryptPass,
                    onValueChange = { cryptPass = it },
                    label = { Text("Optional Crypt Password (blank = plain)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    enabled = !running && drimeToken.isNotBlank(),
                    onClick = { execute { runner.runDrimeSmokeTest(drimeToken, cryptPass.ifBlank { null }) } },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Run Drime Upload/Verify Test")
                }
            }
        }

        if (results.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val report = results.joinToString("\n\n") { "[${if (it.passed) "PASS" else "FAIL"}] ${it.name}\n${it.summary}" }
                        cm.setPrimaryClip(ClipData.newPlainText("VEIL Phase 1 Report", report))
                    },
                ) {
                    Text("Copy Report")
                }
                OutlinedButton(onClick = { results = emptyList() }) {
                    Text("Clear")
                }
            }

            results.asReversed().forEach { step ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "${if (step.passed) "PASS" else "FAIL"} — ${step.name}",
                            fontWeight = FontWeight.SemiBold,
                            color = if (step.passed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(step.summary, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}
