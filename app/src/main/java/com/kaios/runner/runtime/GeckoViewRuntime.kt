package com.kaios.runner.runtime

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.widget.FrameLayout
import com.kaios.runner.bridge.MessageDispatcher
import com.kaios.runner.compatibility.ShimProvider
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import com.kaios.runner.compatibility.CompatibilityProfile
import com.kaios.runner.services.CameraService
import com.kaios.runner.services.DownloadService
import com.kaios.runner.services.StorageService

class GeckoViewRuntime(
    context: Context,
    private val runtime: GeckoRuntime
) {
    /**
     * Application context, safe to hold forever. Everything that does not need a window
     * (shim building, ContentResolver, permission checks) goes through this.
     */
    private val appContext: Context = context.applicationContext

    /**
     * The Activity currently hosting this runtime, or null while parked in the background.
     *
     * This runtime deliberately outlives its host so audio and JS timers keep running across
     * Home/minimize, which means holding the Activity in a plain field pinned the whole dead
     * window. Only the two things that genuinely need a window — constructing the [GeckoView]
     * and showing prompt dialogs — read this, and both tolerate it being null.
     */
    @Volatile
    private var hostContext: Context? = context

    private var session: GeckoSession? = null
    private var geckoView: GeckoView? = null
    private var loopbackServer: LoopbackServer? = null
    private var currentUrl: String? = null
    private var shimScript: String = ""
    private var canGoBack: Boolean = false
    private var documentRoot: java.io.File? = null
    private val messageDispatcher = MessageDispatcher(appContext)
    private val cameraService = CameraService(appContext)
    private val storageService = StorageService(appContext)
    private val downloadService = DownloadService.getInstance(appContext)

    /**
     * Callback used to request dangerous Android runtime permissions
     * (CAMERA, RECORD_AUDIO, storage, ...) on behalf of GeckoView content.
     * The hosting Activity supplies this; it must invoke the given callback
     * with the list of *granted* permissions once the OS dialog resolves.
     */
    var androidPermissionRequester: ((
        permissions: Array<String>,
        callback: (granted: Array<String>) -> Unit
    ) -> Unit)? = null

    /**
     * KaiOS permission names the installed package declared and was granted, e.g.
     * `geolocation` or `desktop-notification`. Content permission requests are
     * checked against this set instead of being approved unconditionally, and only
     * for the package's own loopback origin — an external page the app navigates to
     * (an OAuth or payment flow, say) must not inherit the package's grants.
     */
    var grantedPermissions: Set<String> = emptySet()

    /**
     * Notified when the page enters or leaves DOM fullscreen (a video player's fullscreen
     * button, `Element.requestFullscreen()`).
     *
     * GeckoView does not resize itself for this: it reports the request and expects the
     * embedder to give the view the whole screen. Without a listener the fullscreen element
     * only fills the GeckoView's existing box, which sits below the status bar and above the
     * keypad — so the button appears to do nothing at all.
     */
    var fullScreenListener: ((fullScreen: Boolean) -> Unit)? = null

    /** Notified when a download starts, so the UI can surface it. */
    var downloadListener: ((DownloadService.Record) -> Unit)? = null

    /**
     * Supplies files for `<input type="file">`. Set by the hosting Activity, which owns the
     * activity-result plumbing a picker needs.
     */
    var filePicker: ((
        mimeTypes: Array<String>,
        allowMultiple: Boolean,
        callback: (Array<Uri>) -> Unit
    ) -> Unit)? = null

    /** The download manager backing this session, shared with the bridge. */
    val downloads: DownloadService
        get() = downloadService

    /** True while the page holds DOM fullscreen. */
    @Volatile
    var isFullScreen: Boolean = false
        private set

    val view: GeckoView?
        get() = geckoView

    /**
     * True once [initialize] has opened a live session.
     *
     * Deliberately keyed on the session, not the view: a runtime parked in the background has
     * had its view released by [releaseHost] but is still running its page, and must still be
     * recognised as reusable so returning to the app resumes it rather than reloading it.
     */
    val isInitialized: Boolean
        get() = session != null

    /**
     * Detaches the [GeckoView] from its current parent (if any) without
     * destroying the underlying session. Used when moving the view between
     * Activity instances so the running app is preserved across Home/minimize.
     */
    fun detachFromParent() {
        val view = geckoView ?: return
        (view.parent as? android.view.ViewGroup)?.removeView(view)
    }

    /**
     * Releases the host Activity and the [GeckoView] built from it, keeping the
     * [GeckoSession] open.
     *
     * The session is what carries the running page — audio, JS timers, scroll position, form
     * state — and it holds no Activity context. The View does, so parking a runtime with its
     * View still attached kept the destroyed Activity, its window and its whole view tree
     * alive for as long as the app stayed backgrounded. Dropping just the View costs nothing
     * but a re-attach on return (see [rebindView]) and keeps the background playback this
     * design exists to provide.
     */
    fun releaseHost() {
        detachFromParent()
        runCatching { geckoView?.releaseSession() }
        geckoView = null
        hostContext = null
    }

    /**
     * Re-attaches a parked runtime to a new host, building a fresh [GeckoView] bound to the
     * still-open session. Returns null if there is no session to bind, in which case the
     * caller should [initialize] instead.
     */
    fun rebindView(activityContext: Context): GeckoView? {
        val s = session ?: return null
        hostContext = activityContext
        geckoView?.let { existing ->
            // Already have a view; just make sure it is unparented and bound.
            detachFromParent()
            if (existing.session !== s) {
                runCatching { existing.releaseSession() }
                runCatching { existing.setSession(s) }
            }
            return existing
        }
        val view = GeckoView(activityContext).apply {
            setSession(s)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        geckoView = view
        return view
    }

    fun initialize(profile: CompatibilityProfile): GeckoView {
        shimScript = ShimProvider(appContext).getShimScript(profile)
        val sessionSettings = GeckoSessionSettings().also {
            it.userAgentOverride = profile.userAgent
            it.displayMode = GeckoSessionSettings.DISPLAY_MODE_STANDALONE
        }

        val newSession = GeckoSession(sessionSettings).apply {
            open(runtime)
            navigationDelegate = object : GeckoSession.NavigationDelegate {
                override fun onLocationChange(
                    session: GeckoSession,
                    url: String?,
                    perms: List<GeckoSession.PermissionDelegate.ContentPermission>,
                    hasUserGesture: Boolean
                ) {
                    currentUrl = url
                }

                override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                    this@GeckoViewRuntime.canGoBack = canGoBack
                }

                override fun onLoadRequest(
                    session: GeckoSession,
                    request: GeckoSession.NavigationDelegate.LoadRequest
                ): GeckoResult<AllowOrDeny>? {
                    when (request.target) {
                        GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW -> {
                            // Load new-window content in the current session instead
                            session.loadUri(request.uri)
                            return GeckoResult.fromValue(AllowOrDeny.DENY)
                        }
                        else -> {
                            val uri = Uri.parse(request.uri)
                            val scheme = uri.scheme
                            if (scheme != null && !scheme.startsWith("http")) {
                                // Non-HTTP scheme: open via external intent. Launched from the
                                // application context, which has no task of its own, so the
                                // NEW_TASK flag is required.
                                runCatching {
                                    appContext.startActivity(
                                        Intent(Intent.ACTION_VIEW, uri)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                                return GeckoResult.fromValue(AllowOrDeny.DENY)
                            }
                            return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                        }
                    }
                }
            }
            permissionDelegate = object : GeckoSession.PermissionDelegate {
                override fun onContentPermissionRequest(
                    session: GeckoSession,
                    perm: GeckoSession.PermissionDelegate.ContentPermission
                ): GeckoResult<Int> {
                    val allow = GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                    val deny = GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY

                    // Playback-related grants are about the app being usable at all and
                    // carry no access to device data, so they are allowed everywhere.
                    when (perm.permission) {
                        GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE,
                        GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
                        GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS ->
                            return GeckoResult.fromValue(allow)
                    }

                    if (!isPackageOrigin(perm.uri)) {
                        Log.d(TAG, "Denying content permission ${perm.permission} for external origin")
                        return GeckoResult.fromValue(deny)
                    }

                    val required = when (perm.permission) {
                        GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION -> "geolocation"
                        GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> "desktop-notification"
                        GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE,
                        GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS -> null
                        else -> return GeckoResult.fromValue(deny)
                    }
                    if (required != null && required !in grantedPermissions) {
                        Log.d(TAG, "Denying $required: not declared by the package manifest")
                        return GeckoResult.fromValue(deny)
                    }
                    return GeckoResult.fromValue(allow)
                }

                /**
                 * getUserMedia() requests from the running web app (e.g. the KaiOS
                 * "webcam test" or any camera/microphone usage). Without handling
                 * this, GeckoView silently denies media access and the page reports
                 * a "camera permission" error.
                 *
                 * We first make sure the corresponding dangerous Android permission
                 * (CAMERA / RECORD_AUDIO) is actually granted at the OS level, then
                 * grant the first available device to the page.
                 */
                override fun onMediaPermissionRequest(
                    session: GeckoSession,
                    uri: String,
                    video: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                    audio: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                    callback: GeckoSession.PermissionDelegate.MediaCallback
                ) {
                    // An external page loaded by the app does not get silent camera or
                    // microphone access on the strength of the package's manifest.
                    if (!isPackageOrigin(uri)) {
                        Log.d(TAG, "Rejecting media permission request from external origin")
                        callback.reject()
                        return
                    }
                    if (video != null && video.isNotEmpty() && "camera" !in grantedPermissions) {
                        Log.d(TAG, "Rejecting camera: not declared by the package manifest")
                        callback.reject()
                        return
                    }
                    if (audio != null && audio.isNotEmpty() && "audio-capture" !in grantedPermissions) {
                        Log.d(TAG, "Rejecting microphone: not declared by the package manifest")
                        callback.reject()
                        return
                    }
                    val needed = mutableListOf<String>()
                    if (video != null && video.isNotEmpty() &&
                        !hasAndroidPermission(android.Manifest.permission.CAMERA)
                    ) {
                        needed += android.Manifest.permission.CAMERA
                    }
                    if (audio != null && audio.isNotEmpty() &&
                        !hasAndroidPermission(android.Manifest.permission.RECORD_AUDIO)
                    ) {
                        needed += android.Manifest.permission.RECORD_AUDIO
                    }

                    val grant = {
                        val videoSource = video?.firstOrNull()
                        val audioSource = audio?.firstOrNull()
                        callback.grant(videoSource, audioSource)
                    }

                    if (needed.isEmpty()) {
                        grant()
                        return
                    }

                    val requester = androidPermissionRequester
                    if (requester == null) {
                        Log.w(TAG, "No permission requester; media permissions may be missing")
                        grant()
                        return
                    }
                    requester(needed.toTypedArray()) { granted ->
                        val ok = needed.all { granted.contains(it) }
                        if (ok) {
                            grant()
                        } else {
                            Log.w(TAG, "Media permission denied by user: $needed")
                            callback.reject()
                        }
                    }
                }

                /**
                 * GeckoView asks the embedding app to obtain dangerous Android
                 * runtime permissions it needs to fulfil a web request. We forward
                 * these to the hosting Activity's permission launcher.
                 */
                override fun onAndroidPermissionsRequest(
                    session: GeckoSession,
                    permissions: Array<out String>?,
                    callback: GeckoSession.PermissionDelegate.Callback
                ) {
                    val toRequest = permissions?.filterNotNull()?.toTypedArray() ?: emptyArray()
                    if (toRequest.isEmpty()) {
                        callback.grant()
                        return
                    }
                    val requester = androidPermissionRequester
                    if (requester == null) {
                        callback.reject()
                        return
                    }
                    requester(toRequest) { granted ->
                        if (toRequest.all { granted.contains(it) }) {
                            callback.grant()
                        } else {
                            callback.reject()
                        }
                    }
                }
            }
            contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                    this@GeckoViewRuntime.isFullScreen = fullScreen
                    Log.d(TAG, "Content fullscreen: $fullScreen")
                    fullScreenListener?.invoke(fullScreen)
                }

                /**
                 * A navigation that produced something Gecko will not display — which is
                 * what a download is while browsing. Without this the tap does nothing at
                 * all: the engine has the bytes and simply drops them.
                 */
                override fun onExternalResponse(
                    session: GeckoSession,
                    response: org.mozilla.geckoview.WebResponse
                ) {
                    val record = downloadService.enqueue(
                        url = response.uri,
                        headers = response.headers,
                        body = response.body
                    )
                    Log.d(TAG, "Download started: ${record.filename}")
                    downloadListener?.invoke(record)
                }
            }
            // alert()/confirm()/prompt(), <select> dropdowns, HTTP auth and popups all
            // resolve to "dismissed" without a delegate, which silently breaks sign-in.
            // Both the host and the picker are resolved lazily: this delegate is attached to
            // the session, which outlives the Activity, and the picker is assigned after
            // initialize() returns. Capturing either by value pinned a dead window or a
            // permanently-null picker.
            promptDelegate = RuntimePromptDelegate(
                appContext,
                hostProvider = { hostContext },
                filePickerProvider = { filePicker }
            )
            historyDelegate = object : GeckoSession.HistoryDelegate {}
            progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onPageStart(session: GeckoSession, url: String) {
                    currentUrl = url
                }
                override fun onPageStop(session: GeckoSession, success: Boolean) {}
            }
        }
        session = newSession

        geckoView = GeckoView(hostContext ?: appContext).apply {
            setSession(newSession)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        return requireNotNull(geckoView)
    }

    fun loadApp(installPath: String, launchPath: String, orientation: String) {
        val docRoot = java.io.File(installPath).canonicalFile
        require(docRoot.isDirectory) { "App directory not found" }
        documentRoot = docRoot

        // Set up camera directory for photo capture
        val cameraDir = java.io.File(docRoot, "camera").apply { mkdirs() }
        messageDispatcher.setCameraDirectory(docRoot)
        cameraService.setPhotoDirectory(cameraDir)

        // Set up audio capture directory. Like setCameraDirectory, the dispatcher appends
        // the subdirectory itself, so it is handed the document root — passing docRoot/audio
        // put recordings in docRoot/audio/audio, where the loopback server never looks for
        // them and /__kaios_audio/<name> always 404'd.
        val audioDirForCapture = java.io.File(docRoot, "audio").apply { mkdirs() }
        messageDispatcher.setAudioDirectory(docRoot)

        loopbackServer?.stop()
        val server = LoopbackServer(
            docRoot,
            shimScript,
            bridgeHandler = ::handleBridgeMessage,
            cameraFileResolver = { filename -> cameraService.getPhotoFile(filename) },
            audioFileResolver = { filename -> audioDirForCapture.let { java.io.File(it, filename) }?.takeIf { it.isFile } },
            storageFileResolver = { storageName, path -> storageService.getFileForServing(storageName, path) }
        ).also { it.start() }
        loopbackServer = server

        // Tell dispatcher the loopback port so it can build full photo URLs
        messageDispatcher.setLoopbackPort(server.port)

        // Wire key injector so SIMULATE_KEY bridge calls go through the loopback server
        messageDispatcher.keyInjector = { key, phase ->
            server.sendKeyEvent(key, phase)
        }

        val safeLaunchPath = launchPath.removePrefix("/")
        val launchFile = java.io.File(docRoot, safeLaunchPath).canonicalFile
        require(launchFile.path.startsWith(docRoot.path + java.io.File.separator)) {
            "Invalid launch path: $launchPath"
        }
        val resolvedFile = if (launchFile.isDirectory) java.io.File(launchFile, "index.html") else launchFile
        require(resolvedFile.isFile) { "Launch file not found: $launchPath" }
        val url = if (launchFile.isDirectory)
            "${server.baseUrl}${safeLaunchPath}index.html"
        else
            "${server.baseUrl}$safeLaunchPath"
        Log.d(TAG, "Loading app: $url")
        currentUrl = url

        session?.loadUri(url)
    }

    fun reload() {
        session?.reload()
    }

    fun stopLoading() {
        session?.stop()
    }

    fun sendKeyEvent(key: String, phase: String, repeat: Boolean = false) {
        loopbackServer?.sendKeyEvent(key, phase, repeat)
    }

    fun sendSystemMessage(name: String, data: Map<String, Any>? = null) {
        loopbackServer?.sendSystemMessage(name, data)
    }

    /**
     * Bridges a device-API request from page JavaScript to the native [MessageDispatcher].
     * Called on a NanoHTTPD worker thread. Input is the raw request JSON, output is the
     * response JSON expected by the shim's `KaiOSHost._handleResponse`.
     */
    private fun handleBridgeMessage(requestJson: String): String {
        val response = runCatching {
            val request = JSONObject(requestJson)
            val method = request.getString("method")
            val params = request.optJSONObject("parameters")?.toMap() ?: emptyMap()
            messageDispatcher.dispatch(method, params)
        }.getOrElse { error ->
            Log.w(TAG, "Bridge dispatch failed", error)
            return JSONObject()
                .put("success", false)
                .put("error", error.message ?: "Invalid bridge request")
                .toString()
        }
        return JSONObject().apply {
            put("success", response.success)
            if (response.data != null) put("data", JSONObject.wrap(response.data))
            response.error?.let { put("error", it) }
        }.toString()
    }

    private fun JSONObject.toMap(): Map<String, Any> = keys().asSequence().associateWith { key ->
        when (val value = get(key)) {
            is JSONObject -> value.toMap()
            is JSONArray -> (0 until value.length()).map { index ->
                when (val item = value.get(index)) {
                    is JSONObject -> item.toMap()
                    else -> item
                }
            }
            else -> value
        }
    }

    fun importLocalFile(uri: Uri): String {
        val root = requireNotNull(documentRoot) { "No app is running" }
        val displayName = appContext.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: "playlist.m3u"
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(120)
            .ifBlank { "playlist.m3u" }
        val localDir = java.io.File(root, LOCAL_FILES_DIR).apply {
            check(mkdirs() || isDirectory) { "Cannot create local files directory" }
        }
        val output = java.io.File(localDir, safeName).canonicalFile
        check(output.parentFile == localDir.canonicalFile) { "Invalid local file name" }
        appContext.contentResolver.openInputStream(uri)?.use { input ->
            output.outputStream().use { outputStream -> input.copyTo(outputStream) }
        } ?: error("Cannot open selected file")
        return safeName
    }

    fun goBack(): Boolean {
        if (!canGoBack) return false
        session?.goBack()
        return true
    }

    /**
     * Asks the page to leave DOM fullscreen. The page responds by firing its own
     * fullscreenchange handling, which comes back through [fullScreenListener], so the UI is
     * restored on the same path as a user-initiated exit.
     */
    fun exitFullScreen() {
        session?.exitFullScreen()
    }

    /**
     * True when [uri] belongs to the loopback origin currently serving the installed
     * package. Compared against the live server port rather than a stored string so a
     * stale origin from a previous app cannot be matched.
     */
    private fun isPackageOrigin(uri: String?): Boolean {
        val server = loopbackServer ?: return false
        if (uri.isNullOrBlank()) return false
        val parsed = runCatching { Uri.parse(uri) }.getOrNull() ?: return false
        return parsed.scheme == "http" &&
            parsed.host == "127.0.0.1" &&
            parsed.port == server.port
    }

    private fun hasAndroidPermission(permission: String): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            appContext, permission
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /**
     * Called when the hosting Activity is paused (user switched away / minimized).
     *
     * We deliberately keep the GeckoSession *active* so that media playback,
     * JavaScript timers and the loopback server keep running in the background
     * (backed by the foreground service). We only detach the visual surface via
     * GeckoView's own onPause so rendering stops cleanly, which avoids the
     * "messageManager is null" / blank-screen breakage that happened when the
     * whole session was torn down on background.
     *
     * @param keepPlaying when true (default) the session stays active so audio
     *        continues; the surface is still detached to save GPU.
     */
    fun pause(keepPlaying: Boolean = true) {
        // Detach rendering only — do NOT close the session or release it.
        runCatching { geckoView?.coverUntilFirstPaint(android.graphics.Color.TRANSPARENT) }
        if (!keepPlaying) {
            session?.setActive(false)
        }
        // else: leave session active so background audio/video keeps decoding.
    }

    /**
     * Called when the hosting Activity resumes. Re-activates the session and
     * makes sure the GeckoView is re-attached to the (possibly recreated)
     * session so the page renders again instead of showing a blank screen.
     */
    fun resume() {
        val s = session ?: return
        val v = geckoView ?: return
        // Re-bind the view to the session in case the surface was recreated
        // while backgrounded (e.g. after the media/gpu process was reclaimed).
        if (v.session !== s) {
            runCatching { v.releaseSession() }
            runCatching { v.setSession(s) }
        }
        s.setActive(true)
        // Nudge the compositor so a frame is produced immediately on return.
        runCatching { v.requestLayout() }
    }

    fun destroy() {
        loopbackServer?.stop()
        loopbackServer = null
        // Bridge services can hold OS resources that outlive the session — an open mic and
        // its recorder thread, a registered telephony listener, an FM tuner. Closing the
        // session does not touch them, so without this a runner that had used the recorder
        // kept the microphone claimed after the app was exited.
        runCatching { messageDispatcher.release() }
        runCatching { geckoView?.releaseSession() }
        session?.close()
        session = null
        geckoView = null
        hostContext = null
        fullScreenListener = null
        androidPermissionRequester = null
        filePicker = null
        downloadListener = null
        currentUrl = null
        canGoBack = false
        documentRoot = null
    }

    fun getCurrentUrl(): String? {
        return currentUrl
    }

    fun takeScreenshot(): android.graphics.Bitmap? {
        val view = geckoView ?: return null
        if (view.width <= 0 || view.height <= 0) return null
        val bitmap = android.graphics.Bitmap.createBitmap(
            view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(bitmap)
        view.draw(canvas)
        return bitmap
    }

    companion object {
        private const val TAG = "GeckoViewRuntime"
        private const val LOCAL_FILES_DIR = "local-files"
    }
}

/**
 * Ring buffer for JavaScript console messages emitted by running KaiOS apps.
 * Consumed by the debug panel (GetConsoleLog bridge method).
 */
object DebugLogBuffer {
    private const val MAX_LOG_ENTRIES = 200
    private val buffer = java.util.concurrent.ConcurrentLinkedQueue<String>()

    fun add(msg: String) {
        buffer.add(msg)
        while (buffer.size > MAX_LOG_ENTRIES) buffer.poll()
    }

    fun drain(): List<String> {
        val result = mutableListOf<String>()
        while (true) buffer.poll()?.let { result.add(it) } ?: break
        return result
    }

    fun snapshot(): List<String> = buffer.toList()
}
