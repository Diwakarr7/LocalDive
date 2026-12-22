package com.localdive.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.localdive.app.LocalDiveApp
import com.localdive.app.overlay.FloatingBubbleService
import com.localdive.app.ui.theme.LocalDiveTheme
import java.io.File
import java.io.FileOutputStream

class MainActivity : ComponentActivity() {
    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    private val modelPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importModelFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestBasicPermissions()
        val app = LocalDiveApp.instance
        setContent {
            LocalDiveTheme {
                MainScreen(
                    settings = app.settings,
                    controller = app.controller,
                    onOpenAccessibility = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onOpenOverlay = {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName"),
                            )
                        )
                    },
                    onOpenAppBatterySettings = {
                        startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:$packageName"),
                            )
                        )
                    },
                    onPickLocalModel = {
                        modelPickerLauncher.launch(arrayOf("*/*"))
                    },
                    onToggleOverlay = { enable ->
                        val intent = Intent(this, FloatingBubbleService::class.java)
                        if (enable) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                startForegroundService(intent)
                            } else {
                                startService(intent)
                            }
                        } else {
                            stopService(intent)
                        }
                    },
                    canDrawOverlays = { Settings.canDrawOverlays(this) },
                )
            }
        }
    }

    private fun requestBasicPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            runtimePermissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun importModelFromUri(uri: Uri) {
        val app = LocalDiveApp.instance
        Thread {
            runCatching {
                val targetDir = app.controller.downloader.modelsDir()
                val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.endsWith(".litertlm") }
                    ?: "imported_model.litertlm"
                val dest = File(targetDir, name)
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dest).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                } ?: error("Cannot open selected file")
                app.settings.update { it.copy(modelPath = dest.absolutePath) }
            }
        }.start()
    }
}
