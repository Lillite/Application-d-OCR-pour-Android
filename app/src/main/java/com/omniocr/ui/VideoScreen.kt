package com.omniocr.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omniocr.MainViewModel
import com.omniocr.ocr.EngineType
import com.omniocr.video.VideoProbe
import com.omniocr.video.Roi
import com.omniocr.video.VideoJobState
import com.omniocr.video.VideoJobs
import com.omniocr.video.VideoOcrCore
import com.omniocr.video.VideoOptions
import com.omniocr.video.VideoRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class RoiPreset(val label: String, val roi: Roi?) {
    SUBS("Sous-titres (bas)", Roi.SUBTITLES), TOP("Haut", Roi.TOP), CENTER("Centre", Roi.CENTER),
    FULL("Image entière", Roi.FULL), CUSTOM("Personnalisée", null)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun VideoScreen(vm: MainViewModel, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val ctx = LocalContext.current
    val job by VideoJobs.state.collectAsStateWithLifecycle()
    val pending by vm.pendingVideo.collectAsStateWithLifecycle()
    var uri by remember { mutableStateOf<Uri?>(null) }
    LaunchedEffect(pending) { pending?.let { uri = it; vm.pendingVideo.value = null } }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            uri = u
        }
    }
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    // settings of the job
    var preset by remember { mutableStateOf(RoiPreset.SUBS) }
    var custom by remember { mutableStateOf(Roi(0.05f, 0.6f, 0.95f, 0.98f)) }
    var fps by remember { mutableFloatStateOf(4f) }
    var upscale by remember { mutableFloatStateOf(2f) }
    var deinterlace by remember { mutableStateOf(true) }
    var fusion by remember { mutableStateOf(true) }
    var spell by remember { mutableStateOf(true) }
    var invert by remember { mutableIntStateOf(0) }
    var engine by remember { mutableStateOf(EngineType.AUTO) }
    var duration by remember { mutableLongStateOf(0L) }
    var probing by remember { mutableStateOf(false) }
    var range by remember { mutableStateOf(0f..1f) }
    var previewAt by remember { mutableFloatStateOf(0.1f) }
    val roi = preset.roi ?: custom

    LaunchedEffect(uri) {
        val u = uri ?: return@LaunchedEffect
        probing = true; duration = 0L
        duration = withContext(Dispatchers.IO) { VideoProbe.durationMs(ctx, u) }
        probing = false
        range = 0f..1f
    }
    val preview by produceState<android.graphics.Bitmap?>(null, uri, previewAt, duration) {
        val u = uri
        value = if (u == null || duration == 0L) null
        else withContext(Dispatchers.IO) { VideoProbe.preview(ctx, u, (previewAt * duration).toLong()) }
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text("OCR de vidéo") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } })
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {

            when (val j = job) {
                is VideoJobState.Running -> {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Analyse de « ${j.title} »", fontWeight = FontWeight.Bold)
                            LinearProgressIndicator(progress = { j.progress }, Modifier.fillMaxWidth())
                            Text("Position ${j.position} · ${j.events} textes trouvés · ${(j.progress * 100).toInt()} %")
                            if (j.lastText.isNotBlank()) Text("Dernier texte lu : ${j.lastText}", style = MaterialTheme.typography.bodySmall)
                            Text("Vous pouvez quitter l'application : l'analyse continue en arrière-plan (notification).",
                                style = MaterialTheme.typography.labelSmall)
                            OutlinedButton(onClick = { VideoJobs.cancel(ctx) }) { Text("Annuler") }
                        }
                    }
                    return@Column
                }
                is VideoJobState.Done -> {
                    Card {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Terminé : ${j.events} textes.", Modifier.weight(1f))
                            Button(onClick = { VideoJobs.acknowledge(); onOpen(j.docId) }) { Text("Voir") }
                        }
                    }
                }
                is VideoJobState.Failed -> Card {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Échec : ${j.message}", Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { VideoJobs.acknowledge() }) { Text("OK") }
                    }
                }
                VideoJobState.Idle -> Unit
            }

            Text("Spécialement conçu pour les vidéos anciennes et de très mauvaise qualité (VHS, TV, écrans " +
                "cathodiques) : les images où le même texte reste affiché sont alignées puis moyennées pour " +
                "effacer le bruit, lues à plusieurs échelles, et les lectures votent caractère par caractère.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            // Old AVI / MKV files are often labelled "application/octet-stream" (or x-msvideo, x-matroska)
            // by the file manager: without these types they would not even be listed.
            Button(onClick = { pick.launch(VIDEO_TYPES) }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.VideoLibrary, null); Spacer(Modifier.width(8.dp)); Text(if (uri == null) "Choisir une vidéo" else "Changer de vidéo")
            }
            TextButton(onClick = { pick.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                Text("Ma vidéo n'apparaît pas ? Afficher tous les fichiers")
            }
            val u = uri ?: return@Column
            if (probing) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text("Lecture du fichier…")
                }
                return@Column
            }
            if (duration <= 0L) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Text("Impossible de lire cette vidéo : le fichier est peut-être abîmé, incomplet, ou ce n'est pas une vidéo.",
                        Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onErrorContainer)
                }
                return@Column
            }

            // ---------------- preview + ROI
            Box(Modifier.fillMaxWidth().aspectRatio(preview?.let { it.width.toFloat() / it.height } ?: (4f / 3f))) {
                preview?.let { b ->
                    Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    val c = MaterialTheme.colorScheme.primary
                    Canvas(Modifier.fillMaxSize()) {
                        val l = roi.left * size.width; val t = roi.top * size.height
                        val r = roi.right * size.width; val bt = roi.bottom * size.height
                        drawRect(Color.Black.copy(alpha = 0.45f), Offset.Zero, Size(size.width, t))
                        drawRect(Color.Black.copy(alpha = 0.45f), Offset(0f, bt), Size(size.width, size.height - bt))
                        drawRect(Color.Black.copy(alpha = 0.45f), Offset(0f, t), Size(l, bt - t))
                        drawRect(Color.Black.copy(alpha = 0.45f), Offset(r, t), Size(size.width - r, bt - t))
                        drawRect(c, Offset(l, t), Size(r - l, bt - t), style = Stroke(4f))
                    }
                } ?: Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            Text("Aperçu à ${VideoOcrCore.fmt((previewAt * duration).toLong())} / ${VideoOcrCore.fmt(duration)}",
                style = MaterialTheme.typography.labelSmall)
            Slider(previewAt, { previewAt = it })

            Text("Zone à lire", fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RoiPreset.entries.forEach { p -> FilterChip(preset == p, { preset = p }, label = { Text(p.label) }) }
            }
            if (preset == RoiPreset.CUSTOM) {
                Text("Haut / bas : ${(custom.top * 100).toInt()} % – ${(custom.bottom * 100).toInt()} %", style = MaterialTheme.typography.bodySmall)
                RangeSlider(custom.top..custom.bottom, { r -> if (r.endInclusive - r.start > 0.05f) custom = custom.copy(top = r.start, bottom = r.endInclusive) })
                Text("Gauche / droite : ${(custom.left * 100).toInt()} % – ${(custom.right * 100).toInt()} %", style = MaterialTheme.typography.bodySmall)
                RangeSlider(custom.left..custom.right, { r -> if (r.endInclusive - r.start > 0.05f) custom = custom.copy(left = r.start, right = r.endInclusive) })
            }

            Text("Portion de la vidéo : ${VideoOcrCore.fmt((range.start * duration).toLong())} → ${VideoOcrCore.fmt((range.endInclusive * duration).toLong())}",
                fontWeight = FontWeight.SemiBold)
            RangeSlider(range, { range = it })

            Text("Précision / vitesse", fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(2f to "Rapide (2 img/s)", 4f to "Équilibré (4 img/s)", 8f to "Maximum (8 img/s)").forEach { (v, l) ->
                    FilterChip(fps == v, { fps = v }, label = { Text(l) })
                }
            }
            val est = if (duration > 0) ((range.endInclusive - range.start) * duration / 1000f * fps * 0.18f / 60f) else 0f
            Text("Durée estimée sur OnePlus 15 : ~${"%.0f".format(est.coerceAtLeast(1f))} min (variable selon le contenu)",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            Text("Agrandissement avant lecture", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1.5f, 2f, 3f).forEach { v -> FilterChip(upscale == v, { upscale = v }, label = { Text("×${if (v % 1f == 0f) v.toInt() else v}") }) }
            }

            Text("Moteur", fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(EngineType.AUTO, EngineType.PADDLE, EngineType.MLKIT, EngineType.FUSION, EngineType.TESSERACT).forEach { e ->
                    FilterChip(engine == e, { engine = e }, label = { Text(e.label) })
                }
            }

            Text("Traitements", fontWeight = FontWeight.SemiBold)
            SwitchRow("Fusion temporelle (moyenne des images alignées)", fusion) { fusion = it }
            SwitchRow("Désentrelacer (vidéo TV / VHS)", deinterlace) { deinterlace = it }
            SwitchRow("Correction par dictionnaire FR/EN", spell) { spell = it }
            Text("Texte clair sur fond sombre (terminal, générique) :", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Auto", "Jamais inverser", "Toujours inverser").forEachIndexed { i, l -> FilterChip(invert == i, { invert = i }, label = { Text(l) }) }
            }

            Button(
                enabled = job !is VideoJobState.Running && duration > 0,
                modifier = Modifier.fillMaxWidth().height(56.dp),
                onClick = {
                    if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                    val opts = VideoOptions(
                        samplesPerSecond = fps, roi = roi, deinterlace = deinterlace, temporalFusion = fusion,
                        upscale = upscale, invert = invert,
                        startMs = (range.start * duration).toLong(),
                        endMs = if (range.endInclusive >= 0.999f) Long.MAX_VALUE else (range.endInclusive * duration).toLong(),
                    )
                    VideoJobs.start(ctx, VideoRequest(u, opts, engine, spell))
                }
            ) { Icon(Icons.Default.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text("Lancer l'analyse") }
        }
    }
}

@Composable
private fun SwitchRow(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(value, onChange)
    }
}

private val VIDEO_TYPES = arrayOf(
    "video/*", "application/octet-stream", "application/x-matroska", "application/x-msvideo",
    "application/x-troff-msvideo", "application/vnd.rn-realmedia", "application/mp4", "application/ogg",
)
