package com.omniocr.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.omniocr.MainViewModel
import com.omniocr.data.ExportFormat
import com.omniocr.ocr.OcrDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private fun ts(ms: Long?): String {
    if (ms == null) return "--:--"
    return "%d:%02d:%02d.%d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000 / 100)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoResultScreen(vm: MainViewModel, doc: OcrDocument, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<Int?>(null) }
    var showImages by remember { mutableStateOf(true) }
    var pendingExport by remember { mutableStateOf<File?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val f = pendingExport
        if (uri != null && f != null) {
            ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
            Toast.makeText(ctx, "Enregistré", Toast.LENGTH_SHORT).show()
        }
    }
    fun export(fmt: ExportFormat, share: Boolean) = scope.launch {
        val f = withContext(Dispatchers.IO) { vm.exporter.export(doc, fmt) }
        if (share) shareFile(ctx, f, fmt.mime) else { pendingExport = f; saveLauncher.launch(f.name) }
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Column { Text(doc.title, maxLines = 1); Text("${doc.pages.size} textes", style = MaterialTheme.typography.labelSmall) } },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } },
            actions = {
                IconButton(onClick = { showImages = !showImages }) { Icon(if (showImages) Icons.Default.HideImage else Icons.Default.Image, "Images") }
                IconButton(onClick = { vm.delete(doc.id); onBack() }) { Icon(Icons.Default.Delete, "Supprimer") }
            })
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { export(ExportFormat.SRT, share = false) }, Modifier.weight(1f)) {
                    Icon(Icons.Default.Subtitles, null); Spacer(Modifier.width(6.dp)); Text("Enregistrer .SRT")
                }
                OutlinedButton(onClick = { export(ExportFormat.SRT, share = true) }) { Icon(Icons.Default.Share, "Partager SRT") }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { export(ExportFormat.TXT, share = false) }, Modifier.weight(1f)) { Text("Texte .txt") }
                OutlinedButton(onClick = { export(ExportFormat.VTT, share = false) }, Modifier.weight(1f)) { Text(".vtt") }
                OutlinedButton(onClick = {
                    vm.copyToClipboard(doc.pages.joinToString("\n") { it.text }); Toast.makeText(ctx, "Copié", Toast.LENGTH_SHORT).show()
                }) { Icon(Icons.Default.ContentCopy, "Copier") }
            }
            Text("Touchez un texte pour le corriger. L'image montre la version débruitée qui a été lue.",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(doc.pages, key = { i, p -> "$i-${p.imageFile}" }) { i, p ->
                    Card(Modifier.fillMaxWidth().clickable { editing = i }) {
                        Column(Modifier.padding(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("${i + 1}", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text("${ts(p.startMs)} → ${ts(p.endMs)}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                                Spacer(Modifier.weight(1f))
                                Text("${p.frames} lectures", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                            }
                            if (showImages) {
                                val f = vm.history.imageFile(doc.id, p.imageFile)
                                if (f.exists()) AsyncImage(model = f, contentDescription = null,
                                    modifier = Modifier.fillMaxWidth().heightIn(max = 120.dp).padding(vertical = 6.dp).clip(RoundedCornerShape(8.dp)),
                                    contentScale = ContentScale.Fit)
                            }
                            Text(p.text, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        }
    }
    editing?.let { i ->
        val page = doc.pages.getOrNull(i) ?: return@let
        var text by remember(i) { mutableStateOf(page.text) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("Texte ${i + 1} · ${ts(page.startMs)}") },
            text = { OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = { vm.updatePageText(doc.id, i, text); editing = null }) { Text("Enregistrer") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { vm.deletePage(doc.id, i); editing = null }) { Text("Supprimer", color = MaterialTheme.colorScheme.error) }
                    TextButton(onClick = { editing = null }) { Text("Annuler") }
                }
            }
        )
    }
}
