package com.kaios.runner.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

class PackageArchiveTest {
    @Test fun unwrapsApplicationZipAndPrefersInnerManifest() {
        withTempRoot { root ->
            File(root, "manifest.webapp").writeText("""{"name":"Outer","launch_path":"/index.html"}""")
            File(root, "metadata.json").writeText("{}")
            File(root, "update.webapp").writeText("{}")
            writeZip(File(root, "application.zip"), mapOf(
                "manifest.webapp" to """{"name":"Inner","launch_path":"/index.html"}""".toByteArray(),
                "index.html" to "<html>ok</html>".toByteArray(),
                "assets/icon.png" to byteArrayOf(1, 2, 3),
            ))

            val normalized = PackageArchive.normalizeWrappedApplication(root, PackageArchive.ExtractionBudget())

            assertTrue(normalized)
            assertTrue(File(root, "index.html").isFile)
            assertTrue(File(root, "assets/icon.png").isFile)
            assertFalse(File(root, "application.zip").exists())
            assertFalse(File(root, "metadata.json").exists())
            assertFalse(File(root, "update.webapp").exists())
            assertTrue(File(root, "manifest.webapp").readText().contains("\"name\":\"Inner\""))
        }
    }

    @Test fun usesOuterManifestWhenPayloadHasNone() {
        withTempRoot { root ->
            File(root, "manifest.webapp").writeText("""{"name":"Outer","launch_path":"/index.html"}""")
            writeZip(File(root, "application.zip"), mapOf(
                "index.html" to "<html>fallback</html>".toByteArray(),
            ))

            PackageArchive.normalizeWrappedApplication(root, PackageArchive.ExtractionBudget())

            assertTrue(File(root, "manifest.webapp").isFile)
            assertTrue(File(root, "index.html").isFile)
            assertTrue(File(root, "manifest.webapp").readText().contains("\"name\":\"Outer\""))
        }
    }

    @Test fun leavesOrdinaryPackageUntouched() {
        withTempRoot { root ->
            File(root, "manifest.webapp").writeText("""{"name":"Plain","launch_path":"/index.html"}""")
            File(root, "index.html").writeText("<html>plain</html>")

            val normalized = PackageArchive.normalizeWrappedApplication(root, PackageArchive.ExtractionBudget())

            assertFalse(normalized)
            assertTrue(File(root, "index.html").isFile)
        }
    }

    @Test fun flattensSingleEnclosingDirectory() {
        withTempRoot { root ->
            val nested = File(root, "my-app").apply { mkdirs() }
            File(nested, "manifest.webapp").writeText("""{"name":"Nested","launch_path":"/index.html"}""")
            File(nested, "index.html").writeText("<html>nested</html>")

            PackageArchive.flattenSingleTopLevelDirectory(root)

            assertTrue(File(root, "manifest.webapp").isFile)
            assertTrue(File(root, "index.html").isFile)
            assertFalse(File(root, "my-app").exists())
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTraversalInsideApplicationZip() {
        withTempRoot { root ->
            File(root, "manifest.webapp").writeText("""{"name":"Unsafe","launch_path":"/index.html"}""")
            writeZip(File(root, "application.zip"), mapOf(
                "../escape.html" to "bad".toByteArray(),
            ))
            PackageArchive.normalizeWrappedApplication(root, PackageArchive.ExtractionBudget())
        }
    }

    /**
     * Wrapping must not reset the limits: the entries consumed by the outer archive are
     * still charged against the budget when the nested payload is unpacked.
     */
    @Test fun innerExtractionSharesTheOuterBudget() {
        withTempRoot { root ->
            File(root, "manifest.webapp").writeText("""{"name":"Budget","launch_path":"/index.html"}""")
            writeZip(File(root, "application.zip"), mapOf(
                "index.html" to "<html>ok</html>".toByteArray(),
                "a.js" to "1".toByteArray(),
            ))

            val budget = PackageArchive.ExtractionBudget(entries = 7, totalBytes = 1024L)
            PackageArchive.normalizeWrappedApplication(root, budget)

            assertEquals(9, budget.entries)
            assertTrue(budget.totalBytes > 1024L)
        }
    }

    private fun withTempRoot(block: (File) -> Unit) {
        val root = createTempDirectory("kai-wrapper-").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun writeZip(target: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }
}
