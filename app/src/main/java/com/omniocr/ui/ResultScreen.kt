package com.omniocr.ui

import android.content.Intent
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omniocr.MainViewModel
import com.omniocr.data.ExportFormat
import com.omniocr.image.PreprocessOptions
import com.omniocr.ocr.EngineType
import com.omniocr.ocr.Layout
import com.omniocr.ocr.OcrDocument
import com.omniocr.ocr.OcrPage
import com.omniocr.text.EntityExtractor
import com.omniocr.text.Speaker
import com.omniocr.text.Translator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResultScreen(vm: MainViewModel, docId: String, onBack: () -> Unit) {
    val docs by vm.history.docs.collectAsStateWithLifecycle()
    val doc = docs.firstOrNull { it.id == docId }
    if (doc == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    if (doc.isVideo) { VideoResultScreen(vm, doc, onBack); return }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pageIdx by rememberSaveable(docId) { mutableIntStateOf(0) }
    pageIdx = pageIdx.coerceIn(0, doc.pages.lastIndex.coerceAtLeast(0))
    val page = doc.pages.getOrNull(pageIdx)
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var allPages by rememberSaveable { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var showRename by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val speaker = remember { Speaker(ctx) }
    DisposableEffect(Unit) { onDispose { speaker.shutdown() } }

    var pendingExport by remember { mutableStateOf<File?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val f = pendingExport
        if (uri != null && f != null) {
            ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
            Toast.makeText(ctx, "Enregistré", Toast.LENGTH_SHORT).show()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(doc.title, maxLines = 1) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } },
                actions = {
                    IconButton(onClick = {
                        vm.copyToClipboard(if (allPages) doc.fullText else page?.text.orEmpty())
                        Toast.makeText(ctx, "Copié", Toast.LENGTH_SHORT).show()
                    }) { Icon(Icons.Default.ContentCopy, "Copier") }
                    IconButton(onClick = { shareText(ctx, if (allPages) doc.fullText else page?.text.orEmpty()) }) { Icon(Icons.Default.Share, "Partager") }
                    IconButton(onClick = { showExport = true }) { Icon(Icons.Default.FileDownload, "Exporter") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Plus") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Renommer") }, leadingIcon = { Icon(Icons.Default.Edit, null) },
                                onClick = { menu = false; showRename = true })
                            DropdownMenuItem(text = { Text(if (doc.pinned) "Désépingler" else "Épingler") }, leadingIcon = { Icon(Icons.Default.PushPin, null) },
                                onClick = { menu = false; vm.togglePin(doc.id) })
                            DropdownMenuItem(text = { Text("Lire à voix haute") }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.VolumeUp, null) },
                                onClick = { menu = false; speaker.speak(if (allPages) doc.fullText else page?.text.orEmpty(), page?.language) })
                            DropdownMenuItem(text = { Text("Arrêter la lecture") }, leadingIcon = { Icon(Icons.Default.Stop, null) },
                                onClick = { menu = false; speaker.stop() })
                            DropdownMenuItem(text = { Text("Créer un contact") }, leadingIcon = { Icon(Icons.Default.PersonAdd, null) },
                                onClick = {
                                    menu = false
                                    val t = page?.text.orEmpty()
                                    runCatching { ctx.startActivity(EntityExtractor.contactIntent(t, EntityExtractor.extract(t))) }
                                })
                            DropdownMenuItem(text = { Text("Supprimer") }, leadingIcon = { Icon(Icons.Default.Delete, null) },
                                onClick = { menu = false; vm.delete(doc.id); onBack() })
                        }
                    }
                }
            )
        }
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            if (doc.pages.size > 1) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = allPages, onClick = { allPages = !allPages }, label = { Text("Toutes les pages") })
                    doc.pages.indices.forEach { i ->
                        FilterChip(selected = !allPages && i == pageIdx, onClick = { allPages = false; pageIdx = i }, label = { Text("P. ${i + 1}") })
                    }
                }
            }
            PrimaryTabRow(selectedTabIndex = tab) {
                Tab(tab == 0, { tab = 0 }, text = { Text("Texte") }, icon = { Icon(Icons.AutoMirrored.Filled.Notes, null) })
                Tab(tab == 1, { tab = 1 }, text = { Text("Image") }, icon = { Icon(Icons.Default.Image, null) })
                Tab(tab == 2, { tab = 2 }, text = { Text("Outils") }, icon = { Icon(Icons.Default.AutoAwesome, null) })
                Tab(tab == 3, { tab = 3 }, text = { Text("Réglage") }, icon = { Icon(Icons.Default.Tune, null) })
            }
            if (page == null) return@Column
            when (tab) {
                0 -> TextTab(vm, doc, pageIdx, page, allPages)
                1 -> ImageTab(vm, doc, page)
                2 -> ToolsTab(vm, doc, page, allPages)
                3 -> RerunTab(vm, doc, pageIdx, page)
            }
        }
    }

    if (showExport) {
        AlertDialog(
            onDismissRequest = { showExport = false },
            confirmButton = { TextButton(onClick = { showExport = false }) { Text("Fermer") } },
            title = { Text("Exporter") },
            text = {
                Column {
                    ExportFormat.entries.forEach { f ->
                        ListItem(
                            headlineContent = { Text(f.label) },
                            trailingContent = {
                                Row {
                                    IconButton(onClick = {
                                        scope.launch {
                                            val file = withContext(Dispatchers.IO) { vm.exporter.export(doc, f) }
                                            pendingExport = file; saveLauncher.launch(file.name)
                                        }
                                    }) { Icon(Icons.Default.Save, "Enregistrer") }
                                    IconButton(onClick = {
                                        scope.launch {
                                            val file = withContext(Dispatchers.IO) { vm.exporter.export(doc, f) }
                                            shareFile(ctx, file, f.mime)
                                        }
                                    }) { Icon(Icons.Default.Share, "Partager") }
                                }
                            }
                        )
                    }
                }
            }
        )
    }
    if (showRename) {
        var name by remember { mutableStateOf(doc.title) }
        AlertDialog(
            onDismissRequest = { showRename = false },
            confirmButton = { TextButton(onClick = { vm.rename(doc.id, name); showRename = false }) { Text("OK") } },
            dismissButton = { TextButton(onClick = { showRename = false }) { Text("Annuler") } },
            title = { Text("Renommer") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true) }
        )
    }
}

