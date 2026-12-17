package com.kaios.runner.services

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.util.Log
import java.io.File

class StorageService(private val context: Context) {

    private val TAG = "StorageService"

    /**
     * Returns the root directory for a named storage type used for WRITING and
     * for the app's own sandboxed files. This is always the app-specific
     * external files directory so writes never require permission on API 26+.
     */
    private fun storageRoot(storageName: String): File {
        val subDir = when (storageName) {
            "pictures", "photos" -> "Pictures"
            "music", "audio" -> "Music"
            "videos" -> "Movies"
            "downloads" -> "Download"
            else -> "sdcard" // default "sdcard" storage
        }
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, subDir)
        dir.mkdirs()
        return dir
    }

    /**
     * Maps a KaiOS storage name to the matching public/shared external storage
     * directory (e.g. the real device Pictures / Music folders). These are only
     * readable when the corresponding media permission has been granted; the
     * caller must request it first. Returns null when the storage type has no
     * shared equivalent or the directory is not accessible.
     */
    private fun sharedRoot(storageName: String): File? {
        val type = when (storageName) {
            "pictures", "photos" -> Environment.DIRECTORY_PICTURES
            "music", "audio" -> Environment.DIRECTORY_MUSIC
            "videos" -> Environment.DIRECTORY_MOVIES
            "downloads" -> Environment.DIRECTORY_DOWNLOADS
            else -> null
        } ?: return null
        return try {
            @Suppress("DEPRECATION")
            Environment.getExternalStoragePublicDirectory(type)
                ?.takeIf { it.isDirectory && it.canRead() }
        } catch (e: Exception) {
            Log.w(TAG, "Shared storage not accessible for $storageName", e)
            null
        }
    }

    fun getStorageInfo(): Map<String, Any> {
        val appFreeBytes = getAppFreeBytes()
        val appTotalBytes = getAppTotalBytes()
        val sdFreeBytes = getSdcardFreeBytes()
        val sdTotalBytes = getSdcardTotalBytes()
        val mb = 1024L * 1024L

        return mapOf(
            "free" to appFreeBytes / mb,
            "total" to appTotalBytes / mb,
            "sdcardFree" to sdFreeBytes / mb,
            "sdcardTotal" to sdTotalBytes / mb,
            "appFreeBytes" to appFreeBytes,
            "appTotalBytes" to appTotalBytes,
            "sdcardFreeBytes" to sdFreeBytes,
            "sdcardTotalBytes" to sdTotalBytes
        )
    }

    /**
     * Lists files in the given storage, returning relative paths.
     */
    fun listFiles(storageName: String): List<Map<String, Any>> {
        val results = mutableListOf<Map<String, Any>>()
        // 1) The app's own sandboxed files (always readable, writable).
        val root = storageRoot(storageName)
        if (root.isDirectory) {
            root.walkTopDown()
                .filter { it.isFile }
                .take(500)
                .forEach { file ->
                    results += mapOf<String, Any>(
                        "name" to file.name,
                        "path" to file.relativeTo(root).path.replace('\\', '/'),
                        "size" to file.length(),
                        "lastModified" to file.lastModified(),
                        "type" to guessMimeType(file.name),
                        "shared" to false
                    )
                }
        }
        // 2) The real shared device storage (read-only), when the media
        //    permission has been granted. This is what a file-manager app
        //    expects to see; without it the list looks empty / errors out.
        val shared = sharedRoot(storageName)
        if (shared != null) {
            runCatching {
                shared.walkTopDown()
                    .filter { it.isFile }
                    .take(500)
                    .forEach { file ->
                        results += mapOf<String, Any>(
                            "name" to file.name,
                            "path" to "shared/" + file.relativeTo(shared).path.replace('\\', '/'),
                            "size" to file.length(),
                            "lastModified" to file.lastModified(),
                            "type" to guessMimeType(file.name),
                            "shared" to true
                        )
                    }
            }.onFailure { Log.w(TAG, "Failed to enumerate shared storage", it) }
        }
        return results.take(1000)
    }

    /**
     * Saves a file to device storage. [data] is a Base64-encoded string
     * or raw text content. Returns the relative path of the saved file.
     */
    fun saveFile(storageName: String, path: String, data: String, isBase64: Boolean = false): String? {
        return try {
            val root = storageRoot(storageName)
            val safePath = path.removePrefix("/").replace("..", "")
            if (safePath.isBlank()) return null
            val file = File(root, safePath).canonicalFile
            // Path traversal guard
            if (!file.path.startsWith(root.canonicalPath + File.separator) && file != root) {
                Log.e(TAG, "Path traversal blocked: $path")
                return null
            }
            file.parentFile?.mkdirs()
            if (isBase64) {
                val bytes = android.util.Base64.decode(data, android.util.Base64.DEFAULT)
                file.writeBytes(bytes)
            } else {
                file.writeText(data)
            }
            Log.d(TAG, "Saved file: ${file.absolutePath} (${file.length()} bytes)")
            file.relativeTo(root).path.replace('\\', '/')
        } catch (e: Exception) {
            Log.e(TAG, "saveFile failed: $path", e)
            null
        }
    }

    /**
     * Reads a file and returns its Base64-encoded content and metadata.
     */
    fun readFile(storageName: String, path: String): Map<String, Any>? {
        return try {
            val safePath = path.removePrefix("/").replace("..", "")
            val file = resolveReadableFile(storageName, safePath) ?: return null
            if (!file.isFile) return null
            val bytes = file.readBytes()
            mapOf(
                "name" to file.name,
                "path" to safePath,
                "size" to bytes.size.toLong(),
                "type" to guessMimeType(file.name),
                "data" to android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            )
        } catch (e: Exception) {
            Log.e(TAG, "readFile failed: $path", e)
            null
        }
    }

    /**
     * Deletes a file from device storage. Returns true on success.
     */
    fun deleteFile(storageName: String, path: String): Boolean {
        return try {
            val root = storageRoot(storageName)
            val safePath = path.removePrefix("/").replace("..", "")
            val file = File(root, safePath).canonicalFile
            if (!file.path.startsWith(root.canonicalPath + File.separator) && file != root) return false
            file.delete().also { success ->
                if (success) Log.d(TAG, "Deleted: ${file.absolutePath}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "deleteFile failed: $path", e)
            false
        }
    }

    /**
     * Returns the File object for a file in device storage, for serving over HTTP.
     */
    fun getFileForServing(storageName: String, path: String): File? {
        val safePath = path.removePrefix("/").replace("..", "")
        val file = resolveReadableFile(storageName, safePath) ?: return null
        return if (file.isFile) file else null
    }

    /**
     * Resolves a request path to a real file for reading. Paths prefixed with
     * "shared/" are resolved against the public shared storage directory
     * (read-only, media-permission gated); all other paths resolve against the
     * app's sandboxed storage. Both branches guard against path traversal.
     */
    private fun resolveReadableFile(storageName: String, safePath: String): File? {
        if (safePath.startsWith("shared/")) {
            val shared = sharedRoot(storageName) ?: return null
            val rel = safePath.removePrefix("shared/")
            val file = File(shared, rel).canonicalFile
            if (!file.path.startsWith(shared.canonicalPath + File.separator) && file != shared) return null
            return file
        }
        val root = storageRoot(storageName)
        val file = File(root, safePath).canonicalFile
        if (!file.path.startsWith(root.canonicalPath + File.separator) && file != root) return null
        return file
    }

    private fun guessMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        "mp3" -> "audio/mpeg"
        "ogg", "oga" -> "audio/ogg"
        "wav" -> "audio/wav"
        "m4a", "aac" -> "audio/aac"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "3gp" -> "video/3gpp"
        "txt" -> "text/plain"
        "json" -> "application/json"
        "pdf" -> "application/pdf"
        "m3u" -> "audio/x-mpegurl"
        "m3u8" -> "application/vnd.apple.mpegurl"
        else -> "application/octet-stream"
    }

    private fun getAppFreeBytes(): Long {
        val stat = StatFs(Environment.getDataDirectory().path)
        return stat.availableBlocksLong * stat.blockSizeLong
    }

    private fun getAppTotalBytes(): Long {
        val stat = StatFs(Environment.getDataDirectory().path)
        return stat.blockCountLong * stat.blockSizeLong
    }

    private fun getSdcardFreeBytes(): Long {
        return try {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            stat.availableBlocksLong * stat.blockSizeLong
        } catch (e: Exception) {
            0L
        }
    }

    private fun getSdcardTotalBytes(): Long {
        return try {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            stat.blockCountLong * stat.blockSizeLong
        } catch (e: Exception) {
            0L
        }
    }
}
