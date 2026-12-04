package com.local.ttsreader.ui.library

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.local.ttsreader.AppContainer
import com.local.ttsreader.data.db.DocumentEntity
import com.local.ttsreader.data.db.SourceType
import com.local.ttsreader.data.prefs.AppSettings
import com.local.ttsreader.playback.ListeningTimeEstimator
import com.local.ttsreader.playback.TtsPlaybackService
import com.local.ttsreader.ui.components.SourceTypeBadge
import com.local.ttsreader.ui.components.TactileCard
import com.local.ttsreader.ui.components.TactilePillSurface
import com.local.ttsreader.ui.components.TactileProgressBar
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class LibraryFilter(val label: String) {
    ALL("Tất cả"),
    LISTENING("Đang nghe"),
    BOOKS("Sách/Tài liệu"),
    QUICK("Bài nhanh")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    container: AppContainer,
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val documents by container.db.documentDao()
        .observeAllDocuments()
        .collectAsState(initial = emptyList())
    val settings by container.settingsRepository.settings.collectAsState(initial = AppSettings())
    val playbackState by container.playbackController.state.collectAsState()

    var searchQuery by remember { mutableStateOf("") }
    var selectedFilter by remember { mutableStateOf(LibraryFilter.ALL) }
    var showAddSheet by remember { mutableStateOf(false) }
    var renamingDoc by remember { mutableStateOf<DocumentEntity?>(null) }
    var deletingDoc by remember { mutableStateOf<DocumentEntity?>(null) }

    val filteredDocuments = remember(documents, searchQuery, selectedFilter, playbackState.documentId) {
        val query = searchQuery.trim()
        documents.filter { doc ->
            val matchesFilter = when (selectedFilter) {
                LibraryFilter.ALL -> true
                LibraryFilter.LISTENING -> doc.id == playbackState.documentId ||
                    (!doc.isCompleted && (doc.currentChapterIndex > 0 || doc.currentSentenceIndex > 0))
                LibraryFilter.BOOKS -> doc.sourceType == SourceType.TXT ||
                    doc.sourceType == SourceType.EPUB ||
                    doc.sourceType == SourceType.PDF
                LibraryFilter.QUICK -> doc.sourceType == SourceType.PASTE ||
                    doc.sourceType == SourceType.PROCESS_TEXT ||
                    doc.sourceType == SourceType.WEB
            }
            val matchesQuery = query.isEmpty() || doc.title.contains(query, ignoreCase = true)
            matchesFilter && matchesQuery
        }
    }

    fun startPlayback(documentId: Long) {
        container.playbackController.playDocument(documentId)
        TtsPlaybackService.start(context)
        onOpenPlayer()
    }

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.only(
            WindowInsetsSides.Top + WindowInsetsSides.Horizontal
        ),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Thư viện",
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddSheet = true },
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 6.dp)
            ) {
                Icon(Icons.Default.Add, contentDescription = "Thêm nội dung")
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            TactilePillSurface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = "Tìm kiếm tài liệu...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (searchQuery.isNotEmpty()) {
                        IconButton(
                            onClick = { searchQuery = "" },
                            modifier = Modifier.height(24.dp)
                        ) {
                            Icon(
                                Icons.Default.Clear,
                                contentDescription = "Xóa tìm kiếm",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LibraryFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = selectedFilter == filter,
                        onClick = { selectedFilter = filter },
                        label = { Text(filter.label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                            containerColor = MaterialTheme.colorScheme.surface,
                            labelColor = MaterialTheme.colorScheme.onSurfaceVariant
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = selectedFilter == filter,
                            borderColor = MaterialTheme.colorScheme.outlineVariant
                        )
                    )
                }
            }

            if (filteredDocuments.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    TactileCard(
                        elevation = 2.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (documents.isEmpty()) {
                                "Thư viện trống. Nhấn nút + để thêm văn bản, link bài viết hoặc tệp TXT/EPUB/PDF."
                            } else {
                                "Không tìm thấy tài liệu phù hợp với bộ lọc hiện tại."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(20.dp)
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(filteredDocuments, key = { it.id }) { doc ->
                        val isActive = doc.id == playbackState.documentId
                        val effectiveSpeed = if (isActive) playbackState.speed else settings.speechSpeed
                        DocumentCard(
                            doc = doc,
                            isActive = isActive,
                            speed = effectiveSpeed,
                            onPlay = { startPlayback(doc.id) },
                            onAddToQueue = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        container.db.queueDao().appendToQueue(doc.id)
                                    }
                                    snackbarHostState.showSnackbar("Đã thêm vào hàng đợi")
                                }
                            },
                            onRename = { renamingDoc = doc },
                            onResetProgress = {
                                scope.launch {
                                    if (doc.id == playbackState.documentId) {
                                        container.playbackController.clearDocumentIfActive(doc.id)
                                    }
                                    withContext(Dispatchers.IO) {
                                        container.db.documentDao().resetProgress(doc.id, System.currentTimeMillis())
                                    }
                                    snackbarHostState.showSnackbar("Đã đặt lại tiến độ về đầu")
                                }
                            },
                            onDelete = { deletingDoc = doc }
                        )
                    }
                }
            }
        }
    }

    if (showAddSheet) {
        AddContentSheet(
            documentImporter = container.documentImporter,
            onAddToQueue = { docId ->
                withContext(Dispatchers.IO) {
                    container.db.queueDao().appendToQueue(docId)
                }
                showAddSheet = false
                scope.launch {
                    snackbarHostState.showSnackbar("Đã thêm vào hàng đợi")
                }
            },
            onPlayNow = { docId ->
                showAddSheet = false
                startPlayback(docId)
            },
            onDismiss = { showAddSheet = false }
        )
    }

    renamingDoc?.let { target ->
        var newTitle by remember(target.id) { mutableStateOf(target.title) }
        AlertDialog(
            onDismissRequest = { renamingDoc = null },
            title = { Text("Đổi tên tài liệu") },
            text = {
                OutlinedTextField(
                    value = newTitle,
                    onValueChange = { newTitle = it },
                    label = { Text("Tên hiển thị") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newTitle.isNotBlank(),
                    onClick = {
                        val trimmed = newTitle.trim()
                        renamingDoc = null
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                container.db.documentDao().renameDocument(target.id, trimmed)
                            }
                            if (target.id == playbackState.documentId) {
                                container.playbackController.restoreLastSessionIfIdle()
                            }
                        }
                    }
                ) {
                    Text("Lưu")
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingDoc = null }) {
                    Text("Hủy")
                }
            }
        )
    }

    deletingDoc?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingDoc = null },
            title = { Text("Xóa tài liệu?") },
            text = {
                Text("Bạn có chắc muốn xóa \"${target.title}\" khỏi thư viện và hàng đợi không?")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingDoc = null
                        scope.launch {
                            container.playbackController.clearDocumentIfActive(target.id)
                            withContext(Dispatchers.IO) {
                                container.db.documentDao().deleteDocument(target.id)
                            }
                        }
                    }
                ) {
                    Text("Xóa", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingDoc = null }) {
                    Text("Hủy")
                }
            }
        )
    }
}

