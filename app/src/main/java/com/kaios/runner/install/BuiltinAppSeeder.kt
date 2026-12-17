package com.kaios.runner.install

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.Log
import com.kaios.runner.compatibility.CompatibilityProfiles
import com.kaios.runner.compatibility.LegacyViewportDetector
import com.kaios.runner.compatibility.UserAgentMode
import com.kaios.runner.data.AppDatabase
import com.kaios.runner.data.InstalledApp
import java.io.File
import java.io.FileOutputStream

/**
 * Seeds the built-in apps from assets into the app's private storage and Room
 * database on first launch. Two kinds are seeded:
 *
 *  - Glyph builtins (Calendar, Notes, Alarm, Calculator): small local utilities
 *    whose icon is drawn natively — a rounded-square with a two-stop diagonal
 *    gradient and a simple white/tinted glyph, mirroring their SVG icons.
 *  - Packaged builtins (Opera Browser, Kai YouTube, LensKai camera): complete
 *    packages seeded through the same manifest-derived logic a user import uses
 *    (profile, trust, granted permissions, fixed viewport, User-Agent), so a
     *    pre-installed app behaves exactly like one the user side-loaded. A packaged
 *    builtin keeps its own shipped icon unless a glyph is supplied (the browser
 *    draws a native globe to match the built-in set), and follows the global
 *    browser identity — so the web clients browse with KaiOS by default and sites
 *    serve their lightweight, smooth feature-phone build.
 *
 * Safe to call repeatedly — uses the origin field as an idempotency key so
 * apps are only inserted once. If the user deletes a built-in app it will be
 * re-seeded on the next launch (intentional for system apps).
 */
object BuiltinAppSeeder {

    private const val TAG = "BuiltinAppSeeder"
    private const val DARK = 0xE60D0D10.toInt()   // 90% opaque near-black icon panel

    /** Glyph drawn on the generated icon. */
    private enum class Glyph { CALENDAR, NOTES, ALARM, CALCULATOR, GLOBE }

    private data class BuiltinDef(
        val assetDir: String,      // path inside assets/builtin/
        val origin: String,        // unique origin used as idempotency key
        val gradientTop: Int,      // top-left gradient colour
        val gradientBottom: Int,   // bottom-right gradient colour
        val glyph: Glyph
    )

    private val BUILTINS = listOf(
        BuiltinDef(
            "calendar", "builtin://calendar",
            Color.parseColor("#2FE0D6"), Color.parseColor("#00B0A6"), Glyph.CALENDAR
        ),
        BuiltinDef(
            "notes", "builtin://notes",
            Color.parseColor("#8A6BFF"), Color.parseColor("#5A3EE0"), Glyph.NOTES
        ),
        BuiltinDef(
            "alarm", "builtin://alarm",
            Color.parseColor("#FF6A8A"), Color.parseColor("#FF3D63"), Glyph.ALARM
        ),
        BuiltinDef(
            "calculator", "builtin://calculator",
            Color.parseColor("#FF922E"), Color.parseColor("#FF5A1A"), Glyph.CALCULATOR
        )
    )

    /**
     * A complete package pre-installed as a system app. Seeded through the same
     * manifest-derived path a user import uses, so a bundled app is indistinguishable
     * from a side-loaded one.
     *
     * By default it keeps the package's own shipped icon; supplying [glyph] with a
     * gradient instead draws a branded icon natively (used for the browser, so it matches
     * the built-in set rather than shipping a third-party logo). All packaged builtins
     * follow the global browser identity, so the web clients browse with the KaiOS
     * identity by default — sites serve their lightweight feature-phone build, which is
     * the smooth experience the user wants.
     */
    private data class PackagedBuiltinDef(
        val assetDir: String,   // path inside assets/builtin/
        val origin: String,     // unique origin used as idempotency key
        val gradientTop: Int? = null,
        val gradientBottom: Int? = null,
        val glyph: Glyph? = null,
    )

