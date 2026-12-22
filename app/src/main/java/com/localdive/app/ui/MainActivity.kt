package com.localdive.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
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
        val downloader = app.controller.downloader

        // Query real filename & size via OpenableColumns (SAF URIs often hide names in lastPathSegment)
        var displayName = ""
        var fileSize = -1L
        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    displayName = cursor.getString(nameIdx).orEmpty()
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    fileSize = cursor.getLong(sizeIdx)
                }
            }
        }

        val safeName = displayName
            .ifBlank { uri.lastPathSegment?.substringAfterLast('/').orEmpty() }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")

        if (!safeName.endsWith(".litertlm", ignoreCase = true)) {
            Toast.makeText(
                this,
                "Please select a .litertlm model file (got: ${safeName.ifBlank { "unknown" }})",
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        val targetDir = downloader.modelsDir()
        val dest = File(targetDir, safeName)
        if (dest.exists() && fileSize > 0L && dest.length() == fileSize) {
            app.settings.update { it.copy(modelPath = dest.absolutePath) }
            Toast.makeText(this, "Selected existing model: $safeName", Toast.LENGTH_SHORT).show()
            return
        }

        if (fileSize > 0L && !downloader.hasEnoughStorage(fileSize)) {
            val needMb = (fileSize + 512L * 1024L * 1024L) / (1024L * 1024L)
            val freeMb = downloader.availableStorageBytes() / (1024L * 1024L)
            Toast.makeText(
                this,
                "Not enough storage to import $safeName (need ~${needMb} MB, free ${freeMb} MB)",
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        Toast.makeText(this, "Importing $safeName…", Toast.LENGTH_SHORT).show()
        Thread {
            val part = File(targetDir, "$safeName.part")
            val result = runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(part).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                } ?: error("Cannot open selected file")
                if (dest.exists()) dest.delete()
                if (!part.renameTo(dest)) {
                    part.copyTo(dest, overwrite = true)
                    part.delete()
                }
                dest.absolutePath
            }.onFailure {
                part.delete()
            }

            runOnUiThread {
                result.onSuccess { path ->
                    app.settings.update { it.copy(modelPath = path) }
                    Toast.makeText(this, "Model ready: $safeName", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(this, "Import failed: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }
}
