package com.kaios.runner.install

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

data class ValidationResult(
    val isValid: Boolean,
    val error: String? = null,
    val manifestContent: String? = null,
    val manifestFileName: String? = null,
    val rootPrefix: String = ""
)

object PackageValidator {
    private const val TAG = "PackageValidator"
    const val MAX_ENTRY_BYTES = 50L * 1024 * 1024
    const val MAX_EXTRACTED_BYTES = 200L * 1024 * 1024
    const val MAX_FILE_COUNT = 5000

    fun validateZip(inputStream: InputStream): ValidationResult {
        var totalBytes = 0L
        var fileCount = 0
        var manifestContent: String? = null
        var manifestFileName: String? = null
        // A Firefox OS/KaiOS export wraps the real app in application.zip; its manifest is
        // only visible after the nested archive is unpacked at install time.
        var hasApplicationArchive = false

        return try {
            ZipInputStream(inputStream.buffered()).use { zis ->
                var entry = zis.nextEntry
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (entry != null) {
                    if (!entry.isDirectory) {
                        fileCount++
                        if (fileCount > MAX_FILE_COUNT) {
                            return ValidationResult(false, "Too many files in archive")
                        }
                        if (!isPathSafe(entry.name)) {
                            return ValidationResult(false, "Unsafe path: ${entry.name}")
                        }

                        var entryBytes = 0L
                        val entryName = entry.name
                        val baseName = entryName.substringAfterLast('/')
                        if (baseName.equals(PackageArchive.APPLICATION_ARCHIVE_NAME, ignoreCase = true)) {
                            hasApplicationArchive = true
                        }
                        val isManifest = ManifestParser.isManifestFile(baseName) && manifestContent == null
                        val manifestBuffer = if (isManifest) ByteArrayOutputStream() else null
                        while (true) {
                            val read = zis.read(buffer)
                            if (read < 0) break
                            entryBytes += read
                            totalBytes += read
                            if (entryBytes > MAX_ENTRY_BYTES) {
                                return ValidationResult(false, "File too large: ${entry.name}")
                            }
                            if (totalBytes > MAX_EXTRACTED_BYTES) {
                                return ValidationResult(false, "Archive expands beyond allowed size")
                            }
                            manifestBuffer?.write(buffer, 0, read)
                        }
                        if (manifestBuffer != null) {
                            manifestContent = manifestBuffer.toString(Charsets.UTF_8.name())
                            manifestFileName = entryName
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            if (manifestContent == null) {
                if (hasApplicationArchive) {
                    // Defer to install-time normalization, which reads the payload manifest.
                    ValidationResult(true)
                } else {
                    ValidationResult(false, "No manifest.webapp or manifest.json found")
                }
            } else {
                runCatching { ManifestParser.parse(manifestContent!!, "validation") }
                    .fold(
                        onSuccess = {
                            val prefix = if (manifestFileName != null && manifestFileName!!.contains('/')) {
                                manifestFileName!!.substringBeforeLast('/') + "/"
                            } else ""
                            ValidationResult(true, manifestContent = manifestContent, manifestFileName = manifestFileName, rootPrefix = prefix)
                        },
                        onFailure = { ValidationResult(false, "Invalid manifest: ${it.message}") }
                    )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Validation failed", e)
            ValidationResult(false, e.message ?: "Unknown validation error")
        }
    }

    fun validateFolder(folder: File): ValidationResult {
        if (!folder.isDirectory) return ValidationResult(false, "Folder does not exist")
        val files = folder.walkTopDown().take(MAX_FILE_COUNT + 1).toList()
        if (files.size > MAX_FILE_COUNT) return ValidationResult(false, "Too many files in folder")
        val manifest = files.firstOrNull { it.isFile && ManifestParser.isManifestFile(it.name.lowercase()) }
            ?: return ValidationResult(false, "No manifest.webapp or manifest.json found in folder")
        val content = runCatching { manifest.readText() }
            .getOrElse { return ValidationResult(false, "Cannot read manifest: ${it.message}") }
        return runCatching { ManifestParser.parse(content, "validation") }
            .fold(
                onSuccess = { ValidationResult(true, manifestContent = content, manifestFileName = manifest.relativeTo(folder).path) },
                onFailure = { ValidationResult(false, "Invalid manifest: ${it.message}") }
            )
    }

    private fun isPathSafe(path: String): Boolean {
        if (path.isBlank() || path.startsWith('/') || path.startsWith('\\')) return false
        if (Regex("^[A-Za-z]:").containsMatchIn(path)) return false
        return path.replace('\\', '/').split('/').none { it == ".." }
    }
}
