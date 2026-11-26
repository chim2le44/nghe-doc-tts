package com.local.ttsreader.ui.queue

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.local.ttsreader.AppContainer
import com.local.ttsreader.playback.TtsPlaybackService
import com.local.ttsreader.ui.components.TactileCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueScreen(
    container: AppContainer,
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val queueDao = container.db.queueDao()

    val queueItems by queueDao.observeQueueWithDocuments().collectAsState(initial = emptyList())
    val playbackState by container.playbackController.state.collectAsState()
    val hasCompleted = queueItems.any { it.document.isCompleted }

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.only(
            WindowInsetsSides.Top + WindowInsetsSides.Horizontal
        ),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                title = {
                    Text(
                        text = "Hàng đợi",
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                actions = {
                    if (hasCompleted) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        queueDao.clearCompleted()
                                    }
                                }
                            }
                        ) {
                            Text("Xóa mục đã nghe xong")
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        if (queueItems.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                TactileCard(
                    elevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Hàng đợi trống. Thêm tài liệu từ Thư viện để nghe liên tiếp.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(20.dp)
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                itemsIndexed(queueItems, key = { _, entry -> entry.item.id }) { index, entry ->
                    val isCurrent = entry.document.id == playbackState.documentId
                    TactileCard(
                        highlighted = isCurrent,
                        onClick = {
                            container.playbackController.playDocument(
                                documentId = entry.document.id,
                                fromQueue = true
                            )
                            TtsPlaybackService.start(context)
                            onOpenPlayer()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (isCurrent) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.surfaceContainerHigh
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${index + 1}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isCurrent) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.document.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val status = when {
                                    isCurrent && playbackState.isPlaying -> "Đang phát"
                                    isCurrent -> "Đang chọn"
                                    entry.document.isCompleted -> "Đã nghe xong"
                                    else -> "${entry.document.totalSentences} câu"
                                }
                                Text(
                                    text = status,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isCurrent) {
                                        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }

                            IconButton(
                                enabled = index > 0,
                                onClick = {
                                    val above = queueItems[index - 1]
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            queueDao.swapPositions(entry.item.id, above.item.id)
                                        }
                                    }
                                }
                            ) {
                                Icon(Icons.Default.ArrowUpward, contentDescription = "Di chuyển lên")
                            }
                            IconButton(
                                enabled = index < queueItems.lastIndex,
                                onClick = {
                                    val below = queueItems[index + 1]
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            queueDao.swapPositions(entry.item.id, below.item.id)
                                        }
                                    }
                                }
                            ) {
                                Icon(Icons.Default.ArrowDownward, contentDescription = "Di chuyển xuống")
                            }
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            queueDao.removeFromQueue(entry.document.id)
                                        }
                                    }
                                }
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "Xóa khỏi hàng đợi")
                            }
                        }
                    }
                }
            }
        }
    }
}