@Composable
private fun DocumentCard(
    doc: DocumentEntity,
    isActive: Boolean,
    speed: Float,
    onPlay: () -> Unit,
    onAddToQueue: () -> Unit,
    onRename: () -> Unit,
    onResetProgress: () -> Unit,
    onDelete: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }

    val globalIndex = doc.currentGlobalSentenceIndex
        .coerceAtLeast(if (doc.currentChapterIndex == 0) doc.currentSentenceIndex else 0)
    val progressFraction = when {
        doc.isCompleted -> 1f
        doc.totalSentences <= 0 -> 0f
        else -> (globalIndex.toFloat() / doc.totalSentences.toFloat()).coerceIn(0f, 1f)
    }
    val percent = (progressFraction * 100f).roundToInt().coerceIn(0, 100)
    val remainingSec = ListeningTimeEstimator.estimateRemainingSeconds(
        totalChars = doc.totalChars,
        totalSentences = doc.totalSentences,
        currentGlobalSentenceIndex = globalIndex,
        isCompleted = doc.isCompleted,
        speed = speed
    )
    val remainingText = ListeningTimeEstimator.formatRemainingTime(remainingSec, doc.isCompleted)
    val statusLine = when {
        doc.isCompleted -> "Đã nghe xong · 100%"
        remainingText.isNotEmpty() -> "$percent% · Còn $remainingText · ${doc.totalSentences} câu"
        else -> "$percent% · ${doc.totalSentences} câu"
    }

    TactileCard(
        highlighted = isActive,
        onClick = onPlay,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top
            ) {
                Text(
                    text = doc.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(top = 2.dp)
                )
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "Tùy chọn")
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Phát ngay") },
                            onClick = {
                                menuExpanded = false
                                onPlay()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Thêm vào Hàng đợi") },
                            onClick = {
                                menuExpanded = false
                                onAddToQueue()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Đổi tên") },
                            onClick = {
                                menuExpanded = false
                                onRename()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Đặt lại tiến độ") },
                            onClick = {
                                menuExpanded = false
                                onResetProgress()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Xóa") },
                            onClick = {
                                menuExpanded = false
                                onDelete()
                            }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SourceTypeBadge(sourceType = doc.sourceType)
                Text(
                    text = statusLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isActive) {
                        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            Spacer(Modifier.height(10.dp))
            TactileProgressBar(
                progress = progressFraction,
                modifier = Modifier.padding(end = 8.dp),
                trackColor = if (isActive) {
                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.16f)
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                }
            )
        }
    }
}
