package com.kaios.runner.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Downloads files to the device's public Downloads collection.
 *
 * Two things feed this. GeckoView calls `ContentDelegate.onExternalResponse` when a
 * navigation produces something the engine will not display — that is what a "download"
 * actually is while browsing, and without the delegate the tap simply does nothing. Apps
 * can also start one explicitly over the bridge.
 *
 * Files land in the shared Downloads collection rather than app-private storage, so they
 * survive uninstall and are visible to a file manager. On API 29+ that goes through
 * MediaStore, which needs no storage permission; below that it is a direct write to the
 * public Downloads directory.
 */
class DownloadService(private val context: Context) {

    data class Record(
        val id: Long,
        val filename: String,
        val url: String,
        val mimeType: String,
        @Volatile var totalBytes: Long,
        @Volatile var bytesWritten: Long = 0,
        @Volatile var state: String = STATE_RUNNING,
        @Volatile var error: String? = null,
        @Volatile var target: String? = null,
        val startedAt: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("filename", filename)
            .put("url", url)
            .put("mimeType", mimeType)
            .put("totalBytes", totalBytes)
            .put("bytesWritten", bytesWritten)
            .put("state", state)
            .put("error", error)
            .put("path", target)
            .put("startedAt", startedAt)
            // Firefox OS/KaiOS DownloadManager wording, so mozDownloadManager consumers
            // can read the same object without translation.
            .put("currentBytes", bytesWritten)
            .put("totalBytesExpected", totalBytes)
    }

    private val executor = Executors.newFixedThreadPool(2)
    private val records = ConcurrentHashMap<Long, Record>()
    private val cancelled = ConcurrentHashMap<Long, AtomicBoolean>()
    private val nextId = AtomicLong(System.currentTimeMillis())
    private val notifications by lazy {
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    }

    /** Called when a page navigation turns out to be a file rather than a document. */
    fun enqueue(
        url: String,
        headers: Map<String, String>,
        body: InputStream?,
        suggestedName: String? = null,
    ): Record {
        val mime = headers.entryIgnoreCase("content-type")?.substringBefore(';')?.trim().orEmpty()
        val total = headers.entryIgnoreCase("content-length")?.toLongOrNull() ?: -1L
        val name = suggestedName
            ?: fileNameFrom(headers.entryIgnoreCase("content-disposition"), url, mime)

        val record = Record(
            id = nextId.incrementAndGet(),
            filename = name,
            url = url,
            mimeType = mime.ifBlank { "application/octet-stream" },
            totalBytes = total,
            startedAt = System.currentTimeMillis(),
        )
        records[record.id] = record
        cancelled[record.id] = AtomicBoolean(false)

        if (body == null) {
            fail(record, "No response body")
            return record
        }

        executor.execute { runDownload(record, body) }
        return record
    }

