package com.localdive.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.localdive.app.accessibility.DiveAccessibilityService
import com.localdive.app.agent.AgentController
import com.localdive.app.agent.AgentUiState
import com.localdive.app.agent.StepLogEntry
import com.localdive.app.core.AppSettings
import com.localdive.app.core.ComputeBackend
import com.localdive.app.core.NativeCore
import com.localdive.app.core.ProviderMode
import com.localdive.app.core.SettingsSnapshot
import com.localdive.app.model.DownloadState
import com.localdive.app.model.ModelCatalog
import com.localdive.app.model.ModelStatus
import com.localdive.app.overlay.FloatingBubbleService
import kotlinx.coroutines.launch

@Composable
fun MainScreen(
    settings: AppSettings,
    controller: AgentController,
    onOpenAccessibility: () -> Unit,
    onOpenOverlay: () -> Unit,
    onOpenAppBatterySettings: () -> Unit,
    onPickLocalModel: () -> Unit,
    onToggleOverlay: (Boolean) -> Unit,
    canDrawOverlays: () -> Boolean,
) {
    val cfg by settings.state.collectAsStateWithLifecycle()
    val ui by controller.state.collectAsStateWithLifecycle()
    val a11yReady by DiveAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val downloadState by controller.downloader.state.collectAsStateWithLifecycle()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
        ) {
            // Adaptive two-pane layout for OnePlus Pad 3 (13.2" 7:5 display)
            val isTablet = maxWidth >= 780.dp
            if (isTablet) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1.1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        HeaderCard(ui)
                        PermissionsCard(a11yReady, canDrawOverlays(), onOpenAccessibility, onOpenOverlay, onOpenAppBatterySettings, onToggleOverlay)
                        ModelCard(cfg, ui, downloadState, settings, controller, onPickLocalModel)
                        PerformanceAndSafetyCard(cfg, ui, settings, controller)
                    }
                    Column(
                        modifier = Modifier.weight(0.95f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CommandCard(ui, controller)
                        LogCard(ui, controller, Modifier.weight(1f))
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HeaderCard(ui)
                    CommandCard(ui, controller)
                    PermissionsCard(a11yReady, canDrawOverlays(), onOpenAccessibility, onOpenOverlay, onOpenAppBatterySettings, onToggleOverlay)
                    ModelCard(cfg, ui, downloadState, settings, controller, onPickLocalModel)
                    PerformanceAndSafetyCard(cfg, ui, settings, controller)
                    LogCard(ui, controller, Modifier.height(340.dp))
                }
            }
        }
    }
}

