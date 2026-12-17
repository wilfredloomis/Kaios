package com.kaios.runner.install

/**
 * Path and content rules applied to every archive entry before it is written to disk.
 * Kept free of Android dependencies so it can be exercised from plain JVM unit tests.
 */
internal object PackageSafety {
    private val nativeExtensions = setOf("so", "dex", "elf", "exe", "dll", "bin")

    fun normalizeZipEntry(rawPath: String): String {
        require(!rawPath.startsWith('/') && !rawPath.startsWith('\\')) { "Absolute paths are not allowed" }
        return normalize(rawPath)
    }

    fun normalizeManifestPath(rawPath: String): String = normalize(rawPath.removePrefix("/").removePrefix("./"))

    /**
     * A packaged web app is HTML/JS/CSS and assets. Anything that looks like a native
     * payload is refused rather than unpacked into the app's private directory.
     */
    fun rejectNativeBinary(path: String) {
        val extension = path.substringAfterLast('.', "").lowercase()
        require(extension !in nativeExtensions) { "Native executable files are not supported" }
    }

    private fun normalize(rawPath: String): String {
        val path = rawPath.replace('\\', '/')
        // A NUL byte in an archive entry truncates the name at the filesystem layer,
        // so a path that looked safe during validation can land somewhere else.
        require(path.isNotBlank() && path.none { it.code == 0 }) { "Invalid package path" }
        val parts = path.split('/')
        require(parts.none { it.isBlank() || it == "." || it == ".." }) { "Unsafe package path" }
        require(":" !in parts.first()) { "Absolute paths are not allowed" }
        return parts.joinToString("/")
    }
}