    /**
     * Starts a download for a URL an app asked for, rather than one the engine handed us.
     *
     * The same public-host rule as the loopback proxy applies: this writes into shared
     * storage that any app can then read, so without it a page could use the runtime to
     * fetch an internal address and pick the result up from Downloads.
     */
    fun enqueueUrl(url: String, suggestedName: String? = null): Result<Record> {
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        if (!com.kaios.runner.runtime.NetworkTargets.isAllowedTarget(uri)) {
            return Result.failure(IllegalArgumentException("Downloads must use a public HTTPS URL"))
        }

        val record = Record(
            id = nextId.incrementAndGet(),
            filename = suggestedName?.let { sanitize(it) }?.ifBlank { null }
                ?: fileNameFrom(null, url, null),
            url = url,
            mimeType = "application/octet-stream",
            totalBytes = -1L,
            startedAt = System.currentTimeMillis(),
        )
        records[record.id] = record
        cancelled[record.id] = AtomicBoolean(false)

        executor.execute {
            val connection = runCatching {
                (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    setRequestProperty("Accept", "*/*")
                }
            }.getOrNull()

            if (connection == null) {
                fail(record, "Could not open the connection")
                return@execute
            }
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    // Redirects are re-validated rather than followed blindly, exactly as
                    // the proxy does, so a public URL cannot bounce onto a private one.
                    val location = connection.getHeaderField("Location")
                    val next = runCatching { uri!!.resolve(location) }.getOrNull()
                    if (location.isNullOrBlank() ||
                        !com.kaios.runner.runtime.NetworkTargets.isAllowedTarget(next)
                    ) {
                        fail(record, "Download redirected to a blocked address")
                        return@execute
                    }
                    connection.disconnect()
                    records.remove(record.id)
                    cancelled.remove(record.id)
                    enqueueUrl(next.toString(), record.filename)
                    return@execute
                }
                if (code !in 200..299) {
                    fail(record, "Server returned $code")
                    return@execute
                }
                connection.contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() }
                val length = connection.contentLengthLong
                if (length > 0) record.totalBytes = length
                runDownload(record, connection.inputStream)
            } catch (error: Throwable) {
                fail(record, error.message ?: "Download failed")
            } finally {
                runCatching { connection.disconnect() }
            }
        }
        return Result.success(record)
    }

    fun cancel(id: Long): Boolean {
        val flag = cancelled[id] ?: return false
        flag.set(true)
        return true
    }

    fun remove(id: Long): Boolean {
        cancelled.remove(id)
        return records.remove(id) != null
    }

    fun list(): List<Record> = records.values.sortedByDescending { it.startedAt }

    fun get(id: Long): Record? = records[id]

    /** JSON array of every known download, newest first. */
    fun listJson(): JSONArray = JSONArray().also { array ->
        list().forEach { array.put(it.toJson()) }
    }

    private fun runDownload(record: Record, body: InputStream) {
        val flag = cancelled[record.id] ?: AtomicBoolean(false)
        var output: OutputStream? = null
        var mediaUri: Uri? = null
        var legacyFile: File? = null

        try {
            notifyProgress(record)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, record.filename)
                    put(MediaStore.Downloads.MIME_TYPE, record.mimeType)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                mediaUri = context.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                ) ?: error("Could not create a Downloads entry")
                output = context.contentResolver.openOutputStream(mediaUri)
                    ?: error("Could not open the Downloads entry")
                record.target = mediaUri.toString()
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                )
                check(dir.mkdirs() || dir.isDirectory) { "Downloads directory unavailable" }
                legacyFile = uniqueFile(dir, record.filename)
                output = FileOutputStream(legacyFile)
                record.target = legacyFile.absolutePath
            }

            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var lastNotifiedAt = 0L
            body.use { input ->
                while (true) {
                    if (flag.get()) throw InterruptedException("Cancelled")
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    record.bytesWritten += read
                    // Notifying on every chunk would spend more time in the notification
                    // manager than in the copy loop.
                    val now = System.currentTimeMillis()
                    if (now - lastNotifiedAt > PROGRESS_INTERVAL_MS) {
                        lastNotifiedAt = now
                        notifyProgress(record)
                    }
                }
            }
            output.flush()
            output.close()
            output = null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaUri != null) {
                context.contentResolver.update(
                    mediaUri,
                    ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                    null,
                    null
                )
            }
            if (record.totalBytes < 0) record.totalBytes = record.bytesWritten
            record.state = STATE_SUCCEEDED
            notifyDone(record)
            Log.i(TAG, "Downloaded ${record.filename} (${record.bytesWritten} bytes)")
        } catch (interrupted: InterruptedException) {
            record.state = STATE_CANCELLED
            record.error = "Cancelled"
            discard(output, mediaUri, legacyFile)
            output = null
            notifyDone(record)
        } catch (error: Throwable) {
            Log.w(TAG, "Download failed: ${record.url}", error)
            fail(record, error.message ?: "Download failed")
            discard(output, mediaUri, legacyFile)
            output = null
        } finally {
            runCatching { output?.close() }
            cancelled.remove(record.id)
        }
    }

    /** A partial file is worse than none: it looks complete in a file manager. */
    private fun discard(output: OutputStream?, mediaUri: Uri?, legacyFile: File?) {
        runCatching { output?.close() }
        runCatching { mediaUri?.let { context.contentResolver.delete(it, null, null) } }
        runCatching { legacyFile?.delete() }
    }

    private fun fail(record: Record, message: String) {
        record.state = STATE_FAILED
        record.error = message
        notifyDone(record)
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val stem = name.substringBeforeLast('.', name)
        val extension = name.substringAfterLast('.', "")
        var index = 1
        while (candidate.exists() && index < 1000) {
            val suffix = if (extension.isEmpty()) "" else ".$extension"
            candidate = File(dir, "$stem ($index)$suffix")
            index++
        }
        return candidate
    }

    // ---------------------------------------------------------------- notifications

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = notifications ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notifyProgress(record: Record) {
        runCatching {
            ensureChannel()
            val indeterminate = record.totalBytes <= 0
            val percent = if (indeterminate) 0 else
                ((record.bytesWritten * 100) / record.totalBytes).toInt().coerceIn(0, 100)
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(record.filename)
                .setContentText(
                    if (indeterminate) formatBytes(record.bytesWritten)
                    else "${formatBytes(record.bytesWritten)} / ${formatBytes(record.totalBytes)}"
                )
                .setProgress(100, percent, indeterminate)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
            notifications?.notify(record.id.toInt(), builder.build())
        }
    }

    private fun notifyDone(record: Record) {
        runCatching {
            ensureChannel()
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(record.filename)
                .setContentText(
                    when (record.state) {
                        STATE_SUCCEEDED -> "Saved to Downloads · ${formatBytes(record.bytesWritten)}"
                        STATE_CANCELLED -> "Cancelled"
                        else -> record.error ?: "Failed"
                    }
                )
                .setAutoCancel(true)
                .setOngoing(false)
            notifications?.notify(record.id.toInt(), builder.build())
        }
    }

    companion object {
        @Volatile private var instance: DownloadService? = null

        /**
         * Downloads outlive the page that started them and are surfaced by the bridge as
         * well as by the engine's own hook, so both paths must see the same list.
         */
        fun getInstance(context: Context): DownloadService =
            instance ?: synchronized(this) {
                instance ?: DownloadService(context.applicationContext).also { instance = it }
            }

        private const val TAG = "DownloadService"
        private const val CHANNEL_ID = "kaios_downloads"
        private const val PROGRESS_INTERVAL_MS = 500L

        const val STATE_RUNNING = "downloading"
        const val STATE_SUCCEEDED = "succeeded"
        const val STATE_FAILED = "failed"
        const val STATE_CANCELLED = "stopped"

        private fun Map<String, String>.entryIgnoreCase(key: String): String? =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

        internal fun formatBytes(count: Long): String = when {
            count < 0 -> "?"
            count < 1024 -> "$count B"
            count < 1024 * 1024 -> String.format("%.1f KB", count / 1024.0)
            count < 1024L * 1024 * 1024 -> String.format("%.1f MB", count / (1024.0 * 1024))
            else -> String.format("%.2f GB", count / (1024.0 * 1024 * 1024))
        }

        /**
         * Works out a filename, preferring the server's `Content-Disposition` over the URL
         * path. The result is always sanitised: a header is attacker-controlled, and a name
         * containing a path separator would otherwise escape the Downloads directory.
         */
        internal fun fileNameFrom(
            contentDisposition: String?,
            url: String,
            mimeType: String?,
        ): String {
            val fromHeader = contentDisposition?.let { header ->
                RFC5987.find(header)?.groupValues?.getOrNull(1)?.let { encoded ->
                    runCatching { java.net.URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
                } ?: QUOTED_FILENAME.find(header)?.groupValues?.getOrNull(1)
                ?: BARE_FILENAME.find(header)?.groupValues?.getOrNull(1)
            }

            val fromUrl = runCatching {
                java.net.URI(url).path.orEmpty().substringAfterLast('/')
            }.getOrNull()

            val raw = listOf(fromHeader, fromUrl)
                .firstOrNull { !it.isNullOrBlank() }
                ?.trim()
                .orEmpty()

            val safe = sanitize(raw)
            if (safe.isNotEmpty()) return safe

            val extension = when {
                mimeType.isNullOrBlank() -> "bin"
                else -> android.webkit.MimeTypeMap.getSingleton()
                    .getExtensionFromMimeType(mimeType) ?: "bin"
            }
            return "download-${System.currentTimeMillis()}.$extension"
        }

        private fun sanitize(name: String): String = name
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .filterNot { it.code == 0 }
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .trim(' ', '.')
            .take(120)

        private val RFC5987 = Regex("""filename\*\s*=\s*[^']*'[^']*'([^;]+)""", RegexOption.IGNORE_CASE)
        private val QUOTED_FILENAME = Regex("""filename\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
        private val BARE_FILENAME = Regex("""filename\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE)
    }
}
