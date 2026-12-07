package com.avestv.protocol

import kotlinx.serialization.encodeToString
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe ring-buffer + rolling JSON-lines file logger shared across TV and Phone.
 * Keeps up to [maxEntries] in memory and rotates [logFile] when it exceeds [maxFileBytes].
 */
class DebugLogStore(
    private val logFile: File? = null,
    private val maxEntries: Int = 500,
    private val maxFileBytes: Long = 512L * 1024L,
    private val onLog: ((LogEntry) -> Unit)? = null,
) : Closeable {
    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>(maxEntries.coerceAtLeast(16))
    private val nextId = AtomicLong(1L)
    private var fileOut: FileOutputStream? = null
    private var currentFileBytes: Long = 0L
    private var dirEnsured: Boolean = false

    init {
        loadExistingFromFile()
    }

    fun log(level: String, tag: String, message: String): LogEntry {
        val entry = LogEntry(
            id = nextId.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            level = level.uppercase(),
            tag = tag,
            message = message,
        )
        val lineBytes = if (logFile != null) {
            (DiscoveryProtocol.json.encodeToString(entry) + "\n").toByteArray(StandardCharsets.UTF_8)
        } else {
            null
        }
        synchronized(lock) {
            if (buffer.size >= maxEntries) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            if (lineBytes != null) {
                appendToFileLocked(lineBytes)
            }
        }
        runCatching { onLog?.invoke(entry) }
        return entry
    }

    fun info(tag: String, message: String): LogEntry = log("INFO", tag, message)

    fun warn(tag: String, message: String): LogEntry = log("WARN", tag, message)

    fun error(tag: String, message: String, error: Throwable? = null): LogEntry {
        val detail = if (error != null) {
            ": ${error.javaClass.simpleName}: ${error.message ?: "unknown"}"
        } else {
            ""
        }
        return log("ERROR", tag, "$message$detail")
    }

    fun entries(limit: Int = 200, sinceId: Long = 0L): List<LogEntry> {
        val capped = limit.coerceIn(1, maxEntries)
        return synchronized(lock) {
            val total = buffer.size
            if (total == 0) return@synchronized emptyList()
            if (sinceId <= 0L) {
                val start = (total - capped).coerceAtLeast(0)
                val out = ArrayList<LogEntry>(total - start)
                for (i in start until total) {
                    out.add(buffer[i])
                }
                out
            } else {
                val out = ArrayList<LogEntry>(minOf(capped, total))
                var startIdx = total
                for (i in total - 1 downTo 0) {
                    if (buffer[i].id <= sinceId) break
                    startIdx = i
                    if (total - i >= capped) break
                }
                for (i in startIdx until total) {
                    out.add(buffer[i])
                }
                out
            }
        }
    }

    fun entriesJson(limit: Int = 200, sinceId: Long = 0L): String =
        DiscoveryProtocol.json.encodeToString(entries(limit, sinceId))

    fun clear(): Int {
        val removed: Int
        synchronized(lock) {
            removed = buffer.size
            buffer.clear()
            closeStreamLocked()
            currentFileBytes = 0L
            val file = logFile
            if (file != null) {
                runCatching {
                    if (file.exists()) file.delete()
                    val rotated = File(file.parentFile, "${file.name}.1")
                    if (rotated.exists()) rotated.delete()
                }
            }
        }
        return removed
    }

    override fun close() {
        synchronized(lock) {
            closeStreamLocked()
        }
    }

    private fun loadExistingFromFile() {
        val file = logFile ?: return
        if (!file.isFile) return
        val tail = ArrayDeque<LogEntry>(maxEntries.coerceAtLeast(16))
        var maxLoadedId = 0L
        runCatching {
            file.forEachLine(StandardCharsets.UTF_8) { raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return@forEachLine
                val entry = runCatching { DiscoveryProtocol.json.decodeFromString<LogEntry>(trimmed) }.getOrNull()
                    ?: return@forEachLine
                if (tail.size >= maxEntries) {
                    tail.removeFirst()
                }
                tail.addLast(entry)
                if (entry.id > maxLoadedId) {
                    maxLoadedId = entry.id
                }
            }
        }
        synchronized(lock) {
            currentFileBytes = file.length()
            if (tail.isNotEmpty()) {
                buffer.addAll(tail)
                if (maxLoadedId >= nextId.get()) {
                    nextId.set(maxLoadedId + 1L)
                }
            }
        }
    }

    private fun appendToFileLocked(lineBytes: ByteArray) {
        val file = logFile ?: return
        runCatching {
            if (!dirEnsured) {
                file.parentFile?.mkdirs()
                dirEnsured = true
            }
            if (currentFileBytes >= maxFileBytes && file.exists()) {
                closeStreamLocked()
                val backup = File(file.parentFile, "${file.name}.1")
                if (backup.exists()) backup.delete()
                file.renameTo(backup)
                currentFileBytes = 0L
            }
            var out = fileOut
            if (out == null) {
                out = FileOutputStream(file, true)
                fileOut = out
                if (currentFileBytes == 0L && file.exists()) {
                    currentFileBytes = file.length()
                }
            }
            out.write(lineBytes)
            currentFileBytes += lineBytes.size
        }.onFailure {
            closeStreamLocked()
        }
    }

    private fun closeStreamLocked() {
        runCatching { fileOut?.close() }
        fileOut = null
    }
}
