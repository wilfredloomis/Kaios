package com.kaios.runner.install

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Safe ZIP extraction and package-root normalization shared by the Android installer
 * and JVM tests. Supports both ordinary KaiOS app ZIPs and the Firefox OS/KaiOS export
 * layout whose payload is stored in a nested `application.zip`.
 *
 * Outer and inner extraction share a single [ExtractionBudget], so wrapping an archive
 * cannot be used to slip past the file-count or extracted-size limits.
 */
internal object PackageArchive {
    const val MANIFEST_NAME = "manifest.webapp"
    const val APPLICATION_ARCHIVE_NAME = "application.zip"
    const val MAX_ENTRIES = 10_000
    const val MAX_EXTRACTED_BYTES = 250L * 1024 * 1024
    const val MAX_SINGLE_FILE_BYTES = 100L * 1024 * 1024

    val manifestCandidates = listOf(MANIFEST_NAME, "manifest.webmanifest", "manifest.json")

    data class ExtractionBudget(
        var entries: Int = 0,
        var totalBytes: Long = 0L,
        /** Count of extracted files whose name is not a manifest candidate. */
        var nonManifestFiles: Int = 0,
    )

    fun extract(input: InputStream, destination: File, budget: ExtractionBudget) {
        ZipInputStream(input.buffered()).use { zip -> extract(zip, destination, budget) }
    }

    /**
     * Many exported archives wrap everything in one enclosing folder. Lift its contents to
     * the package root so `launch_path` resolves, but only when that folder actually looks
     * like the application.
     */
    fun flattenSingleTopLevelDirectory(root: File) {
        if (findManifest(root) != null || findApplicationArchive(root) != null) return
        val children = root.listFiles().orEmpty().filterNot { it.name.startsWith("__MACOSX") }
        if (children.size != 1 || !children.single().isDirectory) return
        val nested = children.single()
        if (findManifest(nested) == null && findApplicationArchive(nested) == null) return
        moveChildren(nested, root)
        check(nested.delete() || !nested.exists()) { "Could not remove normalized package directory" }
    }

    /**
     * Normalizes an exported packaged-app layout:
     *
     * ```
     * application.zip
     * manifest.webapp
     * metadata.json
     * update.webapp
     * ```
     *
     * The runnable application payload replaces the wrapper files. A manifest inside
     * `application.zip` is preferred; the outer manifest is copied only when the payload
     * does not contain one. Returns true when a wrapper was unpacked.
     */
    fun normalizeWrappedApplication(root: File, budget: ExtractionBudget): Boolean {
        val applicationArchive = findApplicationArchive(root) ?: return false
        val outerManifest = findManifest(root)
        val outerManifestText = outerManifest?.readText(Charsets.UTF_8)
        val unpacked = File(root, TEMP_APPLICATION_DIRECTORY)
        require(!unpacked.exists()) { "Temporary package path already exists" }
        check(unpacked.mkdir()) { "Could not create application payload directory" }

        try {
            // Capture the budget count before inner extraction so we can verify
            // application.zip contains real app files without a second directory walk.
            val nonManifestBefore = budget.nonManifestFiles
            applicationArchive.inputStream().use { input -> extract(input, unpacked, budget) }
            flattenSingleTopLevelDirectory(unpacked)

            if (findManifest(unpacked) == null) {
                require(!outerManifestText.isNullOrBlank()) {
                    "application.zip does not contain a supported manifest and no outer manifest is available"
                }
                File(unpacked, outerManifest?.name ?: MANIFEST_NAME).writeText(outerManifestText, Charsets.UTF_8)
            }
            require(findManifest(unpacked) != null) {
                "application.zip does not contain manifest.webapp, manifest.webmanifest, or manifest.json"
            }
            require(budget.nonManifestFiles > nonManifestBefore) {
                "application.zip does not contain application files"
            }

            root.listFiles().orEmpty()
                .filterNot { it.canonicalFile == unpacked.canonicalFile }
                .forEach { item ->
                    check(item.deleteRecursively() || !item.exists()) {
                        "Could not remove package wrapper file: ${item.name}"
                    }
                }
            moveChildren(unpacked, root)
            check(unpacked.delete() || !unpacked.exists()) { "Could not finalize application payload" }
            return true
        } catch (error: Throwable) {
            unpacked.deleteRecursively()
            throw error
        }
    }

    fun findManifest(root: File): File? = manifestCandidates.asSequence()
        .map { File(root, it) }
        .firstOrNull(File::isFile)

    fun findApplicationArchive(root: File): File? = root.listFiles().orEmpty()
        .firstOrNull { it.isFile && it.name.equals(APPLICATION_ARCHIVE_NAME, ignoreCase = true) }

    private fun extract(zip: ZipInputStream, destination: File, budget: ExtractionBudget) {
        val root = destination.canonicalFile
        var entry = zip.nextEntry
        while (entry != null) {
            budget.entries++
            require(budget.entries <= MAX_ENTRIES) { "Package contains too many files" }
            val trimmedName = entry.name.trimEnd('/')
            if (trimmedName.isNotBlank()) {
                val relative = PackageSafety.normalizeZipEntry(trimmedName)
                PackageSafety.rejectNativeBinary(relative)
                val output = File(root, relative).canonicalFile
                require(output.path.startsWith(root.path + File.separator)) { "Unsafe ZIP path" }
                if (entry.isDirectory) {
                    require(output.mkdirs() || output.isDirectory) { "Could not create directory" }
                } else {
                    val parent = requireNotNull(output.parentFile)
                    require(parent.mkdirs() || parent.isDirectory) { "Could not create directory" }
                    var entryBytes = 0L
                    FileOutputStream(output).use { stream ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            entryBytes += count
                            budget.totalBytes += count
                            require(entryBytes <= MAX_SINGLE_FILE_BYTES) { "A package file exceeds 100 MB" }
                            require(budget.totalBytes <= MAX_EXTRACTED_BYTES) { "Package exceeds 250 MB" }
                            stream.write(buffer, 0, count)
                        }
                    }
                    // Track non-manifest files so callers can verify app content
                    // without a second directory walk.
                    if (output.name !in manifestCandidates) budget.nonManifestFiles++
                }
            }
            zip.closeEntry()
            entry = zip.nextEntry
        }
    }

    private fun moveChildren(source: File, destination: File) {
        source.listFiles().orEmpty().forEach { child ->
            val target = File(destination, child.name)
            require(!target.exists()) { "Package contains conflicting root entry: ${child.name}" }
            check(child.renameTo(target)) { "Could not normalize package root" }
        }
    }

    private const val TEMP_APPLICATION_DIRECTORY = ".kai-application-payload"
}
