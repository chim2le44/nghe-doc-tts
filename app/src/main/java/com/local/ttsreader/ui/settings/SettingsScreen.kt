package com.local.ttsreader.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.local.ttsreader.AppContainer
import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.data.prefs.AppSettings
import com.local.ttsreader.data.prefs.VieNeuQuality
import com.local.ttsreader.diag.AppLogger
import com.local.ttsreader.tts.ModelDownloadState
import com.local.ttsreader.tts.PiperVoiceCatalog
import com.local.ttsreader.tts.SpeakParams
import com.local.ttsreader.tts.VoiceInfo
import com.local.ttsreader.ui.components.SectionLabel
import com.local.ttsreader.ui.components.TactileCard
import com.local.ttsreader.ui.components.TactileProgressBar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SAMPLE_PHRASE =
    "Xin chào, đây là giọng đọc tiếng Việt ngoại tuyến của ứng dụng Nghe Đọc."

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    container: AppContainer,
    onOpenDictionary: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val settings by container.settingsRepository.settings.collectAsState(initial = AppSettings())
    val modelState by container.modelDownloadManager.state.collectAsState()
    val piperStates by container.piperModelManager.states.collectAsState()
    val diagnosticLogs by AppLogger.logs.collectAsState()

    var showAndroidVoicePicker by remember { mutableStateOf(false) }
    var showVieNeuVoicePicker by remember { mutableStateOf(false) }
    var showPiperVoicePicker by remember { mutableStateOf(false) }
    var showDeleteModelConfirm by remember { mutableStateOf(false) }
    var deletePiperPackId by remember { mutableStateOf<String?>(null) }
    var androidVoices by remember { mutableStateOf<List<VoiceInfo>>(emptyList()) }
    var vieNeuVoices by remember { mutableStateOf<List<VoiceInfo>>(emptyList()) }
    var piperVoices by remember { mutableStateOf<List<VoiceInfo>>(emptyList()) }

    var isIgnoringBatteryOpt by remember {
        mutableStateOf(checkIgnoringBatteryOptimizations(context))
    }

    var isTestingSample by remember { mutableStateOf(false) }
    var sampleError by remember { mutableStateOf<String?>(null) }
    var sampleJob by remember { mutableStateOf<Job?>(null) }
    var isTestingPiperSample by remember { mutableStateOf(false) }
    var piperSampleError by remember { mutableStateOf<String?>(null) }
    var piperSampleJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoringBatteryOpt = checkIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (sampleJob?.isActive == true) {
                sampleJob?.cancel()
                container.vieNeuTtsEngine.stop()
            }
            if (piperSampleJob?.isActive == true) {
                piperSampleJob?.cancel()
                container.piperTtsEngine.stop()
            }
        }
    }

    LaunchedEffect(showAndroidVoicePicker) {
        if (showAndroidVoicePicker && androidVoices.isEmpty()) {
            androidVoices = withContext(Dispatchers.Default) {
                runCatching { container.androidTtsEngine.listVoices() }.getOrDefault(emptyList())
            }
        }
    }

    LaunchedEffect(modelState) {
        if (modelState is ModelDownloadState.Ready) {
            vieNeuVoices = withContext(Dispatchers.IO) {
                runCatching { container.vieNeuTtsEngine.listVoices() }.getOrDefault(emptyList())
            }
        } else {
            vieNeuVoices = emptyList()
        }
    }

    LaunchedEffect(piperStates) {
        piperVoices = withContext(Dispatchers.IO) {
            runCatching { container.piperTtsEngine.listVoices() }.getOrDefault(emptyList())
        }
    }

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.only(
            WindowInsetsSides.Top + WindowInsetsSides.Horizontal
        ),
        topBar = {
            TopAppBar(
                title = { Text("Cài đặt", style = MaterialTheme.typography.titleLarge) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Default engine, speed & Android TTS voice
            item {
                var sliderSpeed by remember(settings.speechSpeed) {
                    mutableStateOf(settings.speechSpeed)
                }
                val speedPresets = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

                TactileCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        SectionLabel("Bộ tổng hợp mặc định")
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = settings.defaultEngine == EngineId.ANDROID_TTS,
                                onClick = {
                                    scope.launch {
                                        container.settingsRepository.setDefaultEngine(EngineId.ANDROID_TTS)
                                    }
                                },
                                label = { Text("Android TTS") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                )
                            )
                            FilterChip(
                                selected = settings.defaultEngine == EngineId.VIENEU_NANO,
                                onClick = {
                                    scope.launch {
                                        container.settingsRepository.setDefaultEngine(EngineId.VIENEU_NANO)
                                    }
                                },
                                label = { Text("VieNeu Nano") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                )
                            )
                            FilterChip(
                                selected = settings.defaultEngine == EngineId.PIPER_VITS,
                                onClick = {
                                    scope.launch {
                                        container.settingsRepository.setDefaultEngine(EngineId.PIPER_VITS)
                                    }
                                },
                                label = { Text("Piper VITS (Siêu nhẹ)") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                )
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text("Giọng Android TTS mặc định") },
                            supportingContent = {
                                Text(settings.defaultAndroidVoice ?: "Mặc định hệ thống")
                            },
                            trailingContent = {
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                            },
                            modifier = Modifier.clickable { showAndroidVoicePicker = true }
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text(
                            text = "Tốc độ đọc mặc định: ${formatSettingsSpeed(sliderSpeed)}x",
                            style = MaterialTheme.typography.labelLarge
                        )
                        Slider(
                            value = sliderSpeed,
                            onValueChange = { sliderSpeed = (it * 20f).roundToInt() / 20f },
                            valueRange = 0.5f..3.0f,
                            onValueChangeFinished = {
                                container.playbackController.setSpeed(sliderSpeed)
                            }
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            speedPresets.forEach { preset ->
                                FilterChip(
                                    selected = abs(settings.speechSpeed - preset) < 0.03f,
                                    onClick = {
                                        sliderSpeed = preset
                                        container.playbackController.setSpeed(preset)
                                    },
                                    label = { Text("${formatSettingsSpeed(preset)}x") },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                    )
                                )
                            }
                        }
                    }
                }
            }

            // 2. VieNeu-TTS-v3-Nano Model Manager
            item {
                TactileCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        SectionLabel("Mô hình VieNeu-TTS-v3-Nano (Offline)")

                        when (val state = modelState) {
                            ModelDownloadState.NotDownloaded -> {
                                Text(
                                    text = "Trạng thái: Chưa tải (~347 MB)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Button(
                                    onClick = { container.modelDownloadManager.startOrResume() }
                                ) {
                                    Text("Tải mô hình")
                                }
                            }

                            is ModelDownloadState.Downloading -> {
                                val fraction = if (state.totalBytes > 0L) {
                                    (state.downloadedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f)
                                } else {
                                    0f
                                }
                                Text(
                                    text = "Đang tải: ${formatMb(state.downloadedBytes)} / ${formatMb(state.totalBytes)} MB (${state.currentFile})",
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                TactileProgressBar(progress = fraction)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { container.modelDownloadManager.pause() }) {
                                        Text("Tạm dừng")
                                    }
                                    TextButton(
                                        onClick = { container.modelDownloadManager.cancelAndDeletePartial() }
                                    ) {
                                        Text("Hủy")
                                    }
                                }
                            }

                            is ModelDownloadState.Paused -> {
                                val fraction = if (state.totalBytes > 0L) {
                                    (state.downloadedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f)
                                } else {
                                    0f
                                }
                                Text(
                                    text = "Tạm dừng (${formatMb(state.downloadedBytes)} / ${formatMb(state.totalBytes)} MB)",
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                TactileProgressBar(progress = fraction)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { container.modelDownloadManager.startOrResume() }) {
                                        Text("Tiếp tục")
                                    }
                                    TextButton(
                                        onClick = { container.modelDownloadManager.cancelAndDeletePartial() }
                                    ) {
                                        Text("Hủy")
                                    }
                                }
                            }

                            ModelDownloadState.Ready -> {
                                Text(
                                    text = "Trạng thái: Sẵn sàng (offline)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            if (isTestingSample) {
                                                sampleJob?.cancel()
                                                container.vieNeuTtsEngine.stop()
                                                isTestingSample = false
                                            } else {
                                                sampleError = null
                                                if (container.playbackController.state.value.isPlaying) {
                                                    container.playbackController.pause()
                                                }
                                                isTestingSample = true
                                                sampleJob = scope.launch {
                                                    try {
                                                        container.vieNeuTtsEngine.speak(
                                                            text = SAMPLE_PHRASE,
                                                            params = SpeakParams(
                                                                voiceId = settings.defaultVieNeuVoice,
                                                                speed = settings.speechSpeed,
                                                                vieNeuQuality = settings.vieNeuQuality
                                                            ),
                                                            onAudioStart = {}
                                                        )
                                                    } catch (ce: CancellationException) {
                                                        throw ce
                                                    } catch (t: Throwable) {
                                                        sampleError = t.message ?: "Không thể phát mẫu thử."
                                                    } finally {
                                                        isTestingSample = false
                                                    }
                                                }
                                            }
                                        }
                                    ) {
                                        Icon(
                                            imageVector = if (isTestingSample) Icons.Default.Stop else Icons.Default.PlayArrow,
                                            contentDescription = null
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(if (isTestingSample) "Dừng thử" else "Nghe thử")
                                    }
                                    TextButton(
                                        onClick = { showDeleteModelConfirm = true }
                                    ) {
                                        Text("Xóa")
                                    }
                                }
                            }

                            is ModelDownloadState.Error -> {
                                Text(
                                    text = "Lỗi: ${state.message}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { container.modelDownloadManager.startOrResume() }) {
                                        Text("Tiếp tục")
                                    }
                                    TextButton(
                                        onClick = { container.modelDownloadManager.cancelAndDeletePartial() }
                                    ) {
                                        Text("Hủy")
                                    }
                                }
                            }
                        }

                        sampleError?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        val voiceTitle = if (vieNeuVoices.isNotEmpty()) {
                            "Giọng đọc VieNeu (${vieNeuVoices.size} giọng)"
                        } else {
                            "Giọng đọc VieNeu"
                        }
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(voiceTitle) },
                            supportingContent = {
                                val currentDesc = vieNeuVoices
                                    .firstOrNull { it.id == settings.defaultVieNeuVoice }
                                    ?.displayName
                                    ?: settings.defaultVieNeuVoice
                                Text(
                                    if (modelState is ModelDownloadState.Ready) {
                                        currentDesc
                                    } else {
                                        "$currentDesc (tải mô hình để chọn và nghe thử)"
                                    }
                                )
                            },
                            trailingContent = {
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                            },
                            modifier = Modifier.clickable(enabled = modelState is ModelDownloadState.Ready) {
                                showVieNeuVoicePicker = true
                            }
                        )

                        Text(
                            text = "Chất lượng mặc định",
                            style = MaterialTheme.typography.labelLarge
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = settings.vieNeuQuality == VieNeuQuality.FAST_8,
                                onClick = {
                                    container.playbackController.setVieNeuQuality(VieNeuQuality.FAST_8)
                                },
                                label = { Text("Nhanh (8 bước)") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                modifier = Modifier.weight(1f)
                            )
                            FilterChip(
                                selected = settings.vieNeuQuality == VieNeuQuality.QUALITY_16,
                                onClick = {
                                    container.playbackController.setVieNeuQuality(VieNeuQuality.QUALITY_16)
                                },
                                label = { Text("Chất lượng (16 bước)") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }

            // 2b. Piper VITS Vietnamese Packs (Lightweight CPU)
            item {
                TactileCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        SectionLabel("Gói giọng Piper tiếng Việt (CPU)")
                        Text(
                            text = "Thuần Việt, cực nhẹ (15–22 MB/gói), tổng hợp nhanh khi tắt màn hình.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        PiperVoiceCatalog.packs.forEachIndexed { idx, pack ->
                            if (idx > 0) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                            val pState = piperStates[pack.id] ?: ModelDownloadState.NotDownloaded
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = pack.displayName,
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = pack.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                when (pState) {
                                    ModelDownloadState.NotDownloaded -> {
                                        OutlinedButton(
                                            onClick = { container.piperModelManager.downloadPack(pack.id) }
                                        ) {
                                            Text("Tải gói (~${pack.approxSizeMb} MB)")
                                        }
                                    }

                                    is ModelDownloadState.Downloading -> {
                                        val frac = if (pState.totalBytes > 0L) {
                                            (pState.downloadedBytes.toFloat() / pState.totalBytes).coerceIn(0f, 1f)
                                        } else {
                                            0f
                                        }
                                        Text(
                                            text = "${pState.currentFile} (${formatMb(pState.downloadedBytes)} / ${formatMb(pState.totalBytes)} MB)",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        TactileProgressBar(progress = frac)
                                        TextButton(
                                            onClick = { container.piperModelManager.cancelDownload(pack.id) }
                                        ) {
                                            Text("Hủy")
                                        }
                                    }

                                    is ModelDownloadState.Paused -> {
                                        Button(
                                            onClick = { container.piperModelManager.downloadPack(pack.id) }
                                        ) {
                                            Text("Tải lại")
                                        }
                                    }

                                    ModelDownloadState.Ready -> {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = "Sẵn sàng (~${pack.approxSizeMb} MB)",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            TextButton(
                                                onClick = { deletePiperPackId = pack.id }
                                            ) {
                                                Text("Xóa")
                                            }
                                        }
                                    }

                                    is ModelDownloadState.Error -> {
                                        Text(
                                            text = "Lỗi: ${pState.message}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                        OutlinedButton(
                                            onClick = { container.piperModelManager.downloadPack(pack.id) }
                                        ) {
                                            Text("Thử lại")
                                        }
                                    }
                                }
                            }
                        }

                        if (piperVoices.isNotEmpty()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            OutlinedButton(
                                onClick = {
                                    if (isTestingPiperSample) {
                                        piperSampleJob?.cancel()
                                        container.piperTtsEngine.stop()
                                        isTestingPiperSample = false
                                    } else {
                                        piperSampleError = null
                                        if (container.playbackController.state.value.isPlaying) {
                                            container.playbackController.pause()
                                        }
                                        isTestingPiperSample = true
                                        piperSampleJob = scope.launch {
                                            try {
                                                container.piperTtsEngine.speak(
                                                    text = SAMPLE_PHRASE,
                                                    params = SpeakParams(
                                                        voiceId = settings.defaultPiperVoice,
                                                        speed = settings.speechSpeed
                                                    ),
                                                    onAudioStart = {}
                                                )
                                            } catch (ce: CancellationException) {
                                                throw ce
                                            } catch (t: Throwable) {
                                                piperSampleError = t.message ?: "Không thể phát mẫu thử Piper."
                                            } finally {
                                                isTestingPiperSample = false
                                            }
                                        }
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = if (isTestingPiperSample) Icons.Default.Stop else Icons.Default.PlayArrow,
                                    contentDescription = null
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (isTestingPiperSample) "Dừng thử" else "Nghe thử giọng Piper")
                            }

                            piperSampleError?.let { err ->
                                Text(
                                    text = err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }

                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                headlineContent = { Text("Giọng Piper mặc định (${piperVoices.size} giọng)") },
                                supportingContent = {
                                    val selectedLabel = piperVoices
                                        .firstOrNull { it.id == settings.defaultPiperVoice }
                                        ?.displayName
                                        ?: settings.defaultPiperVoice
                                    Text(selectedLabel)
                                },
                                trailingContent = {
                                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                                },
                                modifier = Modifier.clickable { showPiperVoicePicker = true }
                            )
                        }
                    }
                }
            }

            // 3. Battery optimization card
            item {
                TactileCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.BatteryChargingFull,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(8.dp))
                            SectionLabel("Tối ưu hóa pin & Chạy nền")
                        }
                        Text(
                            text = if (isIgnoringBatteryOpt) {
                                "Đã tắt tối ưu pin — đọc nền khi tắt màn hình ổn định."
                            } else {
                                "Đang bật tối ưu pin — hệ thống có thể bóp CPU hoặc tạm dừng khi tắt màn hình."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (!isIgnoringBatteryOpt) {
                            OutlinedButton(
                                onClick = { openBatteryOptimizationSettings(context) }
                            ) {
                                Text("Cho phép chạy nền không hạn chế")
                            }
                        }
                    }
                }
            }

            // 4. Text cleanup options
            item {
                TactileCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        SectionLabel("Lọc rác văn bản")
                        Text(
                            text = "Áp dụng khi nhập bài mới",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        CleanupSwitchRow(
                            label = "Bỏ link URL",
                            checked = settings.cleanup.stripUrls,
                            onCheckedChange = { checked ->
                                scope.launch {
                                    container.settingsRepository.setCleanupOptions(
                                        settings.cleanup.copy(stripUrls = checked)
                                    )
                                }
                            }
                        )
                        CleanupSwitchRow(
                            label = "Gộp dòng gãy giữa câu",
                            checked = settings.cleanup.unwrapLines,
                            onCheckedChange = { checked ->
                                scope.launch {
                                    container.settingsRepository.setCleanupOptions(
                                        settings.cleanup.copy(unwrapLines = checked)
                                    )
                                }
                            }
                        )
                        CleanupSwitchRow(
                            label = "Bỏ header/footer & số trang lặp (PDF)",
                            checked = settings.cleanup.stripPdfHeadersFooters,
                            onCheckedChange = { checked ->
                                scope.launch {
                                    container.settingsRepository.setCleanupOptions(
                                        settings.cleanup.copy(stripPdfHeadersFooters = checked)
                                    )
                                }
                            }
                        )
                        CleanupSwitchRow(
                            label = "Bỏ ký tự rác/điều khiển",
                            checked = settings.cleanup.stripControlChars,
                            onCheckedChange = { checked ->
                                scope.launch {
                                    container.settingsRepository.setCleanupOptions(
                                        settings.cleanup.copy(stripControlChars = checked)
                                    )
                                }
                            }
                        )
                    }
                }
            }

            // 5. Pronunciation dictionary row
            item {
                TactileCard(
                    onClick = onOpenDictionary,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        leadingContent = {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.MenuBook,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                        },
                        headlineContent = { Text("Từ điển phát âm") },
                        supportingContent = { Text("Quản lý quy tắc thay thế từ, ký hiệu và Regex") },
                        trailingContent = {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                        }
                    )
                }
            }

            // 6. Diagnostic logs entry
            item {
                TactileCard(
                    onClick = onOpenDiagnostics,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        leadingContent = {
                            Icon(
                                imageVector = Icons.Default.BugReport,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                        },
                        headlineContent = { Text("Nhật ký chẩn đoán") },
                        supportingContent = {
                            Text("${diagnosticLogs.size} dòng gần nhất (thời gian synth, prefetch, WakeLock, lỗi)")
                        },
                        trailingContent = {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                        }
                    )
                }
            }
        }
    }

    if (showDeleteModelConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteModelConfirm = false },
            title = { Text("Xóa mô hình VieNeu?") },
            text = {
                Text("Xóa bộ trọng số ngoại tuyến (~347 MB) và giải phóng bộ nhớ. Bạn có thể tải lại bất kỳ lúc nào.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteModelConfirm = false
                        sampleJob?.cancel()
                        isTestingSample = false
                        container.playbackController.pause()
                        container.vieNeuTtsEngine.stop()
                        container.vieNeuTtsEngine.onTrimMemory()
                        container.modelDownloadManager.deleteModel()
                    }
                ) {
                    Text("Xóa", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteModelConfirm = false }) {
                    Text("Hủy")
                }
            }
        )
    }

    if (showAndroidVoicePicker) {
        ModalBottomSheet(onDismissRequest = { showAndroidVoicePicker = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp)
            ) {
                Text(
                    text = "Giọng Android TTS mặc định",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    item(key = "__system_default") {
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text("Mặc định hệ thống") },
                            leadingContent = {
                                RadioButton(
                                    selected = settings.defaultAndroidVoice == null,
                                    onClick = {
                                        scope.launch {
                                            container.settingsRepository.setDefaultAndroidVoice(null)
                                            showAndroidVoicePicker = false
                                        }
                                    }
                                )
                            },
                            modifier = Modifier.clickable {
                                scope.launch {
                                    container.settingsRepository.setDefaultAndroidVoice(null)
                                    showAndroidVoicePicker = false
                                }
                            }
                        )
                    }
                    items(androidVoices, key = { it.id }) { voice ->
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(voice.displayName) },
                            supportingContent = { Text(voice.description) },
                            leadingContent = {
                                RadioButton(
                                    selected = settings.defaultAndroidVoice == voice.id,
                                    onClick = {
                                        scope.launch {
                                            container.settingsRepository.setDefaultAndroidVoice(voice.id)
                                            showAndroidVoicePicker = false
                                        }
                                    }
                                )
                            },
                            modifier = Modifier.clickable {
                                scope.launch {
                                    container.settingsRepository.setDefaultAndroidVoice(voice.id)
                                    showAndroidVoicePicker = false
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    if (showVieNeuVoicePicker) {
        ModalBottomSheet(onDismissRequest = { showVieNeuVoicePicker = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp)
            ) {
                Text(
                    text = "Chọn giọng VieNeu-TTS-v3-Nano",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    items(vieNeuVoices, key = { it.id }) { voice ->
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(voice.displayName) },
                            leadingContent = {
                                RadioButton(
                                    selected = settings.defaultVieNeuVoice == voice.id,
                                    onClick = {
                                        scope.launch {
                                            container.settingsRepository.setDefaultVieNeuVoice(voice.id)
                                            showVieNeuVoicePicker = false
                                        }
                                    }
                                )
                            },
                            modifier = Modifier.clickable {
                                scope.launch {
                                    container.settingsRepository.setDefaultVieNeuVoice(voice.id)
                                    showVieNeuVoicePicker = false
                                }
                            }
                        )
                    }
                }
            }
        }
    }
    deletePiperPackId?.let { packId ->
        val packName = PiperVoiceCatalog.findPack(packId)?.displayName ?: packId
        AlertDialog(
            onDismissRequest = { deletePiperPackId = null },
            title = { Text("Xóa gói giọng Piper?") },
            text = {
                Text("Xóa $packName khỏi thiết bị. Bạn có thể tải lại bất kỳ lúc nào.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletePiperPackId = null
                        piperSampleJob?.cancel()
                        isTestingPiperSample = false
                        container.playbackController.pause()
                        container.piperTtsEngine.stop()
                        container.piperTtsEngine.onTrimMemory()
                        container.piperModelManager.deletePack(packId)
                    }
                ) {
                    Text("Xóa", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletePiperPackId = null }) {
                    Text("Hủy")
                }
            }
        )
    }

    if (showPiperVoicePicker) {
        ModalBottomSheet(onDismissRequest = { showPiperVoicePicker = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp)
            ) {
                Text(
                    text = "Chọn giọng Piper tiếng Việt",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    items(piperVoices, key = { it.id }) { voice ->
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(voice.displayName) },
                            supportingContent = { Text(voice.description) },
                            leadingContent = {
                                RadioButton(
                                    selected = settings.defaultPiperVoice == voice.id,
                                    onClick = {
                                        scope.launch {
                                            container.settingsRepository.setDefaultPiperVoice(voice.id)
                                            showPiperVoicePicker = false
                                        }
                                    }
                                )
                            },
                            modifier = Modifier.clickable {
                                scope.launch {
                                    container.settingsRepository.setDefaultPiperVoice(voice.id)
                                    showPiperVoicePicker = false
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CleanupSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun checkIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun openBatteryOptimizationSettings(context: Context) {
    val requestIntent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}")
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val launched = runCatching { context.startActivity(requestIntent) }.isSuccess
    if (!launched) {
        val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(fallbackIntent) }
    }
}

private fun formatMb(bytes: Long): String =
    String.format(Locale.US, "%.1f", bytes.coerceAtLeast(0L) / (1024f * 1024f))

private fun formatSettingsSpeed(speed: Float): String =
    String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')
