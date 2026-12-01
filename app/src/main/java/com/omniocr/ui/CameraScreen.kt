package com.omniocr.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Rect
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.mlkit.vision.MlKitAnalyzer
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.mlkit.vision.text.Text
import com.omniocr.MainViewModel
import java.io.File

@Composable
fun CameraScreen(vm: MainViewModel, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) perm.launch(Manifest.permission.CAMERA) }
    if (!granted) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Autorisation caméra requise")
                Button(onClick = { perm.launch(Manifest.permission.CAMERA) }) { Text("Autoriser") }
                TextButton(onClick = onBack) { Text("Retour") }
            }
        }
        return
    }
    LiveCamera(vm, onBack)
}

@Composable
private fun LiveCamera(vm: MainViewModel, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val s by vm.settings.collectAsStateWithLifecycle()
    var live by remember { mutableStateOf(true) }
    var torch by remember { mutableStateOf(false) }
    var liveText by remember { mutableStateOf<Text?>(null) }
    var frozen by remember { mutableStateOf(false) }
    var capturing by remember { mutableStateOf(false) }

    val controller = remember {
        LifecycleCameraController(ctx).apply {
            setEnabledUseCases(CameraController.IMAGE_CAPTURE or CameraController.IMAGE_ANALYSIS)
            imageCaptureMode = ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
        }
    }
    val recognizer = remember(s.mlkitScript) { vm.ocr.mlkit.recognizer(s.mlkitScript) }

    DisposableEffect(live, recognizer) {
        val executor = ContextCompat.getMainExecutor(ctx)
        if (live) {
            controller.setImageAnalysisAnalyzer(executor,
                MlKitAnalyzer(listOf(recognizer), androidx.camera.core.ImageAnalysis.COORDINATE_SYSTEM_VIEW_REFERENCED, executor) { result ->
                    if (!frozen) liveText = result.getValue(recognizer)
                })
        } else { controller.clearImageAnalysisAnalyzer(); liveText = null }
        onDispose { controller.clearImageAnalysisAnalyzer() }
    }
    LaunchedEffect(torch) { controller.enableTorch(torch) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { c ->
                PreviewView(c).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    this.controller = controller
                    controller.bindToLifecycle(lifecycle)
                }
            }
        )
        // Live text overlay (view coordinates thanks to COORDINATE_SYSTEM_VIEW_REFERENCED)
        val t = liveText
        if (t != null) {
            val primary = MaterialTheme.colorScheme.primary
            Canvas(Modifier.fillMaxSize()) {
                for (b in t.textBlocks) for (l in b.lines) {
                    val pts = l.cornerPoints
                    if (pts != null && pts.size == 4) {
                        val path = androidx.compose.ui.graphics.Path().apply {
                            moveTo(pts[0].x.toFloat(), pts[0].y.toFloat())
                            for (i in 1..3) lineTo(pts[i].x.toFloat(), pts[i].y.toFloat()); close()
                        }
                        drawPath(path, primary.copy(alpha = 0.25f))
                        drawPath(path, primary, style = Stroke(2f))
                    } else l.boundingBox?.let { r: Rect ->
                        drawRect(primary, Offset(r.left.toFloat(), r.top.toFloat()), Size(r.width().toFloat(), r.height().toFloat()), style = Stroke(2f))
                    }
                }
            }
        }

        // Top bar
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(Icons.AutoMirrored.Filled.ArrowBack, "Retour", onClick = onBack)
            Spacer(Modifier.weight(1f))
            RoundIcon(if (live) Icons.Default.TextFields else Icons.Default.FormatClear, "Texte en direct", active = live) { live = !live }
            Spacer(Modifier.width(8.dp))
            RoundIcon(if (torch) Icons.Default.FlashOn else Icons.Default.FlashOff, "Flash", active = torch) { torch = !torch }
        }

        // Bottom: live text preview + actions
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            val txt = liveText?.text.orEmpty()
            if (live && txt.isNotBlank()) {
                Surface(shape = MaterialTheme.shapes.large, color = Color.Black.copy(alpha = 0.6f), modifier = Modifier.fillMaxWidth().heightIn(max = 140.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(txt.take(400), color = Color.White, style = MaterialTheme.typography.bodySmall, maxLines = 5)
                        Row {
                            TextButton(onClick = {
                                vm.copyToClipboard(txt); Toast.makeText(ctx, "Texte copié", Toast.LENGTH_SHORT).show()
                            }) { Icon(Icons.Default.ContentCopy, null); Spacer(Modifier.width(4.dp)); Text("Copier") }
                            TextButton(onClick = { frozen = !frozen }) {
                                Icon(if (frozen) Icons.Default.PlayArrow else Icons.Default.Pause, null); Spacer(Modifier.width(4.dp))
                                Text(if (frozen) "Reprendre" else "Figer")
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
            Box(
                Modifier.size(78.dp).border(4.dp, Color.White, CircleShape).padding(8.dp)
                    .background(if (capturing) Color.Gray else Color.White, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                IconButton(enabled = !capturing, modifier = Modifier.fillMaxSize(), onClick = {
                    capturing = true
                    val f = File(ctx.cacheDir, "capture_${System.currentTimeMillis()}.jpg")
                    controller.takePicture(ImageCapture.OutputFileOptions.Builder(f).build(), ContextCompat.getMainExecutor(ctx),
                        object : ImageCapture.OnImageSavedCallback {
                            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                                capturing = false
                                vm.processUris(listOf(output.savedUri ?: android.net.Uri.fromFile(f)), fromCamera = true)
                            }
                            override fun onError(exception: ImageCaptureException) {
                                capturing = false
                                Toast.makeText(ctx, "Erreur capture : ${exception.message}", Toast.LENGTH_LONG).show()
                            }
                        })
                }) { Icon(Icons.Default.DocumentScanner, "Capturer", tint = Color.Black) }
            }
            Text("Moteur : ${s.engine.label}", color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(top = 6.dp))
        }
    }
}

@Composable
private fun RoundIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, active: Boolean = false, onClick: () -> Unit) {
    FilledIconButton(onClick = onClick, colors = IconButtonDefaults.filledIconButtonColors(
        containerColor = if (active) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.5f),
        contentColor = Color.White)) { Icon(icon, desc) }
}
