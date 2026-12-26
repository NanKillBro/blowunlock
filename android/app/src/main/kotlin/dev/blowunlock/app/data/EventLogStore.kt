package dev.blowunlock.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

object EventLogStore {
    private const val MAX_LINES = 300
    private const val FILE_NAME = "events.log"

    private val lock = Any()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val urlPathRegex = Regex("""((?:https?|wss?)://[^/\s"'<>]+)/[^\s"'<>]+""", RegexOption.IGNORE_CASE)
    private val bearerRegex = Regex("""Bearer\s+\S+""", RegexOption.IGNORE_CASE)
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "blowunlock-eventlog-io").apply { isDaemon = true }
    }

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
        val sanitized = message
            .replace('\n', ' ')
            .replace('\r', ' ')
            .let { bearerRegex.replace(it, "Bearer <REDACTED>") }
            .let { urlPathRegex.replace(it, "$1/<REDACTED>") }
            .take(300)
        val line = "$ts [$tag] $sanitized"
        val snapshot: List<String>
        val file: File?
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
            snapshot = buffer.toList()
            _entries.value = snapshot
            file = logFile
        }
        if (file != null) {
            ioExecutor.execute { persistFile(file, snapshot) }
        }
    }

    fun clear() {
        val file: File?
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
            file = logFile
        }
        if (file != null) {
            ioExecutor.execute { persistFile(file, emptyList()) }
        }
    }

    fun dumpText(): String = synchronized(lock) {
        buffer.joinToString("\n")
    }

    private fun persistFile(file: File, lines: List<String>) {
        try {
            file.writeText(lines.joinToString("\n") + if (lines.isNotEmpty()) "\n" else "", Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }
}
