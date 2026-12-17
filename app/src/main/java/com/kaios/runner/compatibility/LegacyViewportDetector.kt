package com.kaios.runner.compatibility

import java.io.File

/**
 * Detects the intended fixed CSS viewport of older KaiOS/Firefox OS applications.
 *
 * KaiOS 2.x apps are authored against a fixed screen — usually 240 x 320 portrait, but
 * games and video players are frequently 320 x 240 landscape. The compatibility profile
 * alone cannot tell the two apart, so a package that is really landscape gets laid out
 * into a portrait facade and renders cropped or letterboxed. This scans the installed
 * package for the dimensions it actually draws at and reports them, so the shim's viewport
 * meta and `window.screen` facade match the app's own assumptions.
 */
object LegacyViewportDetector {
    data class Spec(
        val width: Int,
        val height: Int,
        val source: String,
    ) {
        val isLandscape: Boolean get() = width > height
    }

    fun detect(root: File, manifestOrientation: String?): Spec {
        val orientation = manifestOrientation.orEmpty().lowercase()
        if ("landscape" in orientation) return LANDSCAPE.copy(source = "manifest-orientation")
        if ("portrait" in orientation) return PORTRAIT.copy(source = "manifest-orientation")

        var inspectedFiles = 0
        var bestLandscapeScore = 0
        var bestPortraitScore = 0
        root.walkTopDown().forEach { file ->
            if (!file.isFile || inspectedFiles >= MAX_SCAN_FILES) return@forEach
            if (file.extension.lowercase() !in SCAN_EXTENSIONS || file.length() > MAX_SCAN_FILE_BYTES) return@forEach
            inspectedFiles++
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach

            CANVAS_TAG_REGEX.findAll(text).forEach { match ->
                val attributes = match.groupValues[1]
                val width = WIDTH_ATTRIBUTE_REGEX.find(attributes)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val height = HEIGHT_ATTRIBUTE_REGEX.find(attributes)?.groupValues?.getOrNull(1)?.toIntOrNull()
                scoreDimensions(width, height, strong = true)?.let { (landscape, score) ->
                    if (landscape) bestLandscapeScore = maxOf(bestLandscapeScore, score)
                    else bestPortraitScore = maxOf(bestPortraitScore, score)
                }
            }

            DIMENSION_PAIR_REGEXES.forEach { regex ->
                regex.findAll(text).forEach { match ->
                    val width = match.groupValues.getOrNull(1)?.toIntOrNull()
                    val height = match.groupValues.getOrNull(2)?.toIntOrNull()
                    scoreDimensions(width, height, strong = false)?.let { (landscape, score) ->
                        if (landscape) bestLandscapeScore = maxOf(bestLandscapeScore, score)
                        else bestPortraitScore = maxOf(bestPortraitScore, score)
                    }
                }
            }

            if (LANDSCAPE_HINT_REGEX.containsMatchIn(text)) bestLandscapeScore = maxOf(bestLandscapeScore, 4)
            if (PORTRAIT_HINT_REGEX.containsMatchIn(text)) bestPortraitScore = maxOf(bestPortraitScore, 4)
        }

        return if (bestLandscapeScore > bestPortraitScore && bestLandscapeScore >= 3) {
            LANDSCAPE.copy(source = "canvas-content")
        } else {
            PORTRAIT.copy(source = if (bestPortraitScore >= 3) "canvas-content" else "default")
        }
    }

    /**
     * Reads an explicit `kai_runtime` size override out of a package manifest. Returns null
     * when the manifest carries no usable width/height pair — including for `adaptive`,
     * which asks for no fixed viewport at all. Callers should use [resolve] rather than
     * this directly, so `adaptive` is not mistaken for "nothing declared".
     */
    fun fromManifestOverride(rawManifestJson: String): Spec? {
        val options = kaiRuntimeOptions(rawManifestJson) ?: return null
        if (options.optString("viewport_profile") == ADAPTIVE) return null
        val width = options.optInt("viewport_width", 0).takeIf { it in MIN_DIMENSION..MAX_DIMENSION }
        val height = options.optInt("viewport_height", 0).takeIf { it in MIN_DIMENSION..MAX_DIMENSION }
        if (width == null || height == null) return null
        return Spec(width, height, "manifest-override")
    }

    /** True when the package asks for the real screen instead of a fixed KaiOS facade. */
    fun declaresAdaptive(rawManifestJson: String): Boolean =
        kaiRuntimeOptions(rawManifestJson)?.optString("viewport_profile") == ADAPTIVE