    private val PACKAGED_BUILTINS = listOf(
        PackagedBuiltinDef(
            "opera-browser", "builtin://opera-browser",
            gradientTop = Color.parseColor("#4AA3FF"),
            gradientBottom = Color.parseColor("#1E63E9"),
            glyph = Glyph.GLOBE,
        ),
        PackagedBuiltinDef("kai-youtube", "builtin://kai-youtube"),
        PackagedBuiltinDef("lenskai", "builtin://lenskai"),
    )

    suspend fun seed(context: Context, db: AppDatabase) {
        val dao = db.appDao()
        for (def in BUILTINS) {
            try {
                if (dao.getAppByOrigin(def.origin) != null) continue  // idempotent
                seedGlyphBuiltin(context, dao, def)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to seed ${def.assetDir}", e)
            }
        }
        for (def in PACKAGED_BUILTINS) {
            try {
                if (dao.getAppByOrigin(def.origin) != null) continue  // idempotent
                seedPackagedBuiltin(context, dao, def)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to seed ${def.assetDir}", e)
            }
        }
    }

    private suspend fun seedGlyphBuiltin(
        context: Context,
        dao: com.kaios.runner.data.AppDao,
        def: BuiltinDef,
    ) {
        val appId = "builtin_${def.assetDir}"
        val appDir = File(context.filesDir, "apps/$appId").canonicalFile
        appDir.mkdirs()

        // Copy all files from assets/builtin/<dir>/ into appDir
        copyAssetDir(context, "builtin/${def.assetDir}", appDir)

        // Generate a branded icon PNG (overrides any shipped raster)
        val iconFile = File(appDir, "icon.png")
        generateIcon(def.gradientTop, def.gradientBottom, def.glyph, iconFile)

        // Parse manifest
        val manifestFile = File(appDir, "manifest.webapp")
        if (!manifestFile.isFile) {
            Log.e(TAG, "Missing manifest for ${def.assetDir}")
            return
        }
        val manifest = ManifestParser.parse(manifestFile.readText(), def.origin)
        val viewport = LegacyViewportDetector
            .resolve(appDir, manifest.orientation, manifest.rawJson, manifest.permissions)

        val declaredAgent = UserAgentMode.fromManifest(manifest.rawJson)
        val app = InstalledApp(
            name = manifest.name,
            version = manifest.version,
            iconPath = iconFile.absolutePath,
            launchPath = manifest.launchPath,
            origin = def.origin,
            orientation = manifest.orientation,
            declaredPermissions = manifest.permissions.joinToString(","),
            grantedPermissions = manifest.permissions.joinToString(","),
            installPath = appDir.absolutePath,
            manifestType = manifest.type,
            trustLevel = "TRUSTED",
            profile = "kaios_2x",
            viewportWidth = viewport?.width,
            viewportHeight = viewport?.height,
            viewportSource = viewport?.source,
            userAgentMode = declaredAgent?.first?.id,
            userAgent = declaredAgent?.second
        )
        dao.insertApp(app)
        Log.i(TAG, "Seeded built-in app: ${manifest.name}")
    }