@Composable
private fun HeaderCard(ui: AgentUiState) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp)) {
            Text("LocalDive", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "Zero-subscription Android screen agent · ${NativeCore.version()}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(8.dp))
            val modelLabel = when (val s = ui.modelStatus) {
                is ModelStatus.Unloaded -> "Model: Unloaded (auto-loads on task)"
                is ModelStatus.Loading -> "Model: ${s.detail}"
                is ModelStatus.Ready -> "Model: Ready · ${s.label}"
                is ModelStatus.Error -> "Model Error: ${s.message}"
            }
            Text(modelLabel, style = MaterialTheme.typography.bodyMedium)
            Text(
                "Status: ${ui.statusText} · Last prompt ~${ui.lastScreenTokens} tok${if (ui.lastStepDeltaSaved) " (delta)" else ""}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PermissionsCard(
    a11yReady: Boolean,
    overlayReady: Boolean,
    onOpenAccessibility: () -> Unit,
    onOpenOverlay: () -> Unit,
    onOpenAppBatterySettings: () -> Unit,
    onToggleOverlay: (Boolean) -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Setup & OxygenOS Keep-Alive", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpenAccessibility, modifier = Modifier.weight(1f)) {
                    Text(if (a11yReady) "Accessibility: ON" else "Enable Accessibility")
                }
                OutlinedButton(onClick = onOpenOverlay, modifier = Modifier.weight(1f)) {
                    Text(if (overlayReady) "Overlay: ON" else "Allow Overlay")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpenAppBatterySettings, modifier = Modifier.weight(1f)) {
                    Text("Battery: Unrestricted")
                }
                Button(
                    onClick = { onToggleOverlay(!FloatingBubbleService.isRunning) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (FloatingBubbleService.isRunning) "Hide Pill" else "Launch Pill")
                }
            }
            Text(
                "OnePlus Pad 3 tip: lock LocalDive in Recents and set Battery → Allow background activity so OxygenOS keeps the floating pill alive.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ModelCard(
    cfg: SettingsSnapshot,
    ui: AgentUiState,
    downloadState: DownloadState,
    settings: AppSettings,
    controller: AgentController,
    onPickLocalModel: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Local Model Backend", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ProviderMode.entries.forEach { mode ->
                    FilterChip(
                        selected = cfg.providerMode == mode,
                        onClick = { settings.update { it.copy(providerMode = mode) } },
                        label = { Text(mode.label) },
                    )
                }
            }

            if (cfg.providerMode == ProviderMode.ON_DEVICE_LITERT) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ComputeBackend.entries.forEach { backend ->
                        FilterChip(
                            selected = cfg.backend == backend,
                            onClick = { settings.update { it.copy(backend = backend) } },
                            label = { Text(backend.label) },
                        )
                    }
                }
                Text(
                    "Selected: ${cfg.modelPath.ifBlank { "None yet" }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onPickLocalModel, modifier = Modifier.weight(1f)) {
                        Text("Pick .litertlm")
                    }
                    Button(onClick = { controller.preloadModel() }, modifier = Modifier.weight(1f)) {
                        Text("Load")
                    }
                    OutlinedButton(onClick = { controller.unloadModel() }) {
                        Text("Free RAM")
                    }
                }

                Text("Download free models (Hugging Face, Wi-Fi):", style = MaterialTheme.typography.labelLarge)
                ModelCatalog.presets.forEach { preset ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text("${preset.title} · ${preset.approxSizeLabel}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(preset.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OutlinedButton(
                            enabled = downloadState !is DownloadState.Downloading,
                            onClick = {
                                scope.launch {
                                    val res = controller.downloader.download(preset)
                                    res.onSuccess { path ->
                                        settings.update { it.copy(modelPath = path) }
                                    }
                                }
                            },
                        ) {
                            Text("Get")
                        }
                    }
                }

                when (downloadState) {
                    is DownloadState.Downloading -> {
                        val mb = downloadState.downloadedBytes / (1024 * 1024)
                        val totalMb = if (downloadState.totalBytes > 0) downloadState.totalBytes / (1024 * 1024) else 0
                        Text("Downloading ${downloadState.fileName}: $mb / $totalMb MB", style = MaterialTheme.typography.bodySmall)
                        if (downloadState.totalBytes > 0) {
                            LinearProgressIndicator(
                                progress = { (downloadState.downloadedBytes.toFloat() / downloadState.totalBytes.toFloat()).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        OutlinedButton(onClick = { controller.downloader.cancel() }) { Text("Cancel Download") }
                    }
                    is DownloadState.Completed -> Text("Downloaded: ${downloadState.filePath}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF4ADE80))
                    is DownloadState.Failed -> Text("Download failed: ${downloadState.message}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    DownloadState.Idle -> Unit
                }
            } else {
                OutlinedTextField(
                    value = cfg.lanBaseUrl,
                    onValueChange = { v -> settings.update { it.copy(lanBaseUrl = v) } },
                    label = { Text("LAN Server URL (Ollama / LM Studio)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = cfg.lanModel,
                    onValueChange = { v -> settings.update { it.copy(lanModel = v) } },
                    label = { Text("Model Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = { controller.preloadModel() }) {
                    Text("Test LAN Connection")
                }
            }
        }
    }
}

@Composable
private fun PerformanceAndSafetyCard(
    cfg: SettingsSnapshot,
    ui: AgentUiState,
    settings: AppSettings,
    controller: AgentController,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Rust Core & Snapdragon 8 Elite Tuning", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            ToggleRow("MTP speculative decoding (faster GPU decode)", cfg.enableMtp) { v -> settings.update { it.copy(enableMtp = v) } }
            ToggleRow("UI-tree delta diffing (fewer prefill tokens)", cfg.enableDeltaDiff) { v -> settings.update { it.copy(enableDeltaDiff = v) } }
            ToggleRow("Local skill cache (${ui.cachedSkillCount} saved macros)", cfg.enableSkillCache) { v -> settings.update { it.copy(enableSkillCache = v) } }
            ToggleRow("Vision screenshot fallback (NEON 768px JPEG)", cfg.enableVisionFallback) { v -> settings.update { it.copy(enableVisionFallback = v) } }
            ToggleRow("Enable thinking tokens (slower, deeper)", cfg.enableThinking) { v -> settings.update { it.copy(enableThinking = v) } }
            ToggleRow("Confirm risky actions (Pay / UPI / Send / Delete)", cfg.confirmRiskyActions) { v -> settings.update { it.copy(confirmRiskyActions = v) } }
            ToggleRow("Strict: confirm every app launch & text input", cfg.strictConfirmAllInputs) { v -> settings.update { it.copy(strictConfirmAllInputs = v) } }
            ToggleRow("Spoken status updates (offline TTS)", cfg.speakStatusTts) { v -> settings.update { it.copy(speakStatusTts = v) } }
            Spacer(Modifier.height(4.dp))
            OutlinedButton(onClick = { controller.clearSkillCache() }) {
                Text("Clear Skill Cache (${ui.cachedSkillCount})")
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun CommandCard(ui: AgentUiState, controller: AgentController) {
    var prompt by remember { mutableStateOf("") }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Quick Command Runner", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                placeholder = { Text("e.g. Open Settings and turn on Bluetooth") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = prompt.isNotBlank(),
                    onClick = {
                        controller.startGoal(prompt)
                        prompt = ""
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (ui.running) "Restart Goal" else "Run Goal")
                }
                if (ui.running) {
                    Button(
                        onClick = { controller.stop() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                    ) {
                        Text("Stop")
                    }
                }
            }
        }
    }
}

@Composable
private fun LogCard(ui: AgentUiState, controller: AgentController, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Live Action Log", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OutlinedButton(onClick = { controller.clearLogs() }) { Text("Clear") }
            }
            Spacer(Modifier.height(8.dp))
            if (ui.logs.isEmpty()) {
                Text(
                    "No actions yet. Launch the floating pill or run a command above.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(ui.logs, key = { it.id }) { entry ->
                        val color = when (entry.kind) {
                            StepLogEntry.Kind.FAST_PATH -> Color(0xFF38BDF8)
                            StepLogEntry.Kind.DONE -> Color(0xFF4ADE80)
                            StepLogEntry.Kind.SAFETY -> Color(0xFFFBBF24)
                            StepLogEntry.Kind.ERROR -> Color(0xFFF87171)
                            StepLogEntry.Kind.ACTION -> Color(0xFFE2E8F0)
                            StepLogEntry.Kind.INFO -> Color(0xFF94A3B8)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(8.dp),
                        ) {
                            Text(
                                if (entry.step > 0) "S${entry.step}" else "•",
                                fontFamily = FontFamily.Monospace,
                                color = color,
                                modifier = Modifier.width(28.dp),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(entry.message, style = MaterialTheme.typography.bodySmall, color = color)
                                if (entry.detail.isNotBlank()) {
                                    Text(entry.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
