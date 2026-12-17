package com.kaios.runner.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * Installs every packaged app in `sample-apps/` the way the runtime does — validate,
 * extract, normalize, then resolve `launch_path` — so a broken sample is caught here
 * rather than as a blank screen on a device.
 */
class SampleAppPackageTest {

    private val sampleApps: File? by lazy {
        // Gradle runs unit tests with the module directory as the working directory,
        // but a direct JVM run may start from the repository root.
        listOf("../sample-apps", "sample-apps")
            .map { File(it).absoluteFile }
            .firstOrNull { it.isDirectory }
    }

    @Test fun everySampleZipInstallsAndResolvesItsLaunchPath() {
        val root = sampleApps
        assumeTrue("sample-apps directory not found", root != null)
        val archives = root!!.listFiles { file -> file.isFile && file.extension == "zip" }
            .orEmpty()
            .sortedBy { it.name }
        assertTrue("expected sample app archives", archives.isNotEmpty())

        archives.forEach { archive ->
            val validation = archive.inputStream().use(PackageValidator::validateZip)
            assertTrue("${archive.name}: ${validation.error}", validation.isValid)

            val target = createTempDirectory("sample-install-").toFile()
            try {
                val budget = PackageArchive.ExtractionBudget()
                archive.inputStream().use { PackageArchive.extract(it, target, budget) }
                PackageArchive.flattenSingleTopLevelDirectory(target)
                PackageArchive.normalizeWrappedApplication(target, budget)

                val manifestFile = PackageArchive.findManifest(target)
                assertNotNull("${archive.name}: no manifest after normalization", manifestFile)

                val manifest = ManifestParser.parse(manifestFile!!.readText(), archive.name)
                assertTrue("${archive.name}: empty app name", manifest.name.isNotBlank())

                val launchFile = File(target, manifest.launchPath).canonicalFile
                assertTrue(
                    "${archive.name}: launch_path '${manifest.launchPath}' escapes the package",
                    launchFile.path.startsWith(target.canonicalFile.path + File.separator)
                )
                assertTrue(
                    "${archive.name}: launch_path '${manifest.launchPath}' does not exist",
                    launchFile.isFile
                )
            } finally {
                target.deleteRecursively()
            }
        }
    }

    /** The two browsers ship as reference apps, so their packaging is asserted directly. */
    @Test fun browserSamplesDeclareWhatTheyNeed() {
        val root = sampleApps
        assumeTrue("sample-apps directory not found", root != null)

        listOf(
            "mini-browser" to "Mini Browser",
            "turbo-browser" to "Turbo Browser",
            "opera-browser" to "Opera Browser",
        )
            .forEach { (dir, expectedName) ->
                val manifestFile = File(root, "$dir/manifest.webapp")
                assumeTrue("$dir not present", manifestFile.isFile)

                val manifest = ManifestParser.parse(manifestFile.readText(), dir)
                assertEquals(expectedName, manifest.name)
                // Both fetch cross-origin pages through the loopback proxy and render them
                // in a frame, so these two permissions are load-bearing.
                assertTrue("$dir must declare browser", "browser" in manifest.permissions)
                assertTrue("$dir must declare systemXHR", "systemXHR" in manifest.permissions)

                // A browser pinned to a 240 CSS pixel viewport renders every site it loads
                // at roughly quarter width, so it has to resolve to no fixed facade.
                assertEquals(
                    "$dir should opt out of the legacy fixed viewport",
                    null,
                    com.kaios.runner.compatibility.LegacyViewportDetector.resolve(
                        File(root, dir),
                        manifest.orientation,
                        manifest.rawJson,
                        manifest.permissions
                    )
                )

                val icon = PackageImporter.resolveIconPath(
                    File(root, dir).absolutePath,
                    manifest.icons
                )
                assertNotNull("$dir: manifest icons do not resolve to a file", icon)
            }
    }

    /** The camera ships as a reference app too; assert the parts the seeder relies on. */
    @Test fun cameraSampleDeclaresWhatItNeeds() {
        val root = sampleApps
        assumeTrue("sample-apps directory not found", root != null)

        val manifestFile = File(root, "kam/manifest.webmanifest")
        assumeTrue("kam not present", manifestFile.isFile)

        val manifest = ManifestParser.parse(manifestFile.readText(), "kam")
        assertEquals("LensKai", manifest.name)
        // Capture is the whole point, so these two must be declared for the runtime to
        // grant them and let getUserMedia through.
        assertTrue("kam must declare camera", "camera" in manifest.permissions)
        assertTrue("kam must declare audio-capture", "audio-capture" in manifest.permissions)

        // A camera is a fixed device app, not a web client: it must resolve to a KaiOS
        // facade (non-null viewport) so it renders at the intended size and keeps the
        // KaiOS identity rather than being treated as a browser.
        assertNotNull(
            "kam should resolve to a fixed KaiOS viewport",
            com.kaios.runner.compatibility.LegacyViewportDetector.resolve(
                File(root, "kam"),
                manifest.orientation,
                manifest.rawJson,
                manifest.permissions
            )
        )

        val icon = PackageImporter.resolveIconPath(File(root, "kam").absolutePath, manifest.icons)
        assertNotNull("kam: manifest icons do not resolve to a file", icon)
    }
}