@Composable
private fun TextTab(vm: MainViewModel, doc: OcrDocument, pageIdx: Int, page: OcrPage, allPages: Boolean) {
    var editing by remember(page.text) { mutableStateOf(false) }
    var draft by remember(page.text, editing) { mutableStateOf(page.text) }
    var showMarkdown by remember { mutableStateOf(false) }
    val words = remember(page.text) { page.text.split(Regex("\\s+")).count { it.isNotBlank() } }
    val conf = remember(page.lines) {
        val n = page.lines.sumOf { it.text.length }.coerceAtLeast(1)
        page.lines.sumOf { (it.confidence * it.text.length).toDouble() } / n
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AssistChip(onClick = {}, label = { Text(page.engine) }, leadingIcon = { Icon(Icons.Default.Memory, null, Modifier.size(16.dp)) })
            AssistChip(onClick = {}, label = { Text("${page.timeMs} ms") }, leadingIcon = { Icon(Icons.Default.Timer, null, Modifier.size(16.dp)) })
            AssistChip(onClick = {}, label = { Text("Confiance ${(conf * 100).toInt()} %") })
            AssistChip(onClick = {}, label = { Text("$words mots · ${page.text.length} car.") })
            page.language?.let { l -> AssistChip(onClick = {}, label = { Text(Locale.forLanguageTag(l).getDisplayLanguage(Locale.FRENCH)) }) }
        }
        if (!allPages) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!editing) {
                OutlinedButton(onClick = { editing = true }) { Icon(Icons.Default.Edit, null); Spacer(Modifier.width(4.dp)); Text("Modifier") }
                OutlinedButton(onClick = { vm.updatePageText(doc.id, pageIdx, Layout.reflow(page.text)) }) {
                    Icon(Icons.AutoMirrored.Filled.WrapText, null); Spacer(Modifier.width(4.dp)); Text("Paragraphes")
                }
                if (page.markdown != null) FilterChip(showMarkdown, { showMarkdown = !showMarkdown }, label = { Text("Markdown") })
            } else {
                Button(onClick = { vm.updatePageText(doc.id, pageIdx, draft); editing = false }) { Text("Enregistrer") }
                TextButton(onClick = { editing = false }) { Text("Annuler") }
            }
        }
        Spacer(Modifier.height(8.dp))
        if (editing && !allPages) {
            OutlinedTextField(draft, { draft = it }, Modifier.fillMaxSize().padding(bottom = 12.dp),
                textStyle = MaterialTheme.typography.bodyLarge)
        } else {
            val text = if (allPages) doc.pages.mapIndexed { i, p -> "── Page ${i + 1} ──\n${p.text}" }.joinToString("\n\n")
            else if (showMarkdown && page.markdown != null) page.markdown else page.text
            SelectionContainer(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Text(text.ifBlank { "Aucun texte détecté." }, style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 24.sp),
                    fontFamily = if (showMarkdown) FontFamily.Monospace else null, modifier = Modifier.padding(bottom = 24.dp))
            }
        }
    }
}

