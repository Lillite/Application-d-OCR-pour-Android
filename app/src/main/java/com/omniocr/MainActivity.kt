package com.omniocr

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.omniocr.ui.CameraScreen
import com.omniocr.ui.CrashReportDialog
import com.omniocr.ui.HistoryScreen
import com.omniocr.ui.HomeScreen
import com.omniocr.ui.JobOverlay
import com.omniocr.ui.OmniTheme
import com.omniocr.ui.ResultScreen
import com.omniocr.ui.SettingsScreen
import com.omniocr.ui.VideoScreen

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleIntent(intent)
        val startCamera = intent?.getBooleanExtra(EXTRA_CAMERA, false) == true
        setContent {
            val s by vm.settings.collectAsStateWithLifecycle()
            OmniTheme(s.darkMode, s.dynamicColor) {
                val nav = rememberNavController()
                LaunchedEffect(Unit) {
                    vm.openDoc.collect { id ->
                        nav.navigate("result/$id") { popUpTo("home") }
                    }
                }
                LaunchedEffect(Unit) { vm.routes.collect { r -> nav.navigate(r) { launchSingleTop = true } } }
                NavHost(nav, startDestination = if (startCamera) "camera" else "home") {
                    composable("home") {
                        HomeScreen(vm,
                            onCamera = { nav.navigate("camera") },
                            onVideo = { nav.navigate("video") },
                            onHistory = { nav.navigate("history") },
                            onSettings = { nav.navigate("settings") },
                            onOpen = { nav.navigate("result/$it") })
                    }
                    composable("camera") { CameraScreen(vm, onBack = { if (!nav.popBackStack()) nav.navigate("home") }) }
                    composable("history") { HistoryScreen(vm, onBack = { nav.popBackStack() }, onOpen = { nav.navigate("result/$it") }) }
                    composable("video") { VideoScreen(vm, onBack = { if (!nav.popBackStack()) nav.navigate("home") }, onOpen = { nav.navigate("result/$it") }) }
                    composable("settings") { SettingsScreen(vm, onBack = { nav.popBackStack() }) }
                    composable("result/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { e ->
                        ResultScreen(vm, e.arguments?.getString("id") ?: "", onBack = { if (!nav.popBackStack()) nav.navigate("home") })
                    }
                }
                JobOverlay(vm)
                CrashReportDialog()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** "Share to OmniOCR" from any app (images, screenshots, PDFs). */
    private fun handleIntent(intent: Intent?) {
        intent ?: return
        intent.getStringExtra(EXTRA_DOC)?.let { id ->
            com.omniocr.video.VideoJobs.acknowledge(); vm.navigate("result/$id"); return
        }
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            )
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)) ?: emptyList()
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            else -> emptyList()
        }
        if (uris.isEmpty()) return
        val videos = uris.filter { (contentResolver.getType(it) ?: intent.type ?: "").startsWith("video/") }
        if (videos.isNotEmpty()) {
            vm.pendingVideo.value = videos.first(); vm.navigate("video")
        } else vm.processUris(uris)
    }

    companion object {
        const val EXTRA_CAMERA = "open_camera"
        const val EXTRA_DOC = "open_doc"
    }
}
