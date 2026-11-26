package com.local.ttsreader.diag

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class LogLevel(val shortLabel: String) {
    DEBUG("D"),
    INFO("I"),
    WARN("W"),
    ERROR("E")
}

data class LogEntry(
    val timestampMs: Long,
    val level: LogLevel,
    val tag: String,
    val message: String
)

/** Thread-safe in-memory ring-buffer logger mirrored to Android Logcat. */
object AppLogger {

    const val MAX_ENTRIES = 500
    private const val LOGCAT_PREFIX = "TtsReader/"

    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>(MAX_ENTRIES)
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    fun d(tag: String, message: String) {
        log(LogLevel.DEBUG, tag, message)
    }

    fun i(tag: String, message: String) {
        log(LogLevel.INFO, tag, message)
    }

    fun w(tag: String, message: String) {
        log(LogLevel.WARN, tag, message)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        val fullMessage = if (throwable != null) {
            val detail = throwable.message?.takeIf { it.isNotBlank() } ?: throwable::class.java.simpleName
            "$message: $detail"
        } else {
            message
        }
        log(LogLevel.ERROR, tag, fullMessage, throwable)
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _logs.value = emptyList()
        }
    }

    fun formatForExport(entries: List<LogEntry> = logs.value): String {
        if (entries.isEmpty()) return ""
        val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return entries.joinToString(separator = "\n") { entry ->
            val timeStr = formatter.format(Date(entry.timestampMs))
            "$timeStr [${entry.level.shortLabel}/${entry.tag}] ${entry.message}"
        }
    }

    private fun log(
        level: LogLevel,
        tag: String,
        message: String,
        throwable: Throwable? = null
    ) {
        val entry = LogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = message
        )
        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            _logs.value = buffer.toList()
        }
        runCatching {
            val logTag = "$LOGCAT_PREFIX$tag"
            when (level) {
                LogLevel.DEBUG -> Log.d(logTag, message)
                LogLevel.INFO -> Log.i(logTag, message)
                LogLevel.WARN -> Log.w(logTag, message)
                LogLevel.ERROR -> if (throwable != null) Log.e(logTag, message, throwable) else Log.e(logTag, message)
            }
        }
    }
}
