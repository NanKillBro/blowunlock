package dev.blowunlock.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object EventLogStore {
    private const val MAX_LINES = 300
    private const val FILE_NAME = "events.log"

    private val lock = Any()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    private var logFile: File? = null
    private val buffer = ArrayDeque<String>(MAX_LINES)
    private val _entries = MutableStateFlow<List<String>>(emptyList())
    val entries: StateFlow<List<String>> = _entries.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (logFile != null) return
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            logFile = file
            if (file.exists()) {
                try {
                    val lines = file.readLines(Charsets.UTF_8).takeLast(MAX_LINES)
                    buffer.clear()
                    buffer.addAll(lines)
                    _entries.value = buffer.toList()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun log(tag: String, message: String) {
        val ts = synchronized(fmt) { fmt.format(Date()) }
        val sanitized = message.replace('\n', ' ').replace('\r', ' ').take(300)
        val line = "$ts [$tag] $sanitized"
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
            val snapshot = buffer.toList()
            _entries.value = snapshot
            persistLocked(snapshot)
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
            try {
                logFile?.writeText("", Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
    }

    fun dumpText(): String = synchronized(lock) {
        buffer.joinToString("\n")
    }

    private fun persistLocked(lines: List<String>) {
        val file = logFile ?: return
        try {
            file.writeText(lines.joinToString("\n") + if (lines.isNotEmpty()) "\n" else "", Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }
}
