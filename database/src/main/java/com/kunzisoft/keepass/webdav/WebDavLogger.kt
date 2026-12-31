package com.kunzisoft.keepass.webdav

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Opt-in local debug log for WebDAV requests/responses.
 * Stored in app-private filesDir; credentials are never written.
 */
object WebDavLogger {

    private const val FILE_NAME = "webdav-debug.log"
    private const val MAX_BYTES = 512L * 1024
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile
    var enabled: Boolean = false

    fun setEnabled(context: Context, on: Boolean) {
        enabled = on
        if (on) log(context, "=== Dev mode enabled ===")
    }

    @Synchronized
    fun log(context: Context, message: String) {
        if (!enabled) return
        runCatching {
            val file = file(context)
            val line = "${stamp.format(Date())} $message\n"
            FileOutputStreamCompat.append(file, line, MAX_BYTES)
        }
    }

    fun read(context: Context): String =
        runCatching { file(context).readText(Charsets.UTF_8) }.getOrDefault("")

    fun clear(context: Context) {
        runCatching { file(context).writeText("", Charsets.UTF_8) }
    }

    fun maskAuth(value: String?): String =
        if (value == null) "-" else value.substringBefore(' ').let { "$it <hidden>" }

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    private object FileOutputStreamCompat {
        fun append(file: File, text: String, maxBytes: Long) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            java.io.FileOutputStream(file, true).use { it.write(bytes) }
            if (file.length() > maxBytes) {
                val all = file.readBytes()
                file.writeBytes(all.copyOfRange(all.size - (maxBytes / 2).toInt(), all.size))
            }
        }
    }
}