    /**
     * Seeds a shipped package (browser, YouTube) exactly the way a user side-load does:
     * the icon is the package's own, the profile follows the manifest type, permissions are
     * classified and only the supported ones granted, the fixed viewport is detected, and the
     * User-Agent honours any manifest declaration. This is a deliberate mirror of
     * [com.kaios.runner.ui.launcher.LauncherViewModel.importZip] so a pre-installed browser
     * behaves identically to an installed one — no synthetic icon, no forced KaiOS profile.
     */
    private suspend fun seedPackagedBuiltin(
        context: Context,
        dao: com.kaios.runner.data.AppDao,
        def: PackagedBuiltinDef,
    ) {
        val appId = "builtin_${def.assetDir}"
        val appDir = File(context.filesDir, "apps/$appId").canonicalFile
        appDir.mkdirs()
        copyAssetDir(context, "builtin/${def.assetDir}", appDir)

        // Accept any manifest name a real import would (manifest.webapp / .webmanifest / .json)
        // — the camera app ships a .webmanifest, so a hard-coded name would skip it.
        val manifestFile = PackageArchive.findManifest(appDir)
        if (manifestFile == null) {
            Log.e(TAG, "Missing manifest for ${def.assetDir}")
            return
        }
        val manifest = ManifestParser.parse(manifestFile.readText(), def.origin)

        // Same permission classification a user import applies: only the supported
        // permissions are granted, which is exactly what a browser or camera needs
        // without pretending to hold ones the runtime can't back.
        val scan = PermissionScanner(context).scan(manifest)
        val granted = scan.supportedPermissions.joinToString(",") { it.permissionName }

        // A branded glyph icon is drawn natively when requested (the browser, so it matches
        // the built-in set); otherwise the package's own shipped icon is used.
        val iconPath = if (def.glyph != null && def.gradientTop != null && def.gradientBottom != null) {
            val iconFile = File(appDir, "icon.png")
            generateIcon(def.gradientTop, def.gradientBottom, def.glyph, iconFile)
            iconFile.absolutePath
        } else {
            PackageImporter.resolveIconPath(appDir.absolutePath, manifest.icons)
        }

        val viewport = LegacyViewportDetector
            .resolve(appDir, manifest.orientation, manifest.rawJson, manifest.permissions)
        val declaredAgent = UserAgentMode.fromManifest(manifest.rawJson)

        val app = InstalledApp(
            name = manifest.name,
            version = manifest.version,
            iconPath = iconPath,
            launchPath = manifest.launchPath,
            origin = def.origin,
            orientation = manifest.orientation,
            declaredPermissions = manifest.permissions.joinToString(","),
            grantedPermissions = granted,
            installPath = appDir.absolutePath,
            manifestType = manifest.type,
            trustLevel = scan.trustLevel,
            profile = CompatibilityProfiles.fromManifestType(manifest.type).id,
            viewportWidth = viewport?.width,
            viewportHeight = viewport?.height,
            viewportSource = viewport?.source,
            // No per-app pin: these follow the global browser identity, so the web clients
            // browse with KaiOS by default and sites serve their lightweight build.
            userAgentMode = declaredAgent?.first?.id,
            userAgent = declaredAgent?.second
        )
        dao.insertApp(app)
        Log.i(TAG, "Seeded packaged built-in: ${manifest.name}")
    }

    private fun copyAssetDir(context: Context, assetPath: String, destDir: File) {
        val assets = context.assets
        val children = assets.list(assetPath) ?: return
        for (child in children) {
            val childAsset = "$assetPath/$child"
            val destFile = File(destDir, child)
            val subChildren = assets.list(childAsset)
            if (!subChildren.isNullOrEmpty()) {
                destFile.mkdirs()
                copyAssetDir(context, childAsset, destFile)
            } else {
                assets.open(childAsset).use { input ->
                    FileOutputStream(destFile).use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
    }

    /**
     * Generates a 192×192 rounded-square PNG icon with a diagonal gradient
     * background and a simple glyph, matching the app's SVG icon.
     */
    private fun generateIcon(gradientTop: Int, gradientBottom: Int, glyph: Glyph, dest: File) {
        val size = 192
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val s = size.toFloat()

        // Gradient rounded-square background
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, s, s,
                gradientTop, gradientBottom,
                Shader.TileMode.CLAMP
            )
        }
        val radius = s * 0.235f
        canvas.drawRoundRect(RectF(0f, 0f, s, s), radius, radius, bgPaint)

        when (glyph) {
            Glyph.CALENDAR -> drawCalendar(canvas, s)
            Glyph.NOTES -> drawNotes(canvas, s, gradientTop)
            Glyph.ALARM -> drawAlarm(canvas, s)
            Glyph.CALCULATOR -> drawCalculator(canvas, s, gradientTop)
            Glyph.GLOBE -> drawGlobe(canvas, s)
        }

        FileOutputStream(dest).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
    }

    /** A globe: white circle with an equator and two meridians — a browser mark. */
    private fun drawGlobe(c: Canvas, s: Float) {
        val cx = s * 0.5f
        val cy = s * 0.5f
        val r = s * 0.27f
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = s * 0.042f
            strokeCap = Paint.Cap.ROUND
        }
        // Outline
        c.drawCircle(cx, cy, r, stroke)
        // Equator + one tropic each side (horizontal parallels)
        c.drawLine(cx - r, cy, cx + r, cy, stroke)
        val thin = Paint(stroke).apply { strokeWidth = s * 0.030f }
        val pOff = r * 0.55f
        val pHalf = r * 0.83f
        c.drawLine(cx - pHalf, cy - pOff, cx + pHalf, cy - pOff, thin)
        c.drawLine(cx - pHalf, cy + pOff, cx + pHalf, cy + pOff, thin)
        // Meridian: a narrow vertical ellipse through the poles (the outline is the other one)
        c.drawOval(RectF(cx - r * 0.45f, cy - r, cx + r * 0.45f, cy + r), thin)
    }

