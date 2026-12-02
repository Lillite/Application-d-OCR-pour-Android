package com.omniocr.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.omniocr.CrashLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** At start-up: if the app stopped abnormally last time, shows the report with a "copy" button. */
@Composable
fun CrashReportDialog() {
    val ctx = LocalContext.current
    var report by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { report = withContext(Dispatchers.IO) { CrashLog.pendingReport(ctx) } }
    val text = report ?: return
    val close = { CrashLog.acknowledge(ctx); report = null }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("OmniOCR s'est arrêtée") },
        text = {
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                Text("La dernière fois, l'application s'est fermée de façon inattendue. " +
                    "Copiez ce rapport et envoyez-le pour qu'on puisse corriger le problème.")
                Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.heightIn(min = 0.dp))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Rapport OmniOCR", text))
                Toast.makeText(ctx, "Rapport copié", Toast.LENGTH_SHORT).show()
                close()
            }) { Text("Copier le rapport") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Fermer") } },
    )
}
