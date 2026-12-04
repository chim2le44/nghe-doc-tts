package com.local.ttsreader.ui.library

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.unit.dp
import com.local.ttsreader.data.db.SourceType
import com.local.ttsreader.ingest.DocumentImporter
import com.local.ttsreader.ui.components.TactileCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddContentSheet(
    documentImporter: DocumentImporter,
    onAddToQueue: suspend (Long) -> Unit,
    onPlayNow: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var selectedTab by remember { mutableIntStateOf(0) }
    var pasteTitle by remember { mutableStateOf("") }
    var pasteText by remember { mutableStateOf("") }
    var webUrl by remember { mutableStateOf("") }
    var isImporting by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var fileQueueMode by remember { mutableStateOf(false) }

    fun runImport(action: suspend () -> Unit) {
        if (isImporting) return
        isImporting = true
        errorMessage = null
        scope.launch {
            runCatching { action() }
                .onFailure { t ->
                    errorMessage = t.message?.takeIf { it.isNotBlank() }
                        ?: "Không thể nhập nội dung."
                }
            isImporting = false
        }
    }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val queueAfterImport = fileQueueMode
            runImport {
                val docId = withContext(Dispatchers.IO) {
                    documentImporter.importUri(uri)
                }
                if (queueAfterImport) {
                    onAddToQueue(docId)
                } else {
                    onPlayNow(docId)
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!isImporting) onDismiss() },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Thêm nội dung",
                style = MaterialTheme.typography.titleLarge
            )

            PrimaryTabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = {
                        if (!isImporting) {
                            selectedTab = 0
                            errorMessage = null
                        }
                    },
                    text = { Text("Dán văn bản") }
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = {
                        if (!isImporting) {
                            selectedTab = 1
                            errorMessage = null
                        }
                    },
                    text = { Text("Nhập link") }
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = {
                        if (!isImporting) {
                            selectedTab = 2
                            errorMessage = null
                        }
                    },
                    text = { Text("Mở file") }
                )
            }

            if (isImporting) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            errorMessage?.let { msg ->
                Text(
                    text = msg,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            when (selectedTab) {
                0 -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            enabled = !isImporting,
                            onClick = {
                                val clip = clipboard.getText()?.text?.trim().orEmpty()
                                if (clip.isEmpty()) {
                                    errorMessage = "Clipboard đang trống."
                                } else {
                                    pasteText = clip
                                    errorMessage = null
                                }
                            }
                        ) {
                            Icon(Icons.Default.ContentPaste, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Dán từ Clipboard")
                        }
                    }
                    OutlinedTextField(
                        value = pasteTitle,
                        onValueChange = { pasteTitle = it },
                        label = { Text("Tiêu đề (không bắt buộc)") },
                        singleLine = true,
                        enabled = !isImporting,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = pasteText,
                        onValueChange = { pasteText = it },
                        label = { Text("Dán văn bản cần đọc") },
                        minLines = 5,
                        maxLines = 10,
                        enabled = !isImporting,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                if (pasteText.isBlank()) {
                                    errorMessage = "Vui lòng nhập nội dung văn bản."
                                    return@OutlinedButton
                                }
                                runImport {
                                    val docId = withContext(Dispatchers.IO) {
                                        documentImporter.importPlainText(
                                            text = pasteText,
                                            title = pasteTitle.ifBlank { null },
                                            sourceType = SourceType.PASTE
                                        )
                                    }
                                    onAddToQueue(docId)
                                }
                            },
                            enabled = !isImporting,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Thêm vào Hàng đợi")
                        }
                        Button(
                            onClick = {
                                if (pasteText.isBlank()) {
                                    errorMessage = "Vui lòng nhập nội dung văn bản."
                                    return@Button
                                }
                                runImport {
                                    val docId = withContext(Dispatchers.IO) {
                                        documentImporter.importPlainText(
                                            text = pasteText,
                                            title = pasteTitle.ifBlank { null },
                                            sourceType = SourceType.PASTE
                                        )
                                    }
                                    onPlayNow(docId)
                                }
                            },
                            enabled = !isImporting,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Lưu & Nghe ngay")
                        }
                    }
                }

                1 -> {
                    OutlinedTextField(
                        value = webUrl,
                        onValueChange = { webUrl = it },
                        label = { Text("Nhập link bài viết (https://...)") },
                        singleLine = true,
                        enabled = !isImporting,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                if (webUrl.isBlank()) {
                                    errorMessage = "Vui lòng nhập đường dẫn bài viết."
                                    return@OutlinedButton
                                }
                                runImport {
                                    val docId = withContext(Dispatchers.IO) {
                                        documentImporter.importWebUrl(webUrl)
                                    }
                                    onAddToQueue(docId)
                                }
                            },
                            enabled = !isImporting,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Thêm vào Hàng đợi")
                        }
                        Button(
                            onClick = {
                                if (webUrl.isBlank()) {
                                    errorMessage = "Vui lòng nhập đường dẫn bài viết."
                                    return@Button
                                }
                                runImport {
                                    val docId = withContext(Dispatchers.IO) {
                                        documentImporter.importWebUrl(webUrl)
                                    }
                                    onPlayNow(docId)
                                }
                            },
                            enabled = !isImporting,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Tải & Nghe ngay")
                        }
                    }
                }

                2 -> {
                    TactileCard(elevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Hỗ trợ định dạng TXT, EPUB và PDF từ bộ nhớ thiết bị.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = {
                                    fileQueueMode = false
                                    openDocumentLauncher.launch(
                                        arrayOf(
                                            "text/plain",
                                            "application/epub+zip",
                                            "application/pdf",
                                            "*/*"
                                        )
                                    )
                                },
                                enabled = !isImporting,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.UploadFile, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Mở file & Nghe ngay")
                            }
                            OutlinedButton(
                                onClick = {
                                    fileQueueMode = true
                                    openDocumentLauncher.launch(
                                        arrayOf(
                                            "text/plain",
                                            "application/epub+zip",
                                            "application/pdf",
                                            "*/*"
                                        )
                                    )
                                },
                                enabled = !isImporting,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Chọn file thêm vào Hàng đợi")
                            }
                        }
                    }
                }
            }
        }
    }
}