    private fun drawCalendar(c: Canvas, s: Float) {
        val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DARK }
        val body = RectF(s * 0.20f, s * 0.23f, s * 0.80f, s * 0.80f)
        val r = s * 0.09f
        c.drawRoundRect(body, r, r, panel)
        // rings
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        c.drawRoundRect(RectF(s * 0.31f, s * 0.15f, s * 0.37f, s * 0.30f), s * 0.03f, s * 0.03f, ring)
        c.drawRoundRect(RectF(s * 0.63f, s * 0.15f, s * 0.69f, s * 0.30f), s * 0.03f, s * 0.03f, ring)
        // dots grid
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2FE0D6.toInt() }
        val hot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF5470.toInt() }
        val xs = floatArrayOf(0.35f, 0.50f, 0.65f)
        val ys = floatArrayOf(0.52f, 0.67f)
        for ((yi, yf) in ys.withIndex()) {
            for ((xi, xf) in xs.withIndex()) {
                val p = if (yi == 1 && xi == 1) hot else dot
                c.drawCircle(s * xf, s * yf, s * 0.038f, p)
            }
        }
    }

    private fun drawNotes(c: Canvas, s: Float, tint: Int) {
        val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DARK }
        c.drawRoundRect(RectF(s * 0.27f, s * 0.20f, s * 0.73f, s * 0.80f), s * 0.07f, s * 0.07f, panel)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint; strokeWidth = s * 0.045f; strokeCap = Paint.Cap.ROUND
        }
        c.drawLine(s * 0.36f, s * 0.37f, s * 0.64f, s * 0.37f, line)
        c.drawLine(s * 0.36f, s * 0.50f, s * 0.64f, s * 0.50f, line)
        c.drawLine(s * 0.36f, s * 0.63f, s * 0.54f, s * 0.63f, line)
    }

    private fun drawAlarm(c: Canvas, s: Float) {
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.STROKE
            strokeWidth = s * 0.048f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        val cx = s * 0.5f; val cy = s * 0.56f; val rad = s * 0.26f
        c.drawCircle(cx, cy, rad, stroke)
        // hands
        c.drawLine(cx, cy, cx, cy - rad * 0.55f, stroke)
        c.drawLine(cx, cy, cx + rad * 0.5f, cy + rad * 0.28f, stroke)
        // bell feet
        val foot = Path().apply { moveTo(s * 0.26f, s * 0.24f); lineTo(s * 0.16f, s * 0.33f) }
        val foot2 = Path().apply { moveTo(s * 0.74f, s * 0.24f); lineTo(s * 0.84f, s * 0.33f) }
        c.drawPath(foot, stroke); c.drawPath(foot2, stroke)
    }

    private fun drawCalculator(c: Canvas, s: Float, tint: Int) {
        val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DARK }
        c.drawRoundRect(RectF(s * 0.24f, s * 0.19f, s * 0.76f, s * 0.81f), s * 0.09f, s * 0.09f, panel)
        // screen
        val screen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint }
        c.drawRoundRect(RectF(s * 0.31f, s * 0.26f, s * 0.69f, s * 0.39f), s * 0.03f, s * 0.03f, screen)
        // button dots
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val xs = floatArrayOf(0.36f, 0.50f, 0.64f)
        val ys = floatArrayOf(0.51f, 0.65f)
        for (yf in ys) for (xf in xs) c.drawCircle(s * xf, s * yf, s * 0.038f, dot)
    }
}
