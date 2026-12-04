package com.local.ttsreader.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.LastPage
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.FirstPage
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.local.ttsreader.AppContainer
import com.local.ttsreader.data.db.ChapterEntity
import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.data.db.SentenceEntity
import com.local.ttsreader.data.prefs.VieNeuQuality
import com.local.ttsreader.playback.ListeningTimeEstimator
import com.local.ttsreader.playback.PlaybackUiState
import com.local.ttsreader.playback.SleepTimerMode
import com.local.ttsreader.playback.TtsPlaybackService
import com.local.ttsreader.tts.ModelDownloadState
import com.local.ttsreader.tts.SpeakParams
import com.local.ttsreader.tts.VoiceInfo
import com.local.ttsreader.ui.components.TactileCard
import com.local.ttsreader.ui.components.TactilePillSurface
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class PlayerModalSheet {
    CHAPTERS,
    SPEED,
    SLEEP_TIMER,
    VOICE_AND_QUALITY
}

private const val VOICE_SAMPLE_PHRASE = "Xin chào, đây là giọng đọc thử của ứng dụng Nghe Đọc."

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(
    container: AppContainer,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = container.playbackController
    val playbackState by controller.state.collectAsState()
    val modelState by container.modelDownloadManager.state.collectAsState()

    var activeSheet by remember { mutableStateOf<PlayerModalSheet?>(null) }
    var sentences by remember { mutableStateOf<List<SentenceEntity>>(emptyList()) }
    var chapters by remember { mutableStateOf<List<ChapterEntity>>(emptyList()) }

    val docId = playbackState.documentId
    val chapterIndex = playbackState.chapterIndex

    LaunchedEffect(docId, chapterIndex) {
        if (docId == null) {
            sentences = emptyList()
        } else {
            sentences = withContext(Dispatchers.IO) {
                container.db.documentDao().getSentencesForChapter(docId, chapterIndex)
            }
        }
    }

    LaunchedEffect(docId) {
        chapters = if (docId == null) {
            emptyList()
        } else {
            withContext(Dispatchers.IO) {
                container.db.documentDao().getChapters(docId)
            }
        }
    }

    val listState = rememberLazyListState()
    var autoScrollEnabled by remember(docId, chapterIndex) { mutableStateOf(true) }
    var isProgrammaticScroll by remember { mutableStateOf(false) }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { inProgress ->
                if (inProgress && !isProgrammaticScroll) {
                    autoScrollEnabled = false
                }
            }
    }

    val activeListIndex = remember(sentences, playbackState.sentenceIndex) {
        sentences.indexOfFirst { it.sentenceIndex == playbackState.sentenceIndex }
    }

    LaunchedEffect(activeListIndex, autoScrollEnabled, sentences.size) {
        if (autoScrollEnabled && activeListIndex in sentences.indices) {
            isProgrammaticScroll = true
            try {
                val offset = if (activeListIndex > 0) -160 else 0
                listState.animateScrollToItem(activeListIndex, scrollOffset = offset)
            } finally {
                isProgrammaticScroll = false
            }
        }
    }

    val engineChipLabel = remember(playbackState.activeEngine, playbackState.activeVoiceId) {
        when (playbackState.activeEngine) {
            EngineId.VIENEU_NANO -> "VieNeu: ${playbackState.activeVoiceId ?: "Mặc định"}"
            EngineId.PIPER_VITS -> "Piper: ${playbackState.activeVoiceId ?: "Mặc định"}"
            EngineId.ANDROID_TTS -> "Android TTS"
        }
    }

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Quay lại"
                        )
                    }
                },
                title = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .let { base ->
                                if (playbackState.totalChapters > 1) {
                                    base.clickable { activeSheet = PlayerModalSheet.CHAPTERS }
                                } else {
                                    base
                                }
                            }
                    ) {
                        Text(
                            text = playbackState.documentTitle.ifBlank { "Trình phát" },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium
                        )
                        if (playbackState.totalChapters > 1) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = playbackState.chapterTitle.ifBlank {
                                        "Chương ${playbackState.chapterIndex + 1}/${playbackState.totalChapters}"
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Icon(
                                    imageVector = Icons.Default.ArrowDropDown,
                                    contentDescription = "Chọn chương",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                },
                actions = {
                    TactilePillSurface(
                        onClick = { activeSheet = PlayerModalSheet.VOICE_AND_QUALITY },
                        modifier = Modifier.padding(end = 10.dp)
                    ) {
                        Text(
                            text = engineChipLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            playbackState.errorMessage?.let { errorMsg ->
                TactileCard(
                    shape = RoundedCornerShape(12.dp),
                    elevation = 2.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.errorContainer)
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = errorMsg,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            if (docId == null) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    TactileCard(elevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "Chưa có tài liệu nào được chọn. Hãy chọn tài liệu từ Thư viện.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(20.dp)
                        )
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        itemsIndexed(
                            items = sentences,
                            key = { _, sentence -> sentence.id }
                        ) { index, sentence ->
                            val isParagraphStart = index > 0 &&
                                sentences[index - 1].paragraphIndex != sentence.paragraphIndex
                            val isActive = sentence.sentenceIndex == playbackState.sentenceIndex

                            if (isParagraphStart) {
                                Spacer(Modifier.height(10.dp))
                            }

                            SentenceRow(
                                text = sentence.text,
                                isActive = isActive,
                                onClick = {
                                    controller.seekToSentence(sentence.sentenceIndex)
                                    if (playbackState.isPlaying) {
                                        TtsPlaybackService.start(context)
                                    }
                                }
                            )
                        }
                    }

                    if (!autoScrollEnabled && activeListIndex in sentences.indices) {
                        Surface(
                            onClick = {
                                autoScrollEnabled = true
                                scope.launch {
                                    isProgrammaticScroll = true
                                    try {
                                        val offset = if (activeListIndex > 0) -160 else 0
                                        listState.animateScrollToItem(activeListIndex, scrollOffset = offset)
                                    } finally {
                                        isProgrammaticScroll = false
                                    }
                                }
                            },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            shadowElevation = 6.dp,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 14.dp)
                        ) {
                            Text(
                                text = "Về câu đang đọc",
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                            )
                        }
                    }
                }
            }

            PlayerBottomControls(
                playbackState = playbackState,
                enabled = docId != null,
                onSeekSentence = { target ->
                    controller.seekToSentence(target)
                    if (playbackState.isPlaying) {
                        TtsPlaybackService.start(context)
                    }
                },
                onPreviousChapter = {
                    controller.previousChapter()
                    if (playbackState.isPlaying) TtsPlaybackService.start(context)
                },
                onPreviousSentence = {
                    controller.previousSentence()
                    if (playbackState.isPlaying) TtsPlaybackService.start(context)
                },
                onTogglePlayPause = {
                    val wasPlaying = playbackState.isPlaying
                    controller.togglePlayPause()
                    if (!wasPlaying) {
                        TtsPlaybackService.start(context)
                    }
                },
                onNextSentence = {
                    controller.nextSentence()
                    if (playbackState.isPlaying) TtsPlaybackService.start(context)
                },
                onNextChapter = {
                    controller.nextChapter()
                    if (playbackState.isPlaying) TtsPlaybackService.start(context)
                },
                onOpenSpeed = { activeSheet = PlayerModalSheet.SPEED },
                onOpenSleepTimer = { activeSheet = PlayerModalSheet.SLEEP_TIMER },
                onOpenVoice = { activeSheet = PlayerModalSheet.VOICE_AND_QUALITY }
            )
        }
    }

    when (activeSheet) {
        PlayerModalSheet.CHAPTERS -> {
            val chapterListState = rememberLazyListState(
                initialFirstVisibleItemIndex = playbackState.chapterIndex.coerceIn(0, (chapters.size - 1).coerceAtLeast(0))
            )
            ModalBottomSheet(onDismissRequest = { activeSheet = null }) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 24.dp)
                ) {
                    Text(
                        text = "Chọn chương",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                    LazyColumn(
                        state = chapterListState,
                        modifier = Modifier.heightIn(max = 400.dp)
                    ) {
                        items(chapters, key = { it.id }) { chapter ->
                            val selected = chapter.chapterIndex == playbackState.chapterIndex
                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                headlineContent = {
                                    Text(
                                        text = chapter.title,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                supportingContent = { Text("${chapter.sentenceCount} câu") },
                                trailingContent = {
                                    if (selected) {
                                        Icon(
                                            Icons.Default.Check,
                                            contentDescription = "Đang chọn",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                },
                                modifier = Modifier.clickable {
                                    controller.selectChapter(chapter.chapterIndex)
                                    if (playbackState.isPlaying) {
                                        TtsPlaybackService.start(context)
                                    }
                                    activeSheet = null
                                }
                            )
                        }
                    }
                }
            }
        }

        PlayerModalSheet.SPEED -> {
            val presets = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
            ModalBottomSheet(onDismissRequest = { activeSheet = null }) {
                var sliderSpeed by remember(playbackState.speed) {
                    mutableStateOf(playbackState.speed)
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Tốc độ đọc: ${formatSpeed(sliderSpeed)}x",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Slider(
                        value = sliderSpeed,
                        onValueChange = { sliderSpeed = (it * 20f).roundToInt() / 20f },
                        valueRange = 0.5f..3.0f,
                        onValueChangeFinished = { controller.setSpeed(sliderSpeed) }
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        presets.forEach { preset ->
                            FilterChip(
                                selected = kotlin.math.abs(playbackState.speed - preset) < 0.03f,
                                onClick = {
                                    sliderSpeed = preset
                                    controller.setSpeed(preset)
                                },
                                label = { Text("${formatSpeed(preset)}x") },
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

        PlayerModalSheet.SLEEP_TIMER -> {
            ModalBottomSheet(onDismissRequest = { activeSheet = null }) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 24.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "Hẹn giờ tắt",
                                style = MaterialTheme.typography.titleLarge
                            )
                            val activeTimerDesc = when (val timer = playbackState.sleepTimer) {
                                SleepTimerMode.Off -> "Chờ đọc hết câu hiện tại rồi dừng"
                                is SleepTimerMode.Duration -> "Còn ${formatCountdown(timer.remainingMs)} (dừng sau hết câu)"
                                SleepTimerMode.EndOfChapter -> "Đang bật: Dừng khi hết chương"
                            }
                            Text(
                                text = activeTimerDesc,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (playbackState.sleepTimer != SleepTimerMode.Off) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                        if (playbackState.sleepTimer is SleepTimerMode.Duration) {
                            OutlinedButton(
                                onClick = { controller.extendSleepTimer(10 * 60_000L) }
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("10 phút")
                            }
                        }
                    }

                    val options: List<Pair<String, SleepTimerMode>> = listOf(
                        "Tắt" to SleepTimerMode.Off,
                        "15 phút" to SleepTimerMode.Duration(15 * 60_000L),
                        "30 phút" to SleepTimerMode.Duration(30 * 60_000L),
                        "45 phút" to SleepTimerMode.Duration(45 * 60_000L),
                        "60 phút" to SleepTimerMode.Duration(60 * 60_000L),
                        "Hết chương" to SleepTimerMode.EndOfChapter
                    )
                    options.forEach { (label, mode) ->
                        val isSelected = when {
                            mode == SleepTimerMode.Off -> playbackState.sleepTimer == SleepTimerMode.Off
                            mode == SleepTimerMode.EndOfChapter -> playbackState.sleepTimer == SleepTimerMode.EndOfChapter
                            else -> false
                        }
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = {
                                Text(
                                    text = label,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                            },
                            trailingContent = {
                                if (isSelected) {
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = "Đang chọn",
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            },
                            modifier = Modifier.clickable {
                                controller.setSleepTimer(mode)
                                activeSheet = null
                            }
                        )
                    }
                }
            }
        }

        PlayerModalSheet.VOICE_AND_QUALITY -> {
            val piperStates by container.piperModelManager.states.collectAsState()
            val isPiperReady = piperStates.values.any { it is ModelDownloadState.Ready } ||
                container.piperTtsEngine.isReady()
            VoiceAndQualitySheet(
                container = container,
                currentEngine = playbackState.activeEngine,
                currentVoiceId = playbackState.activeVoiceId,
                currentQuality = playbackState.vieNeuQuality,
                speechSpeed = playbackState.speed,
                isVieNeuReady = modelState is ModelDownloadState.Ready || container.vieNeuTtsEngine.isReady(),
                isPiperReady = isPiperReady,
                onSelectVoice = { engine, voiceId ->
                    controller.setDocumentVoice(engine, voiceId)
                },
                onSelectQuality = { quality ->
                    controller.setVieNeuQuality(quality)
                },
                onDismiss = { activeSheet = null }
            )
        }

        null -> Unit
    }
}

@Composable
private fun SentenceRow(
    text: String,
    isActive: Boolean,
    onClick: () -> Unit
) {
    if (isActive) {
        TactileCard(
            highlighted = true,
            shape = RoundedCornerShape(14.dp),
            elevation = 6.dp,
            onClick = onClick,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .padding(horizontal = 12.dp, vertical = 12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    } else {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.84f)
            )
        }
    }
}

@Composable
private fun PlayerBottomControls(
    playbackState: PlaybackUiState,
    enabled: Boolean,
    onSeekSentence: (Int) -> Unit,
    onPreviousChapter: () -> Unit,
    onPreviousSentence: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNextSentence: () -> Unit,
    onNextChapter: () -> Unit,
    onOpenSpeed: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    onOpenVoice: () -> Unit
) {
    val sentenceIndex = playbackState.sentenceIndex
    val totalSentencesInChapter = playbackState.totalSentencesInChapter
    val chapterIndex = playbackState.chapterIndex
    val totalChapters = playbackState.totalChapters
    val isPlaying = playbackState.isPlaying
    val speed = playbackState.speed
    val sleepTimer = playbackState.sleepTimer

    val maxIndex = (totalSentencesInChapter - 1).coerceAtLeast(1)
    var dragIndex by remember(sentenceIndex, totalSentencesInChapter) {
        mutableStateOf<Float?>(null)
    }
    val sliderValue = (dragIndex ?: sentenceIndex.toFloat()).coerceIn(0f, maxIndex.toFloat())
    val displayedSentenceNumber = if (totalSentencesInChapter > 0) {
        sliderValue.roundToInt().coerceIn(0, totalSentencesInChapter - 1) + 1
    } else {
        0
    }

    val remainingSeconds = remember(
        playbackState.totalChars,
        playbackState.totalSentencesInDocument,
        playbackState.globalSentenceIndex,
        speed
    ) {
        ListeningTimeEstimator.estimateRemainingSeconds(
            totalChars = playbackState.totalChars,
            totalSentences = playbackState.totalSentencesInDocument,
            currentGlobalSentenceIndex = playbackState.globalSentenceIndex,
            isCompleted = false,
            speed = speed
        )
    }
    val remainingLabel = remember(remainingSeconds) {
        ListeningTimeEstimator.formatRemainingTime(remainingSeconds)
    }

    val sleepLabel = when (sleepTimer) {
        SleepTimerMode.Off -> "Hẹn giờ"
        is SleepTimerMode.Duration -> "${((sleepTimer.remainingMs + 59_999L) / 60_000L).coerceAtLeast(1)}p"
        SleepTimerMode.EndOfChapter -> "Hết chương"
    }

    Surface(
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = 14.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val sentenceCounter = if (totalSentencesInChapter > 0) {
                    "Câu $displayedSentenceNumber / $totalSentencesInChapter"
                } else {
                    "Câu 0 / 0"
                }
                val leftSummary = if (remainingLabel.isNotEmpty()) {
                    "$sentenceCounter · Còn $remainingLabel"
                } else {
                    sentenceCounter
                }
                Text(
                    text = leftSummary,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (totalChapters > 1) {
                    Text(
                        text = "Chương ${chapterIndex + 1} / $totalChapters",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Slider(
                value = sliderValue,
                onValueChange = { dragIndex = it },
                valueRange = 0f..maxIndex.toFloat(),
                enabled = enabled && totalSentencesInChapter > 1,
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                ),
                onValueChangeFinished = {
                    val target = dragIndex?.roundToInt()
                    dragIndex = null
                    if (target != null && totalSentencesInChapter > 0) {
                        onSeekSentence(target.coerceIn(0, totalSentencesInChapter - 1))
                    }
                }
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onPreviousChapter,
                    enabled = enabled && totalChapters > 1
                ) {
                    Icon(Icons.Default.FirstPage, contentDescription = "Chương trước")
                }
                Surface(
                    onClick = onPreviousSentence,
                    enabled = enabled,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.size(44.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.FastRewind,
                        contentDescription = "Câu trước",
                        modifier = Modifier.padding(10.dp)
                    )
                }
                Surface(
                    onClick = onTogglePlayPause,
                    enabled = enabled,
                    shape = CircleShape,
                    color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    shadowElevation = if (enabled) 6.dp else 0.dp,
                    modifier = Modifier.size(62.dp)
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (isPlaying) "Tạm dừng" else "Phát",
                        modifier = Modifier.padding(15.dp)
                    )
                }
                Surface(
                    onClick = onNextSentence,
                    enabled = enabled,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.size(44.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.FastForward,
                        contentDescription = "Câu tiếp",
                        modifier = Modifier.padding(10.dp)
                    )
                }
                IconButton(
                    onClick = onNextChapter,
                    enabled = enabled && totalChapters > 1
                ) {
                    Icon(Icons.AutoMirrored.Filled.LastPage, contentDescription = "Chương sau")
                }
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DockToolChip(
                    icon = Icons.Default.Speed,
                    label = "${formatSpeed(speed)}x",
                    enabled = enabled,
                    onClick = onOpenSpeed,
                    modifier = Modifier.weight(1f)
                )
                DockToolChip(
                    icon = Icons.Default.Bedtime,
                    label = sleepLabel,
                    enabled = enabled,
                    highlighted = sleepTimer != SleepTimerMode.Off,
                    onClick = onOpenSleepTimer,
                    modifier = Modifier.weight(1f)
                )
                DockToolChip(
                    icon = Icons.Default.RecordVoiceOver,
                    label = "Giọng đọc",
                    enabled = enabled,
                    onClick = onOpenVoice,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun DockToolChip(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    highlighted: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(
            1.dp,
            if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
            else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun VoiceAndQualitySheet(
    container: AppContainer,
    currentEngine: EngineId,
    currentVoiceId: String?,
    currentQuality: VieNeuQuality,
    speechSpeed: Float,
    isVieNeuReady: Boolean,
    isPiperReady: Boolean,
    onSelectVoice: (EngineId, String?) -> Unit,
    onSelectQuality: (VieNeuQuality) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var selectedEngine by remember(currentEngine) { mutableStateOf(currentEngine) }
    var voices by remember { mutableStateOf<List<VoiceInfo>>(emptyList()) }
    var previewingVoiceId by remember { mutableStateOf<String?>(null) }
    var previewJob by remember { mutableStateOf<Job?>(null) }

    fun stopPreview() {
        previewJob?.cancel()
        previewJob = null
        previewingVoiceId = null
        container.androidTtsEngine.stop()
        container.vieNeuTtsEngine.stop()
        container.piperTtsEngine.stop()
    }

    fun togglePreview(engineId: EngineId, voiceId: String?) {
        val targetKey = "${engineId.name}:${voiceId ?: "__default"}"
        if (previewingVoiceId == targetKey) {
            stopPreview()
            return
        }
        stopPreview()
        if (container.playbackController.state.value.isPlaying) {
            container.playbackController.pause()
        }
        previewingVoiceId = targetKey
        val engine = when (engineId) {
            EngineId.VIENEU_NANO -> container.vieNeuTtsEngine
            EngineId.PIPER_VITS -> container.piperTtsEngine
            EngineId.ANDROID_TTS -> container.androidTtsEngine
        }
        previewJob = scope.launch {
            try {
                engine.speak(
                    text = VOICE_SAMPLE_PHRASE,
                    params = SpeakParams(
                        voiceId = voiceId,
                        speed = speechSpeed,
                        vieNeuQuality = currentQuality
                    ),
                    onAudioStart = {}
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            } finally {
                if (previewingVoiceId == targetKey) {
                    previewingVoiceId = null
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            stopPreview()
        }
    }

    LaunchedEffect(selectedEngine, isVieNeuReady, isPiperReady) {
        voices = when (selectedEngine) {
            EngineId.ANDROID_TTS -> withContext(Dispatchers.Default) {
                runCatching { container.androidTtsEngine.listVoices() }.getOrDefault(emptyList())
            }
            EngineId.VIENEU_NANO -> if (isVieNeuReady) {
                withContext(Dispatchers.IO) {
                    runCatching { container.vieNeuTtsEngine.listVoices() }.getOrDefault(emptyList())
                }
            } else {
                emptyList()
            }
            EngineId.PIPER_VITS -> if (isPiperReady) {
                withContext(Dispatchers.IO) {
                    runCatching { container.piperTtsEngine.listVoices() }.getOrDefault(emptyList())
                }
            } else {
                emptyList()
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Giọng đọc & Chất lượng",
                style = MaterialTheme.typography.titleLarge
            )

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = selectedEngine == EngineId.ANDROID_TTS,
                    onClick = {
                        selectedEngine = EngineId.ANDROID_TTS
                        val nextVoice = if (currentEngine == EngineId.ANDROID_TTS) currentVoiceId else null
                        onSelectVoice(EngineId.ANDROID_TTS, nextVoice)
                    },
                    label = { Text("Android TTS") }
                )
                FilterChip(
                    selected = selectedEngine == EngineId.VIENEU_NANO,
                    onClick = {
                        selectedEngine = EngineId.VIENEU_NANO
                        if (isVieNeuReady) {
                            val nextVoice = if (currentEngine == EngineId.VIENEU_NANO) currentVoiceId else null
                            onSelectVoice(EngineId.VIENEU_NANO, nextVoice)
                        }
                    },
                    label = { Text("VieNeu Nano") }
                )
                FilterChip(
                    selected = selectedEngine == EngineId.PIPER_VITS,
                    onClick = {
                        selectedEngine = EngineId.PIPER_VITS
                        if (isPiperReady) {
                            val nextVoice = if (currentEngine == EngineId.PIPER_VITS) currentVoiceId else null
                            onSelectVoice(EngineId.PIPER_VITS, nextVoice)
                        }
                    },
                    label = { Text("Piper VITS") }
                )
            }

            if (selectedEngine == EngineId.PIPER_VITS && !isPiperReady) {
                Text(
                    text = "Chưa tải gói giọng Piper nào. Vui lòng vào Cài đặt → Gói giọng Piper tiếng Việt để tải (15–22 MB/gói).",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (selectedEngine == EngineId.VIENEU_NANO) {
                Text(
                    text = "Chất lượng tổng hợp VieNeu",
                    style = MaterialTheme.typography.labelLarge
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = currentQuality == VieNeuQuality.FAST_8,
                        onClick = { onSelectQuality(VieNeuQuality.FAST_8) },
                        label = { Text("Nhanh (8 bước)") },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = currentQuality == VieNeuQuality.QUALITY_16,
                        onClick = { onSelectQuality(VieNeuQuality.QUALITY_16) },
                        label = { Text("Chất lượng (16 bước)") },
                        modifier = Modifier.weight(1f)
                    )
                }

                if (!isVieNeuReady) {
                    Text(
                        text = "Mô hình VieNeu chưa tải xong. Vui lòng tải trong mục Cài đặt.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                if (selectedEngine == EngineId.ANDROID_TTS) {
                    item(key = "__android_default") {
                        val isSelected = currentEngine == EngineId.ANDROID_TTS && currentVoiceId == null
                        val isPreviewing = previewingVoiceId == "${EngineId.ANDROID_TTS.name}:__default"
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text("Mặc định hệ thống") },
                            leadingContent = {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = { onSelectVoice(EngineId.ANDROID_TTS, null) }
                                )
                            },
                            trailingContent = {
                                IconButton(onClick = { togglePreview(EngineId.ANDROID_TTS, null) }) {
                                    Icon(
                                        imageVector = if (isPreviewing) Icons.Default.Stop else Icons.Default.PlayArrow,
                                        contentDescription = "Nghe thử giọng"
                                    )
                                }
                            },
                            modifier = Modifier.clickable {
                                onSelectVoice(EngineId.ANDROID_TTS, null)
                            }
                        )
                    }
                }

                items(voices, key = { "${it.engine.name}:${it.id}" }) { voice ->
                    val isSelected = currentEngine == selectedEngine && currentVoiceId == voice.id
                    val isPreviewing = previewingVoiceId == "${selectedEngine.name}:${voice.id}"
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = { Text(voice.displayName) },
                        supportingContent = voice.description.takeIf { it.isNotBlank() }?.let { desc ->
                            { Text(desc) }
                        },
                        leadingContent = {
                            RadioButton(
                                selected = isSelected,
                                onClick = { onSelectVoice(selectedEngine, voice.id) }
                            )
                        },
                        trailingContent = {
                            IconButton(onClick = { togglePreview(selectedEngine, voice.id) }) {
                                Icon(
                                    imageVector = if (isPreviewing) Icons.Default.Stop else Icons.Default.PlayArrow,
                                    contentDescription = "Nghe thử giọng"
                                )
                            }
                        },
                        modifier = Modifier.clickable {
                            onSelectVoice(selectedEngine, voice.id)
                        }
                    )
                }
            }
        }
    }
}

private fun formatSpeed(speed: Float): String =
    String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')

private fun formatCountdown(remainingMs: Long): String {
    val totalSec = ((remainingMs + 999L) / 1_000L).coerceAtLeast(1L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", min, sec)
}
