package com.kaios.runner.ui.player

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.kaios.runner.KaiosRunnerApp
import com.kaios.runner.R
import com.kaios.runner.compatibility.CompatibilityProfile
import com.kaios.runner.compatibility.CompatibilityProfiles
import com.kaios.runner.compatibility.UserAgentMode
import com.kaios.runner.runtime.AppLifecycleManager
import com.kaios.runner.runtime.GeckoViewRuntime
import com.kaios.runner.runtime.KeyboardHandler
import com.kaios.runner.runtime.EmulatorPreferences
import com.kaios.runner.services.BatteryService
import com.kaios.runner.services.RuntimeForegroundService
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AppPlayerActivity : AppCompatActivity() {
    private lateinit var lifecycleManager: AppLifecycleManager
    private var geckoRuntime: GeckoViewRuntime? = null
    private var keyboardHandler: KeyboardHandler? = null
    private var appId: Long = -1
    private var lastRootBackAt: Long = 0
    private var backKeyInjected = false
    private var keypadVisibleBeforeFullScreen = View.GONE
    private var orientationBeforeFullScreen = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    /** Orientation the running page locked via screen.orientation.lock(), if any. */
    private var pageOrientationLock: Int? = null
    private var landscapeFallback: Runnable? = null
    private var currentAppName: String = "KaiOS App"
    private var keepPlayingInBackground = true
    private var showEmulatorStatusBar = true
    /** True when the activity is finishing because the user explicitly exited the app. */
    private var explicitExit = false
    private var statusTimeView: TextView? = null
    private var statusBatteryView: TextView? = null
    private val batteryService by lazy { BatteryService(this) }
    private val statusUpdater = object : Runnable {
        override fun run() {
            val timeView = statusTimeView ?: return
            timeView.removeCallbacks(this)
            timeView.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            val level = (batteryService.getLevel() * 100).toInt().coerceIn(0, 100)
            statusBatteryView?.text = if (batteryService.isCharging()) "$level%+" else "$level%"
            timeView.postDelayed(this, STATUS_UPDATE_INTERVAL_MS)
        }
    }
    private val virtualKeyStates = mutableListOf<VirtualKeyState>()

    /** Pending callback for a page's <input type="file">. */
    private var pendingFilePickerCallback: ((Array<android.net.Uri>) -> Unit)? = null
    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val callback = pendingFilePickerCallback
        pendingFilePickerCallback = null
        callback?.invoke(uris.toTypedArray())
    }

    /**
     * Pending callback for a GeckoView-initiated Android runtime permission
     * request. Set right before [runtimePermissionLauncher] is launched and
     * invoked with the granted permissions when the OS dialog resolves.
     */
    private var pendingPermissionCallback: ((Array<String>) -> Unit)? = null
    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result.filterValues { it }.keys.toTypedArray()
        val cb = pendingPermissionCallback
        pendingPermissionCallback = null
        cb?.invoke(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        // Keep screen on while a KaiOS app is in the foreground
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        appId = intent.getLongExtra("app_id", -1)
        if (appId == -1L) {
            Toast.makeText(this, "No app specified", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        lifecycleManager = AppLifecycleManager(this)

        lifecycleScope.launch {
            val runnerApp = application as KaiosRunnerApp
            val db = runnerApp.database
            val app = db.appDao().getAppById(appId)
            if (app != null) {
                // Reuse the persistent runtime if it is already running THIS app
                // (e.g. user pressed Home then returned via the notification).
                // Otherwise tear down any stale runtime and create a fresh one.
                val existing = runnerApp.activeRuntime
                val reuse = existing != null &&
                    existing.isInitialized &&
                    runnerApp.activeAppId == appId
                val runtime = if (reuse) {
                    existing!!
                } else {
                    runnerApp.clearActiveRuntime()
                    GeckoViewRuntime(this@AppPlayerActivity, runnerApp.geckoRuntime)
                }
                geckoRuntime = runtime
                // Resolve compatibility profile: saved global preference > per-app DB profile > default
                val emulatorPrefs = this@AppPlayerActivity.getSharedPreferences(
                    EmulatorPreferences.NAME, Context.MODE_PRIVATE
                )
                keepPlayingInBackground = emulatorPrefs.getBoolean(
                    EmulatorPreferences.KEEP_PLAYING_IN_BACKGROUND, true
                )
                // KaiOS 2.x is the shipped default, so an unset preference pins every app
                // to it. The explicit "Automatic" choice is saved as "auto", which is not a
                // profile id, so fromId() returns null and the per-app profile is used.
                val savedPref = emulatorPrefs.getString(
                    EmulatorPreferences.PROFILE, CompatibilityProfiles.KAIOS_2X.id
                )
                val basedProfile = savedPref?.let { CompatibilityProfiles.fromId(it) }
                    ?: CompatibilityProfiles.fromId(app.profile)
                    ?: CompatibilityProfiles.KAIOS_2X
                // A package detected as a fixed-canvas legacy app overrides the profile's
                // nominal screen size, so a 320x240 game is not laid out as 240x320.
                val sized = if (app.viewportWidth != null && app.viewportHeight != null) {
                    basedProfile.copy(
                        screenWidth = app.viewportWidth,
                        screenHeight = app.viewportHeight
                    )
                } else {
                    basedProfile
                }
                // Identity is a choice, not something inferred behind the user's back: the
                // package's own declaration wins, then the global setting. The global default
                // is KaiOS, so browsers ask sites for the lightweight build that renders
                // smoothly; only AUTO falls back to inferring from whether the app browses.
                val globalAgentMode = UserAgentMode.fromId(
                    emulatorPrefs.getString(EmulatorPreferences.USER_AGENT, UserAgentMode.KAIOS.id)
                )
                val appAgentMode = app.userAgentMode?.let { UserAgentMode.fromId(it) }
                val agentMode = when {
                    appAgentMode != null && appAgentMode != UserAgentMode.AUTO -> appAgentMode
                    globalAgentMode != UserAgentMode.AUTO -> globalAgentMode
                    else -> UserAgentMode.AUTO
                }
                val profile = sized.copy(
                    userAgent = CompatibilityProfiles.resolveUserAgent(
                        profile = sized,
                        mode = agentMode,
                        isBrowsing = app.viewportWidth == null,
                        literalUserAgent = app.userAgent
                    )
                )
                // Turn the device to match the stage the app was authored for. Without this a
                // 320x240 game is scaled down into a tall portrait window and wastes most of
                // the screen, even though the viewport now reports the right dimensions.
                requestedOrientation = when {
                    profile.screenWidth > profile.screenHeight ->
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    app.orientation == "portrait" ->
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
                runtime.grantedPermissions = app.grantedPermissions
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
                // On reuse the session is still open but its view was released when the
                // previous host was destroyed, so a fresh one is bound to this activity.
                val geckoView = if (reuse) {
                    requireNotNull(runtime.rebindView(this@AppPlayerActivity)) {
                        "Reused runtime had no session to bind"
                    }
                } else {
                    runtime.initialize(profile)
                }
                // Let GeckoView content (webcam test, microphone, storage, etc.)
                // request dangerous Android runtime permissions via the OS dialog.
                runtime.androidPermissionRequester = { permissions, callback ->
                    runOnUiThread {
                        val missing = permissions.filter {
                            androidx.core.content.ContextCompat.checkSelfPermission(
                                this@AppPlayerActivity, it
                            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                        }
                        if (missing.isEmpty()) {
                            callback(permissions)
                        } else if (pendingPermissionCallback != null) {
                            // Another request is already in flight; deny to avoid clobbering.
                            callback(emptyArray())
                        } else {
                            pendingPermissionCallback = { _ ->
                                // Report every requested perm that is now granted.
                                val all = permissions.filter { p ->
                                    androidx.core.content.ContextCompat.checkSelfPermission(
                                        this@AppPlayerActivity, p
                                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                }.toTypedArray()
                                callback(all)
                            }
                            runtimePermissionLauncher.launch(missing.toTypedArray())
                        }
                    }
                }
                keyboardHandler = KeyboardHandler(runtime)

                showEmulatorStatusBar = emulatorPrefs.getBoolean(
                    EmulatorPreferences.SHOW_STATUS_BAR, true
                )
                val showKeypad = emulatorPrefs.getBoolean(EmulatorPreferences.SHOW_KEYPAD, false)
                val root = FrameLayout(this@AppPlayerActivity)
                val content = LinearLayout(this@AppPlayerActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(createStatusBar().apply {
                        visibility = if (showEmulatorStatusBar) View.VISIBLE else View.GONE
                    }, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(STATUS_BAR_HEIGHT_DP)
                    ))
                    addView(geckoView, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        0,
                        1f
                    ))
                }
                val keypad = createVirtualKeypad(keyboardHandler!!)
                // Softkey / virtual keypad is hidden by default; the draggable
                // KEYS button toggles it.
                keypad.visibility = if (showKeypad) View.VISIBLE else View.GONE
                content.addView(keypad, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ))
                root.addView(content, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                ))
                val statusBarView = content.getChildAt(0)
                val toggle = createKeyButton("KEYS") {
                    keypad.visibility = if (keypad.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }

                // A page entering DOM fullscreen (a video player's fullscreen button) only
                // fills the GeckoView's own box unless the embedder hands it the screen.
                // Everything around the view is taken away here and put back on exit.
                runtime.fullScreenListener = { fullScreen ->
                    runOnUiThread { applyFullScreen(fullScreen, statusBarView, keypad, toggle) }
                }
                installOrientationDelegate(runnerApp.geckoRuntime)
                // Lets a page's <input type="file"> reach the system picker. Without it
                // avatar and attachment fields do nothing when tapped.
                runtime.filePicker = { mimeTypes, _, callback ->
                    runOnUiThread {
                        if (pendingFilePickerCallback != null) {
                            callback(emptyArray())
                        } else {
                            pendingFilePickerCallback = callback
                            val types = mimeTypes.filter { it.isNotBlank() }
                                .ifEmpty { listOf("*/*") }
                                .toTypedArray()
                            runCatching { filePickerLauncher.launch(types) }.onFailure {
                                pendingFilePickerCallback = null
                                callback(emptyArray())
                            }
                        }
                    }
                }
                // Anchor the KEYS toggle to the right edge, vertically centered
                // (matching the launcher screenshot). It stays draggable, so the
                // user can still reposition it if it covers content.
                val toggleParams = FrameLayout.LayoutParams(dp(64), dp(40), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                    marginEnd = dp(8)
                }
                makeDraggable(toggle, root)
                root.addView(toggle, toggleParams)
                setContentView(root)
                statusUpdater.run()
                currentAppName = app.name
                if (reuse) {
                    // Runtime already running this app — just re-point the
                    // lifecycle manager at it without reloading.
                    lifecycleManager.adopt(app, runtime)
                } else {
                    lifecycleManager.launchApp(app, runtime)
                }
                // Persist the runtime at application scope so Home/minimize does
                // not kill it.
                runnerApp.activeRuntime = runtime
                runnerApp.activeAppId = appId
                // The view attach above may finish after onResume() already ran
                // (setContentView happens inside this coroutine), so explicitly
                // re-activate the session now to guarantee the page is rendered
                // and not left blank when returning from the background.
                runtime.resume()
                // Proactively request the dangerous Android runtime permissions
                // this app declared (camera, microphone, contacts, storage/media)
                // so features like the webcam test or file manager don't fail
                // with a "permission" error the first time they are used.
                if (!reuse) requestDeclaredPermissions(app.declaredPermissions)
                // Start foreground service to keep runtime alive in background
                RuntimeForegroundService.start(this@AppPlayerActivity, app.name, appId)
            } else {
                Toast.makeText(this@AppPlayerActivity, "App not found", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handler = keyboardHandler ?: return super.dispatchKeyEvent(event)
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) {
            return super.dispatchKeyEvent(event)
        }

        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                // Back leaves fullscreen first, matching every other Android video player.
                // Without this the page would navigate away while still fullscreen.
                if (geckoRuntime?.isFullScreen == true) {
                    geckoRuntime?.exitFullScreen()
                    lastRootBackAt = 0
                } else if (geckoRuntime?.goBack() == true) {
                    lastRootBackAt = 0
                } else {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastRootBackAt <= ROOT_BACK_EXIT_WINDOW_MS) {
                        exitApp()
                    } else {
                        handler.press(handler.keyForBack())
                        backKeyInjected = true
                        lastRootBackAt = now
                    }
                }
            } else if (event.action == KeyEvent.ACTION_UP && backKeyInjected) {
                handler.release(handler.keyForBack())
                backKeyInjected = false
            }
            return true
        }

        val key = mapAndroidKey(handler, event.keyCode) ?: return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) {
            handler.press(key, repeat = event.repeatCount > 0)
        } else {
            handler.release(key)
        }
        return true
    }

    private fun mapAndroidKey(handler: KeyboardHandler, keyCode: Int): KeyboardHandler.KaiKey? = when (keyCode) {
        KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_MENU -> handler.keyForSoftLeft()
        KeyEvent.KEYCODE_SOFT_RIGHT -> handler.keyForSoftRight()
        KeyEvent.KEYCODE_DPAD_UP -> handler.keyForDpadUp()
        KeyEvent.KEYCODE_DPAD_DOWN -> handler.keyForDpadDown()
        KeyEvent.KEYCODE_DPAD_LEFT -> handler.keyForDpadLeft()
        KeyEvent.KEYCODE_DPAD_RIGHT -> handler.keyForDpadRight()
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> handler.keyForCenter()
        KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> handler.keyForDigit('0')
        KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> handler.keyForDigit('1')
        KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> handler.keyForDigit('2')
        KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> handler.keyForDigit('3')
        KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> handler.keyForDigit('4')
        KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> handler.keyForDigit('5')
        KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> handler.keyForDigit('6')
        KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> handler.keyForDigit('7')
        KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> handler.keyForDigit('8')
        KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> handler.keyForDigit('9')
        KeyEvent.KEYCODE_STAR, KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> handler.keyForDigit('*')
        KeyEvent.KEYCODE_POUND -> handler.keyForDigit('#')
        KeyEvent.KEYCODE_DEL -> handler.keyForBack()
        KeyEvent.KEYCODE_ENDCALL -> handler.keyForEndCall()
        else -> null
    }

    private fun createVirtualKeypad(handler: KeyboardHandler): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(8))
            setBackgroundColor(getColor(R.color.keypad_background))
        }

        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(createPressKeyButton("Soft L", handler, handler.keyForSoftLeft()), weightedKeyParams())
            addView(createPressKeyButton("Back", handler, handler.keyForBack()), weightedKeyParams())
            addView(createPressKeyButton("End", handler, handler.keyForEndCall()), weightedKeyParams())
            addView(createPressKeyButton("Soft R", handler, handler.keyForSoftRight()), weightedKeyParams())
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)))

        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dpad = GridLayout(this).apply {
            rowCount = 3
            columnCount = 3
            addView(keySpace())
            addView(createPressKeyButton("Up", handler, handler.keyForDpadUp()), gridKeyParams())
            addView(keySpace())
            addView(createPressKeyButton("Left", handler, handler.keyForDpadLeft()), gridKeyParams())
            addView(createPressKeyButton("OK", handler, handler.keyForCenter()), gridKeyParams())
            addView(createPressKeyButton("Right", handler, handler.keyForDpadRight()), gridKeyParams())
            addView(keySpace())
            addView(createPressKeyButton("Down", handler, handler.keyForDpadDown()), gridKeyParams())
            addView(keySpace())
        }
        controls.addView(dpad, LinearLayout.LayoutParams(0, dp(132), 1f))

        val numbers = GridLayout(this).apply {
            rowCount = 4
            columnCount = 3
            listOf('1', '2', '3', '4', '5', '6', '7', '8', '9', '*', '0', '#').forEach { digit ->
                addView(createPressKeyButton(digit.toString(), handler, requireNotNull(handler.keyForDigit(digit))), gridKeyParams())
            }
        }
        controls.addView(numbers, LinearLayout.LayoutParams(0, dp(176), 1f))
        panel.addView(controls, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(176)))
        return panel
    }

    private fun createPressKeyButton(
        label: String,
        handler: KeyboardHandler,
        key: KeyboardHandler.KaiKey
    ): Button {
        val button = createKeyButton(label) {}
        var keyIsDown = false
        val repeat = object : Runnable {
            override fun run() {
                if (!keyIsDown) return
                handler.press(key, repeat = true)
                button.postDelayed(this, KEY_REPEAT_MS)
            }
        }

        val state = VirtualKeyState {
            button.removeCallbacks(repeat)
            if (keyIsDown) {
                keyIsDown = false
                button.isPressed = false
                handler.release(key)
            }
        }
        virtualKeyStates += state

        button.setOnClickListener(null)
        button.setOnTouchListener { view, motion ->
            when (motion.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!keyIsDown) {
                        keyIsDown = true
                        view.isPressed = true
                        handler.press(key)
                        button.postDelayed(repeat, KEY_LONG_PRESS_MS)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                    state.cancel()
                    if (motion.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                    true
                }
                else -> true
            }
        }
        return button
    }

    /**
     * Makes [view] draggable within [container]. A short press/release without
     * meaningful movement is treated as a click (so the toggle still works);
     * dragging repositions the view and is clamped to the container bounds.
     */
    private fun makeDraggable(view: View, container: FrameLayout) {
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false

        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = v.x
                    startY = v.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxX = (container.width - v.width).coerceAtLeast(0).toFloat()
                        val maxY = (container.height - v.height).coerceAtLeast(0).toFloat()
                        v.x = (startX + dx).coerceIn(0f, maxX)
                        v.y = (startY + dy).coerceIn(0f, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) v.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
    }

    private fun createKeyButton(label: String, action: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            isFocusable = false
            minWidth = 0
            minHeight = 0
            setPadding(dp(2), 0, dp(2), 0)
            setTextColor(getColor(R.color.key_text))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.key_background))
            setOnClickListener { action() }
        }
    }

    private fun createStatusBar(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
            setBackgroundColor(Color.rgb(17, 18, 23))

            statusTimeView = TextView(this@AppPlayerActivity).apply {
                setTextColor(Color.WHITE)
                textSize = 12f
                gravity = Gravity.CENTER_VERTICAL
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            addView(statusTimeView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))

            addView(ImageView(this@AppPlayerActivity).apply {
                setImageResource(R.drawable.ic_status_wifi)
                contentDescription = "Wi-Fi connected"
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })

            addView(ImageView(this@AppPlayerActivity).apply {
                setImageResource(R.drawable.ic_status_battery)
                contentDescription = "Battery"
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(4) })

            statusBatteryView = TextView(this@AppPlayerActivity).apply {
                setTextColor(Color.WHITE)
                textSize = 11f
                gravity = Gravity.CENTER_VERTICAL
            }
            addView(statusBatteryView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            ))
        }
    }

    private fun weightedKeyParams() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
        marginStart = dp(2)
        marginEnd = dp(2)
    }

    private fun gridKeyParams(): GridLayout.LayoutParams {
        return GridLayout.LayoutParams().apply {
            width = 0
            height = 0
            columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            rowSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            setMargins(dp(2), dp(2), dp(2), dp(2))
        }
    }

    private fun keySpace(): Space = Space(this).apply { layoutParams = gridKeyParams() }

    /**
     * Gives the page the whole screen while it holds DOM fullscreen, and puts the shell
     * back afterwards.
     *
     * GeckoView does not resize itself for DOM fullscreen — it reports the request and the
     * embedder decides. The player normally sits in a vertical stack under a status strip
     * and above the virtual keypad, so a fullscreen video would otherwise expand only into
     * that middle band and look like nothing happened.
     */
    private fun applyFullScreen(
        fullScreen: Boolean,
        statusBar: View?,
        keypad: View,
        keysToggle: View
    ) {
        if (fullScreen) {
            keypadVisibleBeforeFullScreen = keypad.visibility
            orientationBeforeFullScreen = requestedOrientation
        }

        statusBar?.visibility = if (fullScreen || !showEmulatorStatusBar) View.GONE else View.VISIBLE
        keysToggle.visibility = if (fullScreen) View.GONE else View.VISIBLE
        keypad.visibility = if (fullScreen) View.GONE else keypadVisibleBeforeFullScreen

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (fullScreen) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // A page that locks its own orientation (video sites lock landscape, and
            // portrait for vertical video) has already decided; do not fight it.
            if (pageOrientationLock == null) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
                scheduleLandscapeFallback()
            }
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            cancelLandscapeFallback()
            pageOrientationLock = null
            requestedOrientation = orientationBeforeFullScreen
        }
    }

    /**
     * Turns the device to landscape shortly after entering fullscreen, unless the page has
     * expressed its own preference by then.
     *
     * `screen.orientation.lock()` is the correct mechanism and takes priority — a site that
     * locks portrait for vertical video keeps it. But not every player calls it, and a
     * landscape video left in a portrait fullscreen surface gets scaled to fill and cropped
     * to a sliver, which is worse than a wrong guess. The delay gives the page's own lock,
     * which arrives right after the fullscreen transition, the chance to win.
     */
    private fun scheduleLandscapeFallback() {
        cancelLandscapeFallback()
        val view = window.decorView
        landscapeFallback = Runnable {
            if (geckoRuntime?.isFullScreen == true && pageOrientationLock == null) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }.also { view.postDelayed(it, LANDSCAPE_FALLBACK_DELAY_MS) }
    }

    private fun cancelLandscapeFallback() {
        landscapeFallback?.let { window.decorView.removeCallbacks(it) }
        landscapeFallback = null
    }

    /**
     * Lets a page rotate the device through `screen.orientation.lock()`.
     *
     * This is how a video site turns the phone to landscape when you tap fullscreen. Gecko
     * cannot rotate an Android activity itself, so it forwards the request to the embedder
     * — and with no delegate installed the promise simply fails. The visible result is a
     * landscape video rendered into a portrait fullscreen surface, where the player scales
     * it to fill and crops most of the frame away.
     *
     * Honouring the lock also keeps vertical video upright, which forcing landscape on
     * every fullscreen would not.
     */
    private fun installOrientationDelegate(runtime: org.mozilla.geckoview.GeckoRuntime) {
        runtime.orientationController.setDelegate(
            object : org.mozilla.geckoview.OrientationController.OrientationDelegate {
                override fun onOrientationLock(
                    aOrientation: Int
                ): org.mozilla.geckoview.GeckoResult<org.mozilla.geckoview.AllowOrDeny> {
                    if (aOrientation !in SUPPORTED_ORIENTATION_LOCKS) {
                        return org.mozilla.geckoview.GeckoResult.deny()
                    }
                    runOnUiThread {
                        pageOrientationLock = aOrientation
                        requestedOrientation = aOrientation
                    }
                    return org.mozilla.geckoview.GeckoResult.allow()
                }

                override fun onOrientationUnlock() {
                    runOnUiThread {
                        pageOrientationLock = null
                        requestedOrientation = if (geckoRuntime?.isFullScreen == true) {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR
                        } else {
                            orientationBeforeFullScreen
                        }
                    }
                }
            }
        )
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onPause() {
        statusTimeView?.removeCallbacks(statusUpdater)
        virtualKeyStates.forEach { it.cancel() }
        keyboardHandler?.releaseAll()
        backKeyInjected = false
        // Detach the visual surface but KEEP the session active so media
        // playback and JS timers continue while backgrounded (kept alive by
        // the foreground service). This prevents the media process being
        // reclaimed mid-playback.
        geckoRuntime?.pause(keepPlaying = keepPlayingInBackground)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (statusTimeView != null) statusUpdater.run()
        // Re-activate the session and re-bind the surface so the page renders
        // again instead of showing a blank screen after returning from Home.
        geckoRuntime?.resume()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        val newAppId = intent.getLongExtra("app_id", -1L)
        if (newAppId == -1L) return
        // Always adopt the new intent, so a recreate (below) and any later
        // getIntent() read see the app that was actually asked for.
        setIntent(intent)
        if (newAppId == appId) {
            // Same app — delivered when the user returns via the notification. The
            // runtime is already attached and running, so nothing to recreate.
            return
        }
        // A different app was launched while this one was in front. This activity is
        // singleTask, so the launcher's intent lands here instead of starting a new
        // instance; without recreating, the request was silently dropped and the new
        // app never opened. Recreating re-runs onCreate, which tears down the stale
        // runtime (activeAppId no longer matches) and builds one for this package.
        appId = newAppId
        recreate()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Log trim memory events without killing background Gecko runtime session
        android.util.Log.d("AppPlayerActivity", "onTrimMemory level=$level")
    }

    /**
     * Maps the app's declared KaiOS permissions to the corresponding dangerous
     * Android runtime permissions and requests any that are not yet granted.
     * Storage/media permissions are expanded to the granular API-33+ permissions
     * so file-manager apps can read shared media on modern Android.
     */
    private fun requestDeclaredPermissions(declaredCsv: String) {
        val declared = declaredCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (declared.isEmpty()) return

        val wanted = linkedSetOf<String>()
        for (perm in declared) {
            when {
                perm == "camera" -> wanted += android.Manifest.permission.CAMERA
                perm == "audio-capture" -> wanted += android.Manifest.permission.RECORD_AUDIO
                perm == "contacts:read" -> wanted += android.Manifest.permission.READ_CONTACTS
                perm == "contacts:write" -> wanted += android.Manifest.permission.WRITE_CONTACTS
                perm.startsWith("geolocation") -> {
                    wanted += android.Manifest.permission.ACCESS_FINE_LOCATION
                    wanted += android.Manifest.permission.ACCESS_COARSE_LOCATION
                }
                perm.startsWith("device-storage") -> {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                        wanted += android.Manifest.permission.READ_MEDIA_IMAGES
                        wanted += android.Manifest.permission.READ_MEDIA_AUDIO
                        wanted += android.Manifest.permission.READ_MEDIA_VIDEO
                    } else {
                        @Suppress("DEPRECATION")
                        wanted += android.Manifest.permission.READ_EXTERNAL_STORAGE
                    }
                }
            }
        }

        val missing = wanted.filter {
            androidx.core.content.ContextCompat.checkSelfPermission(this, it) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        // Do not launch if a GeckoView-driven request is already pending.
        if (missing.isNotEmpty() && pendingPermissionCallback == null) {
            pendingPermissionCallback = { /* nothing to resume; proactive request */ }
            runtimePermissionLauncher.launch(missing.toTypedArray())
        }
    }

    /**
     * Explicitly exits the running KaiOS app: tears down the persistent runtime,
     * stops the foreground service, and finishes the activity. This is the ONLY
     * path that destroys the runtime — pressing Home or minimizing must not.
     */
    private fun exitApp() {
        explicitExit = true
        finish()
    }

    override fun onDestroy() {
        virtualKeyStates.forEach { it.cancel() }
        keyboardHandler?.releaseAll()
        cancelLandscapeFallback()
        // The GeckoRuntime outlives this activity, so a delegate capturing it would leak
        // the whole activity. The next player instance installs its own.
        runCatching {
            (application as? KaiosRunnerApp)?.geckoRuntime?.orientationController?.setDelegate(null)
        }
        // Same reasoning, for the runtime's own callbacks. These close over this activity
        // and — in the fullscreen case — over the status bar, keypad and toggle views. On
        // Home/minimize the runtime is deliberately kept alive in KaiosRunnerApp, so leaving
        // them attached pinned the whole destroyed view hierarchy for as long as the app
        // stayed backgrounded. It also stopped a backgrounded page from driving fullscreen
        // against a dead window. The next player instance installs its own.
        geckoRuntime?.let { runtime ->
            runtime.fullScreenListener = null
            runtime.androidPermissionRequester = null
            runtime.filePicker = null
            runtime.downloadListener = null
        }

        if (explicitExit || (isFinishing && !isChangingConfigurations)) {
            // User is leaving the app for good — tear down runtime + service.
            RuntimeForegroundService.stop(this)
            val runnerApp = application as? KaiosRunnerApp
            if (runnerApp != null && runnerApp.activeRuntime === geckoRuntime) {
                runnerApp.clearActiveRuntime()
            } else {
                geckoRuntime?.destroy()
            }
        } else {
            // Home/minimize: the runtime is intentionally kept alive in
            // KaiosRunnerApp.activeRuntime so audio and JS timers keep running. Only the
            // GeckoView and the host reference are released — the session, which is what
            // actually carries the running page, stays open and is re-bound to a fresh view
            // by rebindView() when the user comes back. Keeping the view here pinned this
            // activity, its window and its entire view tree for the whole time the app sat
            // in the background.
            geckoRuntime?.releaseHost()
        }
        geckoRuntime = null
        keyboardHandler = null
        // Drops the manager's IO scope; its "last opened" writes must not outlive this
        // activity. Does not touch the runtime, which the branch above already settled.
        if (::lifecycleManager.isInitialized) lifecycleManager.shutdown()
        statusTimeView?.removeCallbacks(statusUpdater)
        statusTimeView = null
        statusBatteryView = null
        virtualKeyStates.clear()
        super.onDestroy()
    }

    private class VirtualKeyState(val cancel: () -> Unit)

    companion object {
        private const val ROOT_BACK_EXIT_WINDOW_MS = 1_500L
        private const val KEY_LONG_PRESS_MS = 450L
        private const val KEY_REPEAT_MS = 90L
        /**
         * Orientation values a page may lock to. GeckoView hands the delegate an
         * ActivityInfo.SCREEN_ORIENTATION_* constant; anything outside this set is refused
         * rather than passed through to requestedOrientation unchecked.
         */
        private val SUPPORTED_ORIENTATION_LOCKS = setOf(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR,
            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR,
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
        )
        /** Grace period for a page's own screen.orientation.lock() to arrive. */
        private const val LANDSCAPE_FALLBACK_DELAY_MS = 700L
        private const val STATUS_BAR_HEIGHT_DP = 26
        private const val STATUS_UPDATE_INTERVAL_MS = 30_000L
    }
}
