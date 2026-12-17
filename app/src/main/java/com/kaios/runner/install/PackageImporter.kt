package com.kaios.runner.install

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.util.UUID

class PackageImporter(private val context: Context) {
    data class ImportResult(
        val success: Boolean,
        val appId: String? = null,
        val installPath: String? = null,
        val manifest: ParsedManifest? = null,
        val error: String? = null
    )

    fun importFromZip(uri: Uri): ImportResult {
        var appDir: File? = null
        return try {
            val validation = context.contentResolver.openInputStream(uri)?.use(PackageValidator::validateZip)
                ?: return ImportResult(false, error = "Cannot open file")
            if (!validation.isValid) {
                return ImportResult(false, error = validation.error ?: "Invalid package")
            }

            val appId = UUID.randomUUID().toString().take(8)
            appDir = File(context.filesDir, "apps/$appId").canonicalFile
            check(appDir.mkdirs() || appDir.isDirectory) { "Cannot create app directory" }

            // Outer and inner (application.zip) extraction share one budget so a wrapped
            // archive cannot expand past the limits an unwrapped one is held to.
            val budget = PackageArchive.ExtractionBudget()
            context.contentResolver.openInputStream(uri)?.use { input ->
                PackageArchive.extract(input, appDir, budget)
            } ?: return ImportResult(false, error = "Cannot reopen file")

            normalizePackageRoot(appDir, budget)

            // Re-read the manifest from the normalized root: for a wrapped package the
            // payload's own manifest wins over the wrapper manifest seen during validation.
            val manifestFile = PackageArchive.findManifest(appDir)
                ?: throw IllegalArgumentException("No manifest.webapp or manifest.json found")
            val manifest = ManifestParser.parse(manifestFile.readText(Charsets.UTF_8), "kaios-app-$appId")
            val launchFile = File(appDir, manifest.launchPath).canonicalFile
            if (!launchFile.path.startsWith(appDir.path + File.separator) || !launchFile.isFile) {
                throw IllegalArgumentException("Launch file not found: ${manifest.launchPath}")
            }

            ImportResult(true, appId, appDir.absolutePath, manifest)
        } catch (e: Exception) {
            appDir?.deleteRecursively()
            Log.e(TAG, "Import failed", e)
            ImportResult(false, error = e.message ?: "Unknown import error")
        }
    }

    /**
     * Lifts the application out of an enclosing folder and/or a nested `application.zip`
     * so the package root is always the directory that contains the manifest and
     * `launch_path`. Only one wrapper level is unpacked.
     */
    private fun normalizePackageRoot(appDir: File, budget: PackageArchive.ExtractionBudget) {
        PackageArchive.flattenSingleTopLevelDirectory(appDir)
        if (PackageArchive.normalizeWrappedApplication(appDir, budget)) {
            Log.d(TAG, "Unpacked wrapped application.zip payload")
        }
    }

    fun deleteApp(appId: String) {
        File(context.filesDir, "apps/$appId").deleteRecursively()
    }

    companion object {
        private const val TAG = "PackageImporter"

        fun resolveIconPath(installPath: String, icons: Map<String, String>): String? {
            val root = File(installPath).canonicalFile
            return icons.entries
                .sortedByDescending { it.key.toIntOrNull() ?: 0 }
                .asSequence()
                .mapNotNull { (_, relativePath) ->
                    if (relativePath.startsWith("data:") || relativePath.contains("://")) {
                        return@mapNotNull null
                    }
                    runCatching { File(root, relativePath.removePrefix("/")).canonicalFile }.getOrNull()
                }
                .firstOrNull { icon ->
                    icon.path.startsWith(root.path + File.separator) && icon.isFile
                }
                ?.absolutePath
        }

        fun findInstalledIcon(installPath: String): String? {
            val root = File(installPath).canonicalFile
            val manifestFile = listOf("manifest.webapp", "manifest.json")
                .map { File(root, it) }
                .firstOrNull { it.isFile }
                ?: return null
            return runCatching {
                val manifest = ManifestParser.parse(manifestFile.readText(), "installed-app")
                resolveIconPath(installPath, manifest.icons)
            }.getOrNull()
        }
    }
}