@Composable
private fun ImageTab(vm: MainViewModel, doc: OcrDocument, page: OcrPage) {
    val ctx = LocalContext.current
    val file = vm.history.imageFile(doc.id, page.imageFile)
    val bmp by produceState<android.graphics.Bitmap?>(null, file) { value = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(file.path) } }
    var showBoxes by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf<String?>(null) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val tState = rememberTransformableState { z, p, _ -> scale = (scale * z).coerceIn(1f, 8f); offset += p }
    var size by remember { mutableStateOf(IntSize.Zero) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(showBoxes, { showBoxes = !showBoxes }, label = { Text("Zones de texte") })
            Spacer(Modifier.width(8.dp))
            Text("Touchez une ligne pour la copier · pincez pour zoomer", style = MaterialTheme.typography.labelSmall)
        }
        val b = bmp ?: run { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return }
        Box(
            Modifier.fillMaxSize().onSizeChanged { size = it }.transformable(tState)
                .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y }
        ) {
            Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            if (showBoxes && size.width > 0) {
                val fit = minOf(size.width.toFloat() / b.width, size.height.toFloat() / b.height)
                val dx = (size.width - b.width * fit) / 2; val dy = (size.height - b.height * fit) / 2
                Canvas(Modifier.fillMaxSize().pointerInput(page) {
                    detectTapGestures { pos ->
                        val x = (pos.x - dx) / fit; val y = (pos.y - dy) / fit
                        page.lines.firstOrNull { it.box.bounds().contains(x, y) }?.let {
                            selected = it.text; vm.copyToClipboard(it.text)
                            Toast.makeText(ctx, "« ${it.text.take(40)} » copié", Toast.LENGTH_SHORT).show()
                        }
                    }
                }) {
                    for (l in page.lines) {
                        val p = l.box.p
                        if (l.box.bounds().width() <= 0f) continue
                        val c = when {
                            l.confidence >= 0.9f -> Color(0xFF2E7D32)
                            l.confidence >= 0.75f -> Color(0xFFF9A825)
                            else -> Color(0xFFC62828)
                        }
                        val path = Path().apply {
                            moveTo(p[0] * fit + dx, p[1] * fit + dy)
                            for (i in 1..3) lineTo(p[i * 2] * fit + dx, p[i * 2 + 1] * fit + dy); close()
                        }
                        drawPath(path, c.copy(alpha = if (l.text == selected) 0.35f else 0.12f))
                        drawPath(path, c, style = Stroke(1.5f / scale))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ToolsTab(vm: MainViewModel, doc: OcrDocument, page: OcrPage, allPages: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s by vm.settings.collectAsStateWithLifecycle()
    val text = if (allPages) doc.fullText else page.text
    val entities = remember(text) { EntityExtractor.extract(text) }
    var translated by remember(text) { mutableStateOf<String?>(null) }
    var translating by remember { mutableStateOf(false) }
    var langMenu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Éléments détectés", style = MaterialTheme.typography.titleMedium)
        if (entities.isEmpty()) Text("Aucun e-mail, téléphone, lien, IBAN, date ou montant trouvé.", style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            entities.forEach { e ->
                AssistChip(
                    onClick = {
                        val i = EntityExtractor.intentFor(e)
                        if (i != null) runCatching { ctx.startActivity(i) } else {
                            vm.copyToClipboard(e.value); Toast.makeText(ctx, "Copié", Toast.LENGTH_SHORT).show()
                        }
                    },
                    label = { Text("${e.type.label} : ${e.value}", maxLines = 1) }
                )
            }
        }
        val codes = if (allPages) doc.pages.flatMap { it.barcodes } else page.barcodes
        if (codes.isNotEmpty()) {
            Text("QR codes / codes-barres", style = MaterialTheme.typography.titleMedium)
            codes.forEach { c ->
                OutlinedCard(onClick = {
                    if (c.startsWith("http")) runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(c))) }
                    else { vm.copyToClipboard(c); Toast.makeText(ctx, "Copié", Toast.LENGTH_SHORT).show() }
                }) { Text(c, Modifier.padding(12.dp)) }
            }
        }
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Traduction (hors-ligne)", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Box {
                TextButton(onClick = { langMenu = true }) {
                    Text("→ " + Locale.forLanguageTag(s.translateTarget).getDisplayLanguage(Locale.FRENCH))
                }
                DropdownMenu(langMenu, { langMenu = false }) {
                    Translator.languages.forEach { (code, name) ->
                        DropdownMenuItem(text = { Text(name) }, onClick = { langMenu = false; vm.updateSettings { it.copy(translateTarget = code) } })
                    }
                }
            }
        }
        Button(enabled = !translating && text.isNotBlank(), onClick = {
            translating = true
            scope.launch {
                translated = runCatching {
                    val src = page.language ?: vm.ocr.identifyLanguage(text)
                    Translator.translate(text, src, s.translateTarget)
                }.getOrElse { "Erreur : ${it.message}" }
                translating = false
            }
        }) {
            if (translating) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Default.Translate, null)
            Spacer(Modifier.width(8.dp)); Text("Traduire")
        }
        Text("Le modèle de langue (~30 Mo) est téléchargé une seule fois puis la traduction fonctionne sans Internet.",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        translated?.let { t ->
            Card { SelectionContainer { Text(t, Modifier.padding(12.dp)) } }
            Row {
                TextButton(onClick = { vm.copyToClipboard(t) }) { Text("Copier la traduction") }
                TextButton(onClick = { shareText(ctx, t) }) { Text("Partager") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RerunTab(vm: MainViewModel, doc: OcrDocument, pageIdx: Int, page: OcrPage) {
    val s by vm.settings.collectAsStateWithLifecycle()
    var engine by remember { mutableStateOf(s.engine) }
    var opts by remember {
        mutableStateOf(PreprocessOptions(deskew = s.autoDeskew, enhance = s.enhance, denoise = s.denoise, binarize = s.binarize, upscaleSmall = s.upscaleSmall))
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Relancer cette page avec d'autres réglages", style = MaterialTheme.typography.titleMedium)
        Text("Moteur", fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            EngineType.entries.forEach { e -> FilterChip(engine == e, { engine = e }, label = { Text(e.label) }) }
        }
        Text(engine.description, style = MaterialTheme.typography.bodySmall)
        Text("Image", fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(opts.autoCrop, { opts = opts.copy(autoCrop = !opts.autoCrop) }, label = { Text("Recadrage auto") })
            FilterChip(opts.deskew, { opts = opts.copy(deskew = !opts.deskew) }, label = { Text("Redresser") })
            FilterChip(opts.enhance, { opts = opts.copy(enhance = !opts.enhance) }, label = { Text("Contraste (CLAHE)") })
            FilterChip(opts.sharpen, { opts = opts.copy(sharpen = !opts.sharpen) }, label = { Text("Netteté") })
            FilterChip(opts.denoise, { opts = opts.copy(denoise = !opts.denoise) }, label = { Text("Débruitage") })
            FilterChip(opts.grayscale, { opts = opts.copy(grayscale = !opts.grayscale) }, label = { Text("Niveaux de gris") })
            FilterChip(opts.binarize, { opts = opts.copy(binarize = !opts.binarize) }, label = { Text("Noir & blanc") })
            FilterChip(opts.upscaleSmall, { opts = opts.copy(upscaleSmall = !opts.upscaleSmall) }, label = { Text("Agrandir petites images") })
        }
        Text("Rotation : ${opts.rotation}°", fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(0, 90, 180, 270).forEach { r -> FilterChip(opts.rotation == r, { opts = opts.copy(rotation = r) }, label = { Text("$r°") }) }
        }
        Button(onClick = { vm.reprocessPage(doc.id, pageIdx, engine, opts) }, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Refresh, null); Spacer(Modifier.width(8.dp)); Text("Relancer l'OCR")
        }
        Text("Astuce : pour une photo floue ou peu contrastée, essayez « Netteté » + « Contraste ». Pour un document " +
            "photographié de biais, « Recadrage auto ». Pour du manuscrit, le moteur Claude Vision est de loin le plus précis.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Actuel : ${page.engine}", style = MaterialTheme.typography.labelSmall)
    }
}

fun shareText(ctx: android.content.Context, text: String) {
    ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Partager le texte"))
}

fun shareFile(ctx: android.content.Context, file: File, mime: String) {
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
    ctx.startActivity(Intent.createChooser(
        Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        "Partager"))
}