    /**
     * Decides the viewport for a package. Returns null when no fixed facade should be
     * applied, meaning the app gets the real GeckoView dimensions.
     *
     * Order: an explicit width/height wins; `adaptive` opts out entirely; a package holding
     * the `browser` permission is a browser or web client and is treated as adaptive, since
     * pinning one to 240 CSS pixels renders every site it loads at roughly quarter width;
     * otherwise the package is scanned for the fixed canvas it was authored against.
     */
    fun resolve(
        root: File,
        manifestOrientation: String?,
        rawManifestJson: String,
        permissions: List<String> = emptyList(),
    ): Spec? {
        fromManifestOverride(rawManifestJson)?.let { return it }
        if (declaresAdaptive(rawManifestJson)) return null
        val options = kaiRuntimeOptions(rawManifestJson)
        // An explicit "legacy" request still means detection, not adaptive.
        if (options?.optString("viewport_profile") != LEGACY && BROWSER_PERMISSION in permissions) {
            return null
        }
        return detect(root, manifestOrientation)
    }

    private fun kaiRuntimeOptions(rawManifestJson: String): org.json.JSONObject? =
        runCatching { org.json.JSONObject(rawManifestJson).optJSONObject("kai_runtime") }.getOrNull()

    private fun scoreDimensions(width: Int?, height: Int?, strong: Boolean): Pair<Boolean, Int>? {
        if (width == null || height == null || width < 120 || height < 120) return null
        if (width > MAX_DIMENSION || height > MAX_DIMENSION) return null
        val ratio = width.toFloat() / height.toFloat()
        val score = if (strong) 5 else 3
        return when {
            ratio >= 1.15f -> true to score
            ratio <= 0.87f -> false to score
            else -> null
        }
    }

    private val PORTRAIT = Spec(240, 320, "default")
    private val LANDSCAPE = Spec(320, 240, "default")
    private const val ADAPTIVE = "adaptive"
    private const val LEGACY = "legacy"
    private const val BROWSER_PERMISSION = "browser"
    private const val MIN_DIMENSION = 120
    private const val MAX_DIMENSION = 2048
    private const val MAX_SCAN_FILES = 160
    private const val MAX_SCAN_FILE_BYTES = 3L * 1024 * 1024
    private val SCAN_EXTENSIONS = setOf("html", "htm", "js", "mjs", "css")
    private val CANVAS_TAG_REGEX = Regex("<canvas\\b([^>]*)>", RegexOption.IGNORE_CASE)
    private val WIDTH_ATTRIBUTE_REGEX = Regex("\\bwidth\\s*=\\s*[\\\"']?(\\d{2,4})", RegexOption.IGNORE_CASE)
    private val HEIGHT_ATTRIBUTE_REGEX = Regex("\\bheight\\s*=\\s*[\\\"']?(\\d{2,4})", RegexOption.IGNORE_CASE)
    private val DIMENSION_PAIR_REGEXES = listOf(
        Regex("""(?:canvas|renderer|surface|game)[\w$]*\.width\s*=\s*(\d{2,4})[\s\S]{0,180}?(?:canvas|renderer|surface|game)?[\w$]*\.height\s*=\s*(\d{2,4})""", RegexOption.IGNORE_CASE),
        Regex("""(?:canvas|renderer|surface|game)[\w$]*\.setAttribute\s*\(\s*["']width["']\s*,\s*(\d{2,4})[\s\S]{0,220}?setAttribute\s*\(\s*["']height["']\s*,\s*(\d{2,4})""", RegexOption.IGNORE_CASE),
        Regex("""(?:canvas|#game|\.game|#screen|\.screen|renderer)[^{]{0,80}\{[^}]{0,180}?\bwidth\s*:\s*(\d{2,4})(?:px)?[^}]{0,120}?\bheight\s*:\s*(\d{2,4})(?:px)?""", RegexOption.IGNORE_CASE),
    )
    private val LANDSCAPE_HINT_REGEX = Regex("(?:landscape-primary|landscape-secondary|orientation\\s*[:=]\\s*[\\\"']?landscape|320\\s*[x×]\\s*240)", RegexOption.IGNORE_CASE)
    private val PORTRAIT_HINT_REGEX = Regex("(?:portrait-primary|portrait-secondary|orientation\\s*[:=]\\s*[\\\"']?portrait|240\\s*[x×]\\s*320)", RegexOption.IGNORE_CASE)
}
