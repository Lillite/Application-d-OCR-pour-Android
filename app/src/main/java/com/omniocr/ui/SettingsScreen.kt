package com.omniocr.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omniocr.BuildConfig
import com.omniocr.MainViewModel
import com.omniocr.data.Accelerator
import com.omniocr.data.MlKitScript
import com.omniocr.data.ModelManager
import com.omniocr.data.PaddleQuality
import com.omniocr.data.RemoteModel
import com.omniocr.ocr.EngineType
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(vm: MainViewModel, onBack: () -> Unit) {
    val s by vm.settings.collectAsStateWithLifecycle()
    @Suppress("UNUSED_VARIABLE") val modelsVersion by vm.models.version.collectAsStateWithLifecycle()
    val downloads by vm.models.downloads.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    fun dl(m: RemoteModel) = scope.launch { runCatching { vm.models.download(m) } }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Réglages") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } })
    }) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item { Section("Moteur par défaut") }
            item {
                Column {
                    EngineType.entries.forEach { e ->
                        Row(Modifier.fillMaxWidth().clickable { vm.updateSettings { it.copy(engine = e) } }.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(s.engine == e, { vm.updateSettings { it.copy(engine = e) } })
                            Column { Text(e.label); Text(e.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    }
                }
            }

            item { Section("Google ML Kit") }
            item {
                Text("Écriture (aussi utilisée pour le texte en direct)", style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MlKitScript.entries.forEach { m -> FilterChip(s.mlkitScript == m, { vm.updateSettings { it.copy(mlkitScript = m) } }, label = { Text(m.label) }) }
                }
            }

            item { Section("PaddleOCR PP-OCRv5") }
            item {
                Text("Modèle de reconnaissance (langue)", style = MaterialTheme.typography.bodyMedium)
            }
            vm.models.paddleRecModels.forEach { m ->
                item(key = m.id) {
                    val id = m.id.removePrefix("rec_")
                    ModelRow(vm, m, downloads[m.id], selected = s.paddleRec == id, selectable = !id.endsWith("_server"),
                        onSelect = { vm.updateSettings { it.copy(paddleRec = id) } }, onDownload = { dl(m) })
                }
            }
            item {
                ModelRow(vm, vm.models.paddleDetServer, downloads[vm.models.paddleDetServer.id], selected = false, selectable = false,
                    onSelect = {}, onDownload = { dl(vm.models.paddleDetServer) })
            }
            item {
                Text("Qualité", style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PaddleQuality.entries.forEach { q -> FilterChip(s.paddleQuality == q, { vm.updateSettings { it.copy(paddleQuality = q) } }, label = { Text(q.label) }) }
                }
                Text("Le mode Server utilise les modèles « server » s'ils sont téléchargés (détection + chinois), sinon les modèles mobiles.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item { Toggle("Détection d'orientation des lignes (texte à l'envers)", s.paddleAngleCls) { v -> vm.updateSettings { it.copy(paddleAngleCls = v) } } }
            item {
                Text("Résolution de détection : ${s.detLimitSide} px", style = MaterialTheme.typography.bodyMedium)
                Slider(s.detLimitSide.toFloat(), { v -> vm.updateSettings { it.copy(detLimitSide = (v / 32).toInt() * 32) } }, valueRange = 640f..3200f, steps = 0)
                Text("Plus haut = petits caractères mieux détectés, mais plus lent. 1600 est idéal pour un OnePlus 15 ; 2400+ pour les pages très denses.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item {
                Text("Accélération ONNX Runtime", style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Accelerator.entries.forEach { a -> FilterChip(s.accelerator == a, { vm.updateSettings { it.copy(accelerator = a) } }, label = { Text(a.label) }) }
                }
                Text("Threads : ${s.threads}", style = MaterialTheme.typography.bodyMedium)
                Slider(s.threads.toFloat(), { v -> vm.updateSettings { it.copy(threads = v.toInt()) } }, valueRange = 1f..8f, steps = 6)
            }

            item { Section("Tesseract 5") }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(!s.tessBest, { vm.updateSettings { it.copy(tessBest = false) } }, label = { Text("tessdata_fast") })
                    FilterChip(s.tessBest, { vm.updateSettings { it.copy(tessBest = true) } }, label = { Text("tessdata_best (plus précis)") })
                }
                Text("Langues actives : ${s.tessLangs}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Text("Cochez pour activer (combinaison possible, ex. fra+eng). Téléchargement automatique depuis github.com/tesseract-ocr.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ModelManager.TESS_LANGUAGES.forEach { (code, name) ->
                item(key = "tess_$code") {
                    val m = vm.models.tessModel(code, s.tessBest)
                    val active = code in s.tessLangs.split('+')
                    val state = downloads[m.id]
                    val installed = vm.models.isDownloaded(m)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(active, { on ->
                            val list = s.tessLangs.split('+').filter { it.isNotBlank() }.toMutableList()
                            if (on) { list += code; if (!installed) dl(m) } else list -= code
                            vm.updateSettings { it.copy(tessLangs = list.distinct().joinToString("+")) }
                        })
                        Column(Modifier.weight(1f)) {
                            Text("$name ($code)")
                            if (state?.running == true) LinearProgressIndicator(progress = { state.progress }, Modifier.fillMaxWidth())
                            state?.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall) }
                        }
                        if (installed) IconButton({ vm.models.delete(m) }) { Icon(Icons.Default.DeleteOutline, "Supprimer") }
                        else if (state?.running != true) IconButton({ dl(m) }) { Icon(Icons.Default.Download, "Télécharger") }
                    }
                }
            }

            item { Section("Prétraitement d'image") }
            item { Toggle("Recadrage auto des photos (détection de la feuille)", s.autoCropCamera) { v -> vm.updateSettings { it.copy(autoCropCamera = v) } } }
            item { Toggle("Redressement automatique (Tesseract / Fusion)", s.autoDeskew) { v -> vm.updateSettings { it.copy(autoDeskew = v) } } }
            item { Toggle("Amélioration du contraste (CLAHE)", s.enhance) { v -> vm.updateSettings { it.copy(enhance = v) } } }
            item { Toggle("Débruitage", s.denoise) { v -> vm.updateSettings { it.copy(denoise = v) } } }
            item { Toggle("Binarisation adaptative (noir & blanc)", s.binarize) { v -> vm.updateSettings { it.copy(binarize = v) } } }
            item { Toggle("Agrandir les petites images", s.upscaleSmall) { v -> vm.updateSettings { it.copy(upscaleSmall = v) } } }

            item { Section("Claude Vision (optionnel, cloud)") }
            item {
                var visible by remember { mutableStateOf(false) }
                var key by remember(s.claudeApiKey) { mutableStateOf(s.claudeApiKey) }
                OutlinedTextField(key, { key = it; vm.updateSettings { st -> st.copy(claudeApiKey = it.trim()) } },
                    Modifier.fillMaxWidth(), label = { Text("Clé API Anthropic") }, singleLine = true,
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = { IconButton({ visible = !visible }) { Icon(if (visible) Icons.Default.VisibilityOff else Icons.Default.Visibility, null) } })
                var model by remember(s.claudeModel) { mutableStateOf(s.claudeModel) }
                OutlinedTextField(model, { model = it; vm.updateSettings { st -> st.copy(claudeModel = it.trim()) } },
                    Modifier.fillMaxWidth(), label = { Text("Modèle") }, singleLine = true)
                Toggle("Sortie Markdown (titres, listes, tableaux)", s.claudeMarkdown) { v -> vm.updateSettings { it.copy(claudeMarkdown = v) } }
                Text("Clé créée sur console.anthropic.com. L'image est envoyée à l'API Anthropic uniquement quand ce moteur est utilisé. " +
                    "Tous les autres moteurs fonctionnent 100 % hors-ligne.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            item { Section("Général") }
            item { Toggle("Détecter QR codes & codes-barres", s.detectBarcodes) { v -> vm.updateSettings { it.copy(detectBarcodes = v) } } }
            item { Toggle("Conserver l'historique", s.keepHistory) { v -> vm.updateSettings { it.copy(keepHistory = v) } } }
            item { Toggle("Copier automatiquement le texte", s.autoCopy) { v -> vm.updateSettings { it.copy(autoCopy = v) } } }
            item { Toggle("Couleurs dynamiques (Material You)", s.dynamicColor) { v -> vm.updateSettings { it.copy(dynamicColor = v) } } }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("Système", "Clair", "Sombre").forEachIndexed { i, l ->
                        FilterChip(s.darkMode == i, { vm.updateSettings { it.copy(darkMode = i) } }, label = { Text(l) })
                    }
                }
            }
            item {
                var confirm by remember { mutableStateOf(false) }
                OutlinedButton(onClick = { confirm = true }) { Icon(Icons.Default.DeleteSweep, null); Spacer(Modifier.width(6.dp)); Text("Effacer tout l'historique") }
                if (confirm) AlertDialog(onDismissRequest = { confirm = false },
                    confirmButton = { TextButton({ scope.launch { vm.history.clear() }; confirm = false }) { Text("Effacer") } },
                    dismissButton = { TextButton({ confirm = false }) { Text("Annuler") } },
                    title = { Text("Tout effacer ?") })
            }
            item {
                Spacer(Modifier.height(16.dp))
                Text("OmniOCR ${BuildConfig.VERSION_NAME} — ML Kit · PaddleOCR PP-OCRv5 (ONNX Runtime) · Tesseract 5 · OpenCV · Claude",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
            }
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 18.dp, bottom = 4.dp))
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, onChange)
    }
}

@Composable
private fun ModelRow(vm: MainViewModel, m: RemoteModel, state: com.omniocr.data.DownloadState?, selected: Boolean, selectable: Boolean,
                     onSelect: () -> Unit, onDownload: () -> Unit) {
    val available = vm.models.isAvailable(m)
    Row(Modifier.fillMaxWidth().clickable(enabled = available && selectable, onClick = onSelect).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (selectable) RadioButton(selected, onSelect, enabled = available) else Spacer(Modifier.width(48.dp))
        Column(Modifier.weight(1f)) {
            Text(m.label)
            Text(when {
                m.bundledAsset != null -> "Inclus dans l'application"
                available -> "Installé (${m.sizeMb} Mo)"
                else -> "${m.sizeMb} Mo à télécharger"
            }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (state?.running == true) LinearProgressIndicator(progress = { state.progress }, Modifier.fillMaxWidth())
            state?.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall) }
        }
        when {
            m.bundledAsset != null -> Unit
            available -> IconButton({ vm.models.delete(m) }) { Icon(Icons.Default.DeleteOutline, "Supprimer") }
            state?.running != true -> IconButton(onDownload) { Icon(Icons.Default.Download, "Télécharger") }
        }
    }
}
