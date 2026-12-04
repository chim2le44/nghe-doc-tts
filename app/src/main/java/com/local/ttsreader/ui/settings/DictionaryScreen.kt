package com.local.ttsreader.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.room.withTransaction
import com.local.ttsreader.AppContainer
import com.local.ttsreader.data.db.PronunciationRuleEntity
import com.local.ttsreader.text.PronunciationProcessor
import com.local.ttsreader.ui.components.SectionLabel
import com.local.ttsreader.ui.components.TactileCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DictionaryScreen(
    container: AppContainer,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val dictionaryDao = container.db.dictionaryDao()

    val rules by dictionaryDao.observeAllRules().collectAsState(initial = emptyList())
    var sampleText by remember { mutableStateOf("TTS đọc file PDF và API 100%") }
    val previewOutput = remember(sampleText, rules) {
        PronunciationProcessor.apply(sampleText, rules)
    }

    var editingRule by remember { mutableStateOf<PronunciationRuleEntity?>(null) }
    var showRuleDialog by remember { mutableStateOf(false) }
    var deletingRule by remember { mutableStateOf<PronunciationRuleEntity?>(null) }
    var pendingImportedRules by remember { mutableStateOf<List<PronunciationRuleEntity>?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val rulesToExport = rules.toList()
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        val array = JSONArray()
                        rulesToExport.forEach { rule ->
                            array.put(
                                JSONObject().apply {
                                    put("pattern", rule.pattern)
                                    put("replacement", rule.replacement)
                                    put("isRegex", rule.isRegex)
                                    put("ignoreCase", rule.ignoreCase)
                                    put("wholeWord", rule.wholeWord)
                                    put("isEnabled", rule.isEnabled)
                                    put("sortOrder", rule.sortOrder)
                                }
                            )
                        }
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(array.toString(2).toByteArray(Charsets.UTF_8))
                        } ?: error("Không thể ghi tệp JSON.")
                    }
                }
                snackbarHostState.showSnackbar(
                    if (result.isSuccess) "Đã xuất ${rulesToExport.size} quy tắc"
                    else "Lỗi xuất tệp: ${result.exceptionOrNull()?.message ?: "Không xác định"}"
                )
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        val raw = context.contentResolver.openInputStream(uri)?.use { input ->
                            input.bufferedReader(Charsets.UTF_8).readText()
                        } ?: error("Không thể đọc tệp đã chọn.")
                        val array = JSONArray(raw)
                        val imported = buildList {
                            for (i in 0 until array.length()) {
                                val obj = array.getJSONObject(i)
                                val pattern = obj.getString("pattern")
                                val isRegex = obj.optBoolean("isRegex", false)
                                val validationError = PronunciationProcessor.validateRule(pattern, isRegex)
                                if (validationError != null) {
                                    error("Quy tắc thứ ${i + 1} không hợp lệ: $validationError")
                                }
                                add(
                                    PronunciationRuleEntity(
                                        pattern = pattern,
                                        replacement = obj.optString("replacement", ""),
                                        isRegex = isRegex,
                                        ignoreCase = obj.optBoolean("ignoreCase", true),
                                        wholeWord = obj.optBoolean("wholeWord", false),
                                        isEnabled = obj.optBoolean("isEnabled", true),
                                        sortOrder = obj.optInt("sortOrder", i)
                                    )
                                )
                            }
                        }
                        imported
                    }
                }
                result.fold(
                    onSuccess = { imported ->
                        if (rules.isEmpty()) {
                            withContext(Dispatchers.IO) {
                                dictionaryDao.replaceAllRules(imported)
                            }
                            snackbarHostState.showSnackbar("Đã nhập ${imported.size} quy tắc")
                        } else {
                            pendingImportedRules = imported
                        }
                    },
                    onFailure = { err ->
                        snackbarHostState.showSnackbar(
                            "Lỗi nhập JSON: ${err.message ?: "Định dạng không hợp lệ"}"
                        )
                    }
                )
            }
        }
    }

    fun moveRule(fromIndex: Int, toIndex: Int) {
        if (fromIndex !in rules.indices || toIndex !in rules.indices || fromIndex == toIndex) return
        val reordered = rules.toMutableList()
        val item = reordered.removeAt(fromIndex)
        reordered.add(toIndex, item)
        scope.launch {
            withContext(Dispatchers.IO) {
                container.db.withTransaction {
                    reordered.forEachIndexed { idx, rule ->
                        if (rule.sortOrder != idx) {
                            dictionaryDao.upsertRule(rule.copy(sortOrder = idx))
                        }
                    }
                }
            }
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
                title = { Text("Từ điển phát âm") },
                actions = {
                    IconButton(
                        onClick = {
                            importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                        }
                    ) {
                        Icon(Icons.Default.FileUpload, contentDescription = "Nhập JSON")
                    }
                    IconButton(
                        onClick = { exportLauncher.launch("tu-dien-phat-am.json") }
                    ) {
                        Icon(Icons.Default.FileDownload, contentDescription = "Xuất JSON")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            FloatingActionButton(
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 6.dp),
                onClick = {
                    editingRule = null
                    showRuleDialog = true
                }
            ) {
                Icon(Icons.Default.Add, contentDescription = "Thêm quy tắc")
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "__preview") {
                TactileCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SectionLabel("Thử nghiệm trực tiếp")
                        OutlinedTextField(
                            value = sampleText,
                            onValueChange = { sampleText = it },
                            label = { Text("Văn bản gốc") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = "Kết quả đọc:",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = previewOutput.ifBlank { "(Trống)" },
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            if (rules.isEmpty()) {
                item(key = "__empty") {
                    TactileCard(elevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 28.dp, horizontal = 16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Chưa có quy tắc nào. Nhấn + để thêm quy tắc thay thế từ.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                itemsIndexed(rules, key = { _, rule -> rule.id }) { index, rule ->
                    TactileCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${rule.pattern} → ${rule.replacement}",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    val flags = buildList {
                                        if (rule.isRegex) add("Regex")
                                        else if (rule.wholeWord) add("Nguyên từ")
                                        if (rule.ignoreCase) add("Không phân biệt hoa/thường")
                                    }
                                    if (flags.isNotEmpty()) {
                                        Text(
                                            text = flags.joinToString(" · "),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                Switch(
                                    checked = rule.isEnabled,
                                    onCheckedChange = { checked ->
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                dictionaryDao.upsertRule(rule.copy(isEnabled = checked))
                                            }
                                        }
                                    }
                                )
                            }

                            Spacer(Modifier.height(4.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                IconButton(
                                    enabled = index > 0,
                                    onClick = { moveRule(index, index - 1) }
                                ) {
                                    Icon(Icons.Default.ArrowUpward, contentDescription = "Lên")
                                }
                                IconButton(
                                    enabled = index < rules.lastIndex,
                                    onClick = { moveRule(index, index + 1) }
                                ) {
                                    Icon(Icons.Default.ArrowDownward, contentDescription = "Xuống")
                                }
                                IconButton(
                                    onClick = {
                                        editingRule = rule
                                        showRuleDialog = true
                                    }
                                ) {
                                    Icon(Icons.Default.Edit, contentDescription = "Sửa")
                                }
                                IconButton(
                                    onClick = { deletingRule = rule }
                                ) {
                                    Icon(Icons.Default.Delete, contentDescription = "Xóa")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    deletingRule?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingRule = null },
            title = { Text("Xóa quy tắc?") },
            text = { Text("Xóa quy tắc \"${target.pattern} → ${target.replacement}\"?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingRule = null
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                dictionaryDao.deleteRule(target.id)
                            }
                        }
                    }
                ) {
                    Text("Xóa", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingRule = null }) {
                    Text("Hủy")
                }
            }
        )
    }

    pendingImportedRules?.let { imported ->
        AlertDialog(
            onDismissRequest = { pendingImportedRules = null },
            title = { Text("Nhập ${imported.size} quy tắc") },
            text = {
                Text("Bạn muốn gộp thêm vào danh sách hiện có (${rules.size} quy tắc) hay ghi đè toàn bộ?")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingImportedRules = null
                        scope.launch {
                            val added = withContext(Dispatchers.IO) {
                                val existingKeys = rules.mapTo(HashSet()) {
                                    listOf(it.pattern, it.isRegex, it.ignoreCase, it.wholeWord)
                                }
                                var nextOrder = (rules.maxOfOrNull { it.sortOrder } ?: -1) + 1
                                val toInsert = imported.filter { item ->
                                    existingKeys.add(listOf(item.pattern, item.isRegex, item.ignoreCase, item.wholeWord))
                                }.map { item ->
                                    item.copy(sortOrder = nextOrder++)
                                }
                                if (toInsert.isNotEmpty()) {
                                    dictionaryDao.insertRules(toInsert)
                                }
                                toInsert.size
                            }
                            snackbarHostState.showSnackbar("Đã gộp thêm $added quy tắc mới")
                        }
                    }
                ) {
                    Text("Gộp thêm")
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { pendingImportedRules = null }) {
                        Text("Hủy")
                    }
                    TextButton(
                        onClick = {
                            pendingImportedRules = null
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    dictionaryDao.replaceAllRules(imported)
                                }
                                snackbarHostState.showSnackbar("Đã ghi đè ${imported.size} quy tắc")
                            }
                        }
                    ) {
                        Text("Ghi đè toàn bộ", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        )
    }

    if (showRuleDialog) {
        val current = editingRule
        RuleEditorDialog(
            initialRule = current,
            onSave = { pattern, replacement, isRegex, ignoreCase, wholeWord ->
                val nextOrder = current?.sortOrder ?: ((rules.maxOfOrNull { it.sortOrder } ?: -1) + 1)
                val updated = PronunciationRuleEntity(
                    id = current?.id ?: 0L,
                    pattern = pattern,
                    replacement = replacement,
                    isRegex = isRegex,
                    ignoreCase = ignoreCase,
                    wholeWord = if (isRegex) false else wholeWord,
                    isEnabled = current?.isEnabled ?: true,
                    sortOrder = nextOrder
                )
                scope.launch {
                    withContext(Dispatchers.IO) {
                        dictionaryDao.upsertRule(updated)
                    }
                }
                showRuleDialog = false
                editingRule = null
            },
            onDismiss = {
                showRuleDialog = false
                editingRule = null
            }
        )
    }
}

@Composable
private fun RuleEditorDialog(
    initialRule: PronunciationRuleEntity?,
    onSave: (pattern: String, replacement: String, isRegex: Boolean, ignoreCase: Boolean, wholeWord: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var pattern by remember(initialRule) { mutableStateOf(initialRule?.pattern.orEmpty()) }
    var replacement by remember(initialRule) { mutableStateOf(initialRule?.replacement.orEmpty()) }
    var isRegex by remember(initialRule) { mutableStateOf(initialRule?.isRegex ?: false) }
    var ignoreCase by remember(initialRule) { mutableStateOf(initialRule?.ignoreCase ?: true) }
    var wholeWord by remember(initialRule) { mutableStateOf(initialRule?.wholeWord ?: true) }
    var validationError by remember(initialRule) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (initialRule == null) "Thêm quy tắc phát âm" else "Sửa quy tắc phát âm")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = pattern,
                    onValueChange = {
                        pattern = it
                        validationError = null
                    },
                    label = { Text("Từ / mẫu cần thay thế") },
                    isError = validationError != null,
                    supportingText = validationError?.let { err -> { Text(err) } },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = replacement,
                    onValueChange = { replacement = it },
                    label = { Text("Cách đọc thay thế") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            isRegex = !isRegex
                            validationError = null
                        },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Biểu thức chính quy (Regex)",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = isRegex,
                        onCheckedChange = {
                            isRegex = it
                            validationError = null
                        }
                    )
                }
                if (!isRegex) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { wholeWord = !wholeWord },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Khớp nguyên từ (tránh đè từ ghép)",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = wholeWord,
                            onCheckedChange = { wholeWord = it }
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { ignoreCase = !ignoreCase },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Không phân biệt hoa/thường",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = ignoreCase,
                        onCheckedChange = { ignoreCase = it }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val error = PronunciationProcessor.validateRule(pattern, isRegex)
                    if (error != null) {
                        validationError = error
                    } else {
                        onSave(pattern, replacement, isRegex, ignoreCase, wholeWord)
                    }
                }
            ) {
                Text("Lưu")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Hủy")
            }
        }
    )
}
