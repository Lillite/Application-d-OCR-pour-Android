package com.omniocr.ui

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.omniocr.JobState
import com.omniocr.MainViewModel
import com.omniocr.ocr.EngineType
import com.omniocr.ocr.OcrDocument
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: MainViewModel, onCamera: () -> Unit, onVideo: () -> Unit, onHistory: () -> Unit, onSettings: () -> Unit, onOpen: (String) -> Unit) {
    val ctx = LocalContext.current
    val s by vm.settings.collectAsStateWithLifecycle()
    val docs by vm.history.docs.collectAsStateWithLifecycle()

    val pickImages = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        vm.processUris(uris)
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        vm.processUris(uris)
    }
    val scanner = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            GmsDocumentScanningResult.fromActivityResultIntent(res.data)?.pages?.map { it.imageUri }?.let { vm.processUris(it) }
        }
    }
    var scanError by remember { mutableStateOf<String?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("OmniOCR", fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(onClick = onHistory) { Icon(Icons.Default.History, "Historique") }
                    IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Réglages") }
                }
            )
        }
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text("Extraire du texte de n'importe quoi", style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    BigAction(Icons.Default.PhotoCamera, "Caméra", "Texte en direct + capture", Modifier.weight(1f), primary = true, onClick = onCamera)
                    BigAction(Icons.Default.DocumentScanner, "Scanner", "Bords auto, multi-pages", Modifier.weight(1f)) {
                        val opts = GmsDocumentScannerOptions.Builder()
                            .setGalleryImportAllowed(true)
                            .setPageLimit(100)
                            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                            .build()
                        GmsDocumentScanning.getClient(opts).getStartScanIntent(ctx as Activity)
                            .addOnSuccessListener { scanner.launch(IntentSenderRequest.Builder(it).build()) }
                            .addOnFailureListener { scanError = it.message }
                    }
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    BigAction(Icons.Default.PhotoLibrary, "Galerie", "Une ou plusieurs images", Modifier.weight(1f)) {
                        pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                    BigAction(Icons.Default.PictureAsPdf, "PDF / fichiers", "PDF scannés, images", Modifier.weight(1f)) {
                        pickFiles.launch(arrayOf("application/pdf", "image/*"))
                    }
                }
            }
            item {
                Card(onClick = onVideo, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Movie, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.tertiary)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Vidéo → sous-titres (.SRT)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("Vieilles émissions, VHS, génériques, écrans d'ordinateur : débruitage multi-images",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            item {
                Text("Moteur OCR", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EngineType.entries.forEach { e ->
                        FilterChip(selected = s.engine == e, onClick = { vm.updateSettings { it.copy(engine = e) } },
                            label = { Text(e.label) })
                    }
                }
                Text(s.engine.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (docs.isNotEmpty()) {
                item {
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Récents", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = onHistory) { Text("Tout voir"); Icon(Icons.AutoMirrored.Filled.ArrowForward, null) }
                    }
                }
                items(docs.take(6), key = { it.id }) { d -> DocRow(vm, d, onClick = { onOpen(d.id) }) }
            } else {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp)) {
                            Text("Astuce", fontWeight = FontWeight.Bold)
                            Text("Partagez une image ou un PDF depuis n'importe quelle application vers OmniOCR, " +
                                "ou ajoutez la tuile « OCR » dans les réglages rapides pour ouvrir la caméra en un geste.",
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
    scanError?.let {
        AlertDialog(onDismissRequest = { scanError = null }, confirmButton = { TextButton({ scanError = null }) { Text("OK") } },
            title = { Text("Scanner indisponible") }, text = { Text(it) })
    }
}

@Composable
fun BigAction(icon: ImageVector, title: String, subtitle: String, modifier: Modifier = Modifier, primary: Boolean = false, onClick: () -> Unit) {
    val colors = if (primary) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    else CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
    Card(onClick = onClick, modifier = modifier.heightIn(min = 120.dp), colors = colors, shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(16.dp)) {
            Icon(icon, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(12.dp))
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun DocRow(vm: MainViewModel, d: OcrDocument, onClick: () -> Unit, trailing: @Composable () -> Unit = {}) {
    val fmt = remember { SimpleDateFormat("dd MMM yyyy · HH:mm", Locale.FRANCE) }
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            val first = d.pages.firstOrNull()
            if (first != null) {
                AsyncImage(model = vm.history.imageFile(d.id, first.imageFile), contentDescription = null,
                    modifier = Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)), contentScale = ContentScale.Crop)
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (d.pinned) Icon(Icons.Default.PushPin, null, Modifier.size(14.dp).padding(end = 2.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(d.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(d.fullText.replace('\n', ' ').take(120), style = MaterialTheme.typography.bodySmall, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("${fmt.format(Date(d.createdAt))} · ${d.pages.size} p. · ${d.pages.firstOrNull()?.engine ?: ""}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, maxLines = 1)
            }
            trailing()
        }
    }
}

@Composable
fun JobOverlay(vm: MainViewModel) {
    val job by vm.job.collectAsStateWithLifecycle()
    when (val j = job) {
        is JobState.Running -> AlertDialog(
            onDismissRequest = {},
            confirmButton = { TextButton(onClick = { vm.cancel() }) { Text("Annuler") } },
            title = { Text("Analyse en cours") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(j.label)
                    if (j.progress > 0f) LinearProgressIndicator(progress = { j.progress }, Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        )
        is JobState.Failed -> AlertDialog(
            onDismissRequest = { vm.dismissError() },
            confirmButton = { TextButton(onClick = { vm.dismissError() }) { Text("OK") } },
            title = { Text("Erreur") },
            text = { Text(j.message) }
        )
        JobState.Idle -> Unit
    }
}
