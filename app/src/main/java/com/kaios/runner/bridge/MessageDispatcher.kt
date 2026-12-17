package com.kaios.runner.bridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.kaios.runner.runtime.DebugLogBuffer
import com.kaios.runner.services.BatteryService
import com.kaios.runner.services.LocationService
import com.kaios.runner.services.NotificationService
import com.kaios.runner.services.StorageService
import com.kaios.runner.services.VibrationService
import com.kaios.runner.services.AlarmService
import com.kaios.runner.services.AudioCaptureService
import com.kaios.runner.services.CameraService
import com.kaios.runner.services.ContactsService
import com.kaios.runner.services.DownloadService
import com.kaios.runner.services.FmRadioService
import com.kaios.runner.services.EmulatorClock
import com.kaios.runner.services.MobileConnectionService
import com.kaios.runner.services.BluetoothService
import com.kaios.runner.services.NfcService
import com.kaios.runner.services.SettingsService
import com.kaios.runner.services.WifiService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class MessageDispatcher(private val context: Context) {
    private val TAG = "MessageDispatcher"
    // Core services used on nearly every launch — eagerly constructed.
    private val vibrationService = VibrationService(context)
    private val locationService = LocationService(context)
    private val notificationService = NotificationService(context)
    private val batteryService = BatteryService(context)
    private val storageService = StorageService(context)
    private val alarmService = AlarmService(context)
    private val wifiService = WifiService(context)
    private val downloadService = DownloadService.getInstance(context)
    private val emulatorClock = EmulatorClock(context)

    // Infrequently-used or reflection-heavy services — initialised on first use only.
    private val settingsService by lazy { SettingsService(context) }
    private val bluetoothService by lazy { BluetoothService(context) }
    private val nfcService by lazy { NfcService(context) }
    private val cameraService by lazy { CameraService(context) }
    private val contactsService by lazy { ContactsService(context) }

    // These three hold OS resources for as long as they exist (mic + recorder thread,
    // a registered telephony listener, an open FM tuner), so [release] has to tear them
    // down. They are held as explicit Lazy values rather than `by lazy` properties so
    // that release() can ask isInitialized() instead of constructing — and thereby
    // registering — a service the page never actually used.
    private val audioCaptureServiceLazy = lazy { AudioCaptureService(context) }
    private val audioCaptureService by audioCaptureServiceLazy
    private val mobileConnectionServiceLazy = lazy { MobileConnectionService(context) }
    private val mobileConnectionService by mobileConnectionServiceLazy
    private val fmRadioServiceLazy = lazy { FmRadioService(context) }
    private val fmRadioService by fmRadioServiceLazy

    private var fakeBatteryLevel: Float? = null
    private var fakeBatteryCharging: Boolean? = null
    private var fakeLatitude: Double? = null
    private var fakeLongitude: Double? = null
    private var networkType: String = "wifi"
    private var cameraDir: File? = null
    private var loopbackPort: Int = 0
    private var audioDir: java.io.File? = null

    /** Optional callback to inject key events from the bridge. */
    var keyInjector: ((key: String, phase: String) -> Unit)? = null

    fun setCameraDirectory(dir: File) {
        cameraDir = dir
        cameraService.setPhotoDirectory(File(dir, "camera"))
    }

    fun setAudioDirectory(dir: File) {
        audioDir = dir
        audioCaptureService.setAudioDirectory(File(dir, "audio"))
    }

    fun setLoopbackPort(port: Int) {
        loopbackPort = port
    }

    /**
     * Releases OS resources held by the bridge services. Called when the owning runtime is
     * destroyed; closing the GeckoSession does not reach these.
     *
     * Only services that were actually constructed are touched — the `isInitialized` checks
     * matter because merely reading a lazy service would build it, and building
     * [MobileConnectionService] registers a telephony listener, which is the opposite of
     * what this method is for. Safe to call more than once.
     */
    fun release() {
        keyInjector = null
        if (audioCaptureServiceLazy.isInitialized()) {
            // Stops an in-flight recording, freeing the microphone and the recorder thread.
            runCatching { audioCaptureServiceLazy.value.stopCapture() }
        }
        if (mobileConnectionServiceLazy.isInitialized()) {
            runCatching { mobileConnectionServiceLazy.value.release() }
        }
        if (fmRadioServiceLazy.isInitialized()) {
            runCatching { fmRadioServiceLazy.value.release() }
        }
    }

    fun dispatch(method: String, params: Map<String, Any>): BridgeResponse {
        val operation = AllowedOperation.fromString(method)
        if (operation == null) {
            return BridgeResponse(false, error = "Unknown method: $method")
        }
        return try {
            when (operation) {
                AllowedOperation.VIBRATE -> handleVibrate(params)
                AllowedOperation.GET_BATTERY -> handleGetBattery()
                AllowedOperation.GET_GEOLOCATION -> handleGetGeolocation()
                AllowedOperation.SEND_NOTIFICATION -> handleSendNotification(params)
                AllowedOperation.GET_STORAGE_INFO -> handleGetStorageInfo()
                AllowedOperation.GET_DEVICE_INFO -> handleGetDeviceInfo()
                AllowedOperation.SET_ALARM -> handleSetAlarm(params)
                AllowedOperation.CLEAR_ALARM -> handleClearAlarm(params)
                AllowedOperation.TAKE_PHOTO -> handleTakePhoto()
                AllowedOperation.GET_CONTACTS -> handleGetContacts()
                AllowedOperation.ADD_CONTACT -> handleAddContact(params)
                AllowedOperation.GET_NETWORK_INFO -> handleGetNetworkInfo()
                AllowedOperation.GET_SCREEN_INFO -> handleGetScreenInfo()
                AllowedOperation.SET_FAKE_GPS -> handleSetFakeGps(params)
                AllowedOperation.SET_FAKE_BATTERY -> handleSetFakeBattery(params)
                AllowedOperation.SET_FAKE_NETWORK -> handleSetFakeNetwork(params)
                AllowedOperation.GET_CONSOLE_LOG -> handleGetConsoleLog()
                AllowedOperation.SIMULATE_KEY -> handleSimulateKey(params)
                AllowedOperation.MAKE_CALL -> handleMakeCall(params)
                AllowedOperation.SEND_SMS -> handleSendSms(params)
                AllowedOperation.START_AUDIO_CAPTURE -> handleStartAudioCapture(params)
                AllowedOperation.STOP_AUDIO_CAPTURE -> handleStopAudioCapture()
                AllowedOperation.GET_AUDIO_CAPTURE_STATUS -> handleGetAudioCaptureStatus()
                AllowedOperation.ACTIVITY -> handleActivity(params)
                AllowedOperation.GET_BLUETOOTH_INFO -> handleGetBluetoothInfo()
                AllowedOperation.GET_BLUETOOTH_BONDED_DEVICES -> handleGetBluetoothBondedDevices()
                AllowedOperation.BLUETOOTH_START_DISCOVERY -> handleBluetoothStartDiscovery()
                AllowedOperation.BLUETOOTH_STOP_DISCOVERY -> handleBluetoothStopDiscovery()
                AllowedOperation.BLUETOOTH_PAIR -> handleBluetoothPair(params)
                AllowedOperation.BLUETOOTH_UNPAIR -> handleBluetoothUnpair(params)
                AllowedOperation.BLUETOOTH_ENABLE -> handleBluetoothEnable()
                AllowedOperation.BLUETOOTH_DISABLE -> handleBluetoothDisable()
                AllowedOperation.GET_NFC_INFO -> handleGetNfcInfo()
                AllowedOperation.START_DOWNLOAD -> handleStartDownload(params)
                AllowedOperation.LIST_DOWNLOADS -> handleListDownloads()
                AllowedOperation.CANCEL_DOWNLOAD -> handleCancelDownload(params)
                AllowedOperation.REMOVE_DOWNLOAD -> handleRemoveDownload(params)
                AllowedOperation.GET_FM_RADIO_STATE -> handleGetFmRadioState()
                AllowedOperation.FM_RADIO_ENABLE -> handleFmRadioEnable(params)
                AllowedOperation.FM_RADIO_DISABLE -> handleFmRadioDisable()
                AllowedOperation.FM_RADIO_SET_FREQUENCY -> handleFmRadioSetFrequency(params)
                AllowedOperation.FM_RADIO_SEEK -> handleFmRadioSeek(params)
                AllowedOperation.FM_RADIO_CANCEL_SEEK -> handleFmRadioCancelSeek()
                AllowedOperation.FM_RADIO_SET_ANTENNA -> handleFmRadioSetAntenna(params)
                AllowedOperation.GET_SETTING -> handleGetSetting(params)
                AllowedOperation.SET_SETTING -> handleSetSetting(params)
                AllowedOperation.GET_ALL_SETTINGS -> handleGetAllSettings()
                AllowedOperation.GET_DEFAULT_SETTINGS -> handleGetDefaultSettings()
                AllowedOperation.GET_EMULATOR_TIME -> handleGetEmulatorTime()
                AllowedOperation.SET_EMULATOR_TIME -> handleSetEmulatorTime(params)
                AllowedOperation.GET_WIFI_INFO -> handleGetWifiInfo()
                AllowedOperation.WIFI_START_SCAN -> handleWifiStartScan()
                AllowedOperation.WIFI_GET_SCAN_RESULTS -> handleWifiGetScanResults()
                AllowedOperation.WIFI_CONNECT -> handleWifiConnect(params)
                AllowedOperation.WIFI_DISCONNECT -> handleWifiDisconnect()
                AllowedOperation.WIFI_GET_CONFIGURED_NETWORKS -> handleWifiGetConfiguredNetworks()
                AllowedOperation.WIFI_FORGET_NETWORK -> handleWifiForgetNetwork(params)
                AllowedOperation.WIFI_ENABLE -> handleWifiEnable()
                AllowedOperation.WIFI_DISABLE -> handleWifiDisable()
                AllowedOperation.GET_MOBILE_CONNECTION_INFO -> handleGetMobileConnectionInfo()
                AllowedOperation.LIST_FILES -> handleListFiles(params)
                AllowedOperation.SAVE_FILE -> handleSaveFile(params)
                AllowedOperation.READ_FILE -> handleReadFile(params)
                AllowedOperation.DELETE_FILE -> handleDeleteFile(params)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling $method", e)
            BridgeResponse(false, error = e.message)
        }
    }

    private fun handleVibrate(params: Map<String, Any>): BridgeResponse {
        val duration = (params["duration"] as? Number)?.toLong() ?: 200L
        vibrationService.vibrate(duration)
        return BridgeResponse(true)
    }

    private fun handleGetBattery(): BridgeResponse {
        val level = fakeBatteryLevel ?: batteryService.getLevel()
        val charging = fakeBatteryCharging ?: batteryService.isCharging()
        return BridgeResponse(true, mapOf(
            "level" to level,
            "charging" to charging
        ))
    }

    private fun handleGetGeolocation(): BridgeResponse {
        if (fakeLatitude != null && fakeLongitude != null) {
            return BridgeResponse(true, mapOf(
                "latitude" to fakeLatitude!!,
                "longitude" to fakeLongitude!!,
                "accuracy" to 50.0,
                "altitude" to 0.0,
                "speed" to 0.0,
                "heading" to 0.0
            ))
        }
        // Actively request a fresh location fix instead of stale last-known
        val location = locationService.requestCurrentLocation()
        return if (location != null) {
            BridgeResponse(true, mapOf(
                "latitude" to location.latitude,
                "longitude" to location.longitude,
                "accuracy" to location.accuracy.toDouble(),
                "altitude" to if (location.hasAltitude()) location.altitude else 0.0,
                "speed" to if (location.hasSpeed()) location.speed.toDouble() else 0.0,
                "heading" to if (location.hasBearing()) location.bearing.toDouble() else 0.0
            ))
        } else {
            BridgeResponse(false, error = "Location not available. Ensure GPS is enabled and location permission is granted.")
        }
    }

    private fun handleSendNotification(params: Map<String, Any>): BridgeResponse {
        val title = params["title"] as? String ?: "Notification"
        val body = params["body"] as? String ?: ""
        notificationService.show(title, body)
        return BridgeResponse(true)
    }

    private fun handleGetStorageInfo(): BridgeResponse {
        val info = storageService.getStorageInfo()
        return BridgeResponse(true, info)
    }

    private fun handleGetDeviceInfo(): BridgeResponse {
        return BridgeResponse(true, mapOf(
            "platform" to "Android",
            "manufacturer" to android.os.Build.MANUFACTURER,
            "model" to android.os.Build.MODEL,
            "version" to android.os.Build.VERSION.RELEASE,
            "kaiosCompatibility" to "2.5"
        ))
    }

    private fun handleSetAlarm(params: Map<String, Any>): BridgeResponse {
        val delay = (params["delay"] as? Number)?.toLong() ?: 60000L
        val id = (params["id"] as? String) ?: "alarm_${System.currentTimeMillis()}"
        val dataKeys = listOf("id", "delay", "data")
        val dataPayload = params.filterKeys { it !in dataKeys }
        val dataJson = if (dataPayload.isNotEmpty()) JSONObject(dataPayload).toString() else null
        alarmService.setAlarm(id, delay, dataJson)
        return BridgeResponse(true, mapOf("id" to id))
    }

    private fun handleClearAlarm(params: Map<String, Any>): BridgeResponse {
        val id = params["id"] as? String ?: return BridgeResponse(false, error = "No alarm id")
        alarmService.clearAlarm(id)
        return BridgeResponse(true)
    }

    private fun handleTakePhoto(): BridgeResponse {
        val filename = cameraService.takePhoto()
        return if (filename != null) {
            // Return a URL the web page can fetch to display the photo
            val photoUrl = if (loopbackPort > 0) {
                "http://127.0.0.1:$loopbackPort/__kaios_camera/$filename"
            } else {
                "/__kaios_camera/$filename"
            }
            BridgeResponse(true, mapOf(
                "path" to photoUrl,
                "filename" to filename
            ))
        } else {
            BridgeResponse(false, error = "Camera capture failed. Ensure camera permission is granted.")
        }
    }

    private fun handleGetContacts(): BridgeResponse {
        val contacts = contactsService.getContacts()
        return BridgeResponse(true, mapOf("contacts" to contacts))
    }

    private fun handleAddContact(params: Map<String, Any>): BridgeResponse {
        @Suppress("UNCHECKED_CAST")
        val contactData = params["contact"] as? Map<String, Any>
        if (contactData == null) return BridgeResponse(false, error = "No contact data")
        val success = contactsService.addContact(contactData)
        return BridgeResponse(success)
    }

    private fun handleGetNetworkInfo(): BridgeResponse {
        return BridgeResponse(true, mapOf(
            "type" to networkType,
            "connected" to true
        ))
    }

    private fun handleGetScreenInfo(): BridgeResponse {
        return BridgeResponse(true, mapOf(
            "width" to 240,
            "height" to 320,
            "colorDepth" to 24,
            "orientation" to "portrait-primary"
        ))
    }

    private fun handleSetFakeGps(params: Map<String, Any>): BridgeResponse {
        fakeLatitude = (params["latitude"] as? Number)?.toDouble()
        fakeLongitude = (params["longitude"] as? Number)?.toDouble()
        return BridgeResponse(true)
    }

    private fun handleSetFakeBattery(params: Map<String, Any>): BridgeResponse {
        fakeBatteryLevel = (params["level"] as? Number)?.toFloat()
        fakeBatteryCharging = params["charging"] as? Boolean
        return BridgeResponse(true)
    }

    private fun handleSetFakeNetwork(params: Map<String, Any>): BridgeResponse {
        networkType = params["type"] as? String ?: "wifi"
        return BridgeResponse(true)
    }

    // --- Audio capture bridge operations ---

    private fun handleStartAudioCapture(params: Map<String, Any>): BridgeResponse {
        val result = audioCaptureService.startCapture(params)
        val success = result["success"] as? Boolean ?: false
        return if (success) {
            BridgeResponse(true, result)
        } else {
            BridgeResponse(false, error = (result["error"] as? String) ?: "Failed to start audio capture")
        }
    }

    private fun handleStopAudioCapture(): BridgeResponse {
        val result = audioCaptureService.stopCapture()
        val success = result["success"] as? Boolean ?: false
        return if (success) {
            BridgeResponse(true, result)
        } else {
            BridgeResponse(false, error = (result["error"] as? String) ?: "Failed to stop audio capture")
        }
    }

    private fun handleGetAudioCaptureStatus(): BridgeResponse {
        val status = audioCaptureService.getStatus()
        return BridgeResponse(true, status)
    }

    // --- MozActivity bridge ---
    // Routes KaiOS MozActivity requests to Android intents or native services.
    private fun handleActivity(params: Map<String, Any>): BridgeResponse {
        val name = params["name"] as? String ?: ""
        val data = params["data"] as? Map<String, Any> ?: emptyMap()
        val type = data["type"] as? String ?: ""

        @Suppress("UNCHECKED_CAST")
        return when (name) {
            "pick" -> handlePickActivity(type, data)
            "share" -> handleShareActivity(type, data)
            "open", "view" -> handleOpenActivity(data)
            "dial" -> {
                val number = data["number"] as? String ?: data["url"] as? String ?: ""
                if (number.isNotBlank()) {
                    try {
                        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                        BridgeResponse(true, mapOf("result" to "dialer_opened"))
                    } catch (e: Exception) {
                        BridgeResponse(true, mapOf("result" to "no_dialer"))
                    }
                } else {
                    BridgeResponse(true, mapOf("result" to "no_number"))
                }
            }
            "websms/sendMessage" -> {
                val number = data["number"] as? String ?: ""
                val body = data["body"] as? String ?: ""
                try {
                    val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
                        putExtra("sms_body", body)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    BridgeResponse(true, mapOf("result" to "sms_opened"))
                } catch (e: Exception) {
                    BridgeResponse(true, mapOf("result" to "no_sms_app"))
                }
            }
            "record" -> {
                // Audio/video recording is handled by the audio capture shim
                BridgeResponse(true, mapOf("result" to "recording_started"))
            }
            else -> {
                // Unknown activity — resolve as no-op so the app doesn't hang
                BridgeResponse(true, mapOf("result" to "not_supported"))
            }
        }
    }

    private fun handlePickActivity(type: String, data: Map<String, Any>): BridgeResponse {
        // Contact picker
        if (type.contains("contact", ignoreCase = true)) {
            val contacts = contactsService.getContacts()
            if (contacts.isNotEmpty()) {
                val first = contacts[0]
                @Suppress("UNCHECKED_CAST")
                val contactMap = first as? Map<String, Any>
                return BridgeResponse(true, mapOf(
                    "result" to "success",
                    "contact" to (contactMap ?: mapOf(
                        "name" to "Contact",
                        "tel" to listOf(mapOf("value" to "+1234567890"))
                    ))
                ))
            }
            // Return a synthetic contact so the app flow continues
            return BridgeResponse(true, mapOf(
                "result" to "success",
                "contact" to mapOf(
                    "id" to "1",
                    "name" to listOf(mapOf(
                        "givenName" to "Sample",
                        "familyName" to "Contact"
                    )),
                    "tel" to listOf(mapOf("value" to "+1234567890")),
                    "email" to listOf(mapOf("value" to "sample@example.com"))
                )
            ))
        }

        // Image/photo picker — route to real camera capture
        if (type.contains("image", ignoreCase = true)) {
            val filename = cameraService.takePhoto()
            if (filename != null) {
                return BridgeResponse(true, mapOf(
                    "result" to "success",
                    "blob" to null,
                    "url" to filename,
                    "filename" to filename
                ))
            }
        }

        // Audio pick — currently returns placeholder
        if (type.contains("audio", ignoreCase = true)) {
            return BridgeResponse(true, mapOf(
                "result" to "success",
                "blob" to null,
                "url" to "placeholder_recording.m4a",
                "filename" to "recording.m4a"
            ))
        }

        // Generic pick — return success with empty result
        return BridgeResponse(true, mapOf("result" to "success", "data" to null))
    }

    private fun handleShareActivity(type: String, data: Map<String, Any>): BridgeResponse {
        val shareText = data["text"] as? String ?: data["body"] as? String ?: ""
        val shareUrl = data["url"] as? String ?: ""
        val shareSubject = data["subject"] as? String ?: data["title"] as? String ?: ""

        val mimeType = when {
            type.contains("image", ignoreCase = true) -> "image/*"
            type.contains("audio", ignoreCase = true) -> "audio/*"
            type.contains("video", ignoreCase = true) -> "video/*"
            else -> "text/plain"
        }

        return try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                setType(mimeType)
                putExtra(Intent.EXTRA_TEXT, shareUrl.ifBlank { shareText })
                putExtra(Intent.EXTRA_SUBJECT, shareSubject)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Share via").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            BridgeResponse(true, mapOf("result" to "shared"))
        } catch (e: Exception) {
            BridgeResponse(true, mapOf("result" to "no_share_target"))
        }
    }

    private fun handleOpenActivity(data: Map<String, Any>): BridgeResponse {
        val url = data["url"] as? String ?: data["href"] as? String ?: data["uri"] as? String ?: ""
        if (url.isNotBlank()) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return BridgeResponse(true, mapOf("result" to "opened"))
            } catch (e: Exception) {
                return BridgeResponse(true, mapOf("result" to "no_browser"))
            }
        }
        return BridgeResponse(true, mapOf("result" to "no_url"))
    }

    // --- Bluetooth bridge ---

    private fun handleGetBluetoothInfo(): BridgeResponse {
        val info = bluetoothService.getAdapterInfo()
        return BridgeResponse(true, info)
    }

    private fun handleGetBluetoothBondedDevices(): BridgeResponse {
        val devices = bluetoothService.getBondedDevices()
        return BridgeResponse(true, mapOf("devices" to devices))
    }

    private fun handleBluetoothStartDiscovery(): BridgeResponse {
        val started = bluetoothService.startDiscovery()
        return if (started) {
            BridgeResponse(true)
        } else {
            BridgeResponse(false, error = "Failed to start Bluetooth discovery. Ensure Bluetooth is enabled and BLUETOOTH_SCAN permission is granted.")
        }
    }

    private fun handleBluetoothStopDiscovery(): BridgeResponse {
        bluetoothService.stopDiscovery()
        return BridgeResponse(true)
    }

    private fun handleBluetoothPair(params: Map<String, Any>): BridgeResponse {
        val address = params["address"] as? String
            ?: return BridgeResponse(false, error = "Missing 'address' parameter")
        val success = bluetoothService.pairDevice(address)
        return if (success) {
            BridgeResponse(true, mapOf("paired" to true))
        } else {
            BridgeResponse(false, error = "Pairing with $address failed")
        }
    }

    private fun handleBluetoothUnpair(params: Map<String, Any>): BridgeResponse {
        val address = params["address"] as? String
            ?: return BridgeResponse(false, error = "Missing 'address' parameter")
        val success = bluetoothService.unpairDevice(address)
        return if (success) {
            BridgeResponse(true, mapOf("unpaired" to true))
        } else {
            BridgeResponse(false, error = "Unpairing from $address failed")
        }
    }

    private fun handleBluetoothEnable(): BridgeResponse {
        val success = bluetoothService.enable()
        return if (success) {
            BridgeResponse(true)
        } else {
            BridgeResponse(false, error = "Failed to enable Bluetooth")
        }
    }

    private fun handleBluetoothDisable(): BridgeResponse {
        val success = bluetoothService.disable()
        return if (success) {
            BridgeResponse(true)
        } else {
            BridgeResponse(false, error = "Failed to disable Bluetooth")
        }
    }

    // --- NFC bridge ---

    private fun handleGetNfcInfo(): BridgeResponse {
        val info = nfcService.getNfcInfo()
        return BridgeResponse(true, info)
    }

    // --- Downloads bridge ---

    private fun handleStartDownload(params: Map<String, Any>): BridgeResponse {
        val url = params["url"] as? String
            ?: return BridgeResponse(false, error = "Missing 'url' parameter")
        val name = params["filename"] as? String
        return downloadService.enqueueUrl(url, name).fold(
            onSuccess = { BridgeResponse(true, it.toJson().toMap()) },
            onFailure = { BridgeResponse(false, error = it.message ?: "Download refused") }
        )
    }

    private fun handleListDownloads(): BridgeResponse =
        BridgeResponse(true, mapOf("downloads" to downloadService.list().map { it.toJson().toMap() }))

    private fun handleCancelDownload(params: Map<String, Any>): BridgeResponse {
        val id = (params["id"] as? Number)?.toLong()
            ?: return BridgeResponse(false, error = "Missing 'id' parameter")
        return if (downloadService.cancel(id)) BridgeResponse(true)
        else BridgeResponse(false, error = "No running download with that id")
    }

    private fun handleRemoveDownload(params: Map<String, Any>): BridgeResponse {
        val id = (params["id"] as? Number)?.toLong()
            ?: return BridgeResponse(false, error = "Missing 'id' parameter")
        return if (downloadService.remove(id)) BridgeResponse(true)
        else BridgeResponse(false, error = "No download with that id")
    }

    /** JSONObject does not survive JSONObject.wrap cleanly, so flatten to a plain map. */
    private fun JSONObject.toMap(): Map<String, Any?> = keys().asSequence().associateWith { key ->
        val value = get(key)
        if (value === JSONObject.NULL) null else value
    }

    // --- FM radio bridge ---

    private fun handleGetFmRadioState(): BridgeResponse =
        BridgeResponse(true, fmRadioService.getState())

    private fun handleFmRadioEnable(params: Map<String, Any>): BridgeResponse =
        fmRadioService.enable(params.optDouble("frequency")).toBridgeResponse()

    private fun handleFmRadioDisable(): BridgeResponse =
        BridgeResponse(true, fmRadioService.disable())

    private fun handleFmRadioSetFrequency(params: Map<String, Any>): BridgeResponse =
        fmRadioService.setFrequency(params.optDouble("frequency")).toBridgeResponse()

    private fun handleFmRadioSeek(params: Map<String, Any>): BridgeResponse =
        fmRadioService.seek(params["direction"] as? String).toBridgeResponse()

    private fun handleFmRadioCancelSeek(): BridgeResponse =
        BridgeResponse(true, fmRadioService.cancelSeek())

    private fun handleFmRadioSetAntenna(params: Map<String, Any>): BridgeResponse =
        BridgeResponse(true, fmRadioService.setAntenna(params["mode"] as? String))

    private fun Map<String, Any>.optDouble(key: String): Double? = when (val value = this[key]) {
        is Number -> value.toDouble()
        is String -> value.toDoubleOrNull()
        else -> null
    }

    /**
     * Surfaces the tuner's own failure text to the page, so a KaiOS radio app can show
     * "no FM tuner" or "plug in a headset" rather than a generic error.
     */
    private fun Result<Map<String, Any?>>.toBridgeResponse(): BridgeResponse = fold(
        onSuccess = { BridgeResponse(true, it) },
        onFailure = { BridgeResponse(false, error = it.message ?: "FM radio request failed") }
    )

    // --- Settings bridge ---

    private fun handleGetSetting(params: Map<String, Any>): BridgeResponse {
        val key = params["key"] as? String
            ?: return BridgeResponse(false, error = "Missing 'key' parameter")
        val value = settingsService.getSettingWithDefault(key)
        return BridgeResponse(true, mapOf("key" to key, "value" to value))
    }

    private fun handleSetSetting(params: Map<String, Any>): BridgeResponse {
        val key = params["key"] as? String
            ?: return BridgeResponse(false, error = "Missing 'key' parameter")
        val value = params["value"]
        val success = settingsService.setSetting(key, value)
        return if (success) {
            BridgeResponse(true, mapOf("key" to key, "value" to (value?.toString() ?: "")))
        } else {
            BridgeResponse(false, error = "Failed to set setting: $key")
        }
    }

    private fun handleGetAllSettings(): BridgeResponse {
        val settings = settingsService.getAllSettings()
        return BridgeResponse(true, mapOf("settings" to settings))
    }

    private fun handleGetDefaultSettings(): BridgeResponse {
        val defaults = settingsService.getDefaultSettings()
        return BridgeResponse(true, mapOf("defaults" to defaults))
    }

    private fun handleGetEmulatorTime(): BridgeResponse =
        BridgeResponse(true, mapOf("epochMillis" to emulatorClock.now()))

    private fun handleSetEmulatorTime(params: Map<String, Any>): BridgeResponse {
        val epochMillis = (params["epochMillis"] as? Number)?.toLong()
            ?: return BridgeResponse(false, error = "Missing 'epochMillis' parameter")
        emulatorClock.setTime(epochMillis)
        return BridgeResponse(true, mapOf("epochMillis" to emulatorClock.now()))
    }

    // --- WiFi bridge ---

    private fun handleGetWifiInfo(): BridgeResponse {
        val info = wifiService.getWifiInfo()
        return BridgeResponse(true, info)
    }

    private fun handleWifiStartScan(): BridgeResponse {
        val started = wifiService.startScan()
        return if (started) {
            BridgeResponse(true)
        } else {
            BridgeResponse(false, error = "Failed to start WiFi scan. Ensure location permission is granted.")
        }
    }

    private fun handleWifiGetScanResults(): BridgeResponse {
        val results = wifiService.getScanResults()
        return BridgeResponse(true, mapOf("networks" to results))
    }

    private fun handleWifiConnect(params: Map<String, Any>): BridgeResponse {
        val ssid = params["ssid"] as? String
            ?: return BridgeResponse(false, error = "Missing 'ssid' parameter")
        val password = params["password"] as? String
        val success = wifiService.connectToNetwork(ssid, password)
        return if (success) {
            BridgeResponse(true, mapOf("connected" to true, "ssid" to ssid))
        } else {
            BridgeResponse(false, error = "Failed to connect to $ssid")
        }
    }

    private fun handleWifiDisconnect(): BridgeResponse {
        wifiService.disconnect()
        return BridgeResponse(true)
    }

    private fun handleWifiGetConfiguredNetworks(): BridgeResponse {
        val networks = wifiService.getConfiguredNetworks()
        return BridgeResponse(true, mapOf("networks" to networks))
    }

    private fun handleWifiForgetNetwork(params: Map<String, Any>): BridgeResponse {
        val ssid = params["ssid"] as? String
            ?: return BridgeResponse(false, error = "Missing 'ssid' parameter")
        val success = wifiService.forgetNetwork(ssid)
        return if (success) {
            BridgeResponse(true, mapOf("forgotten" to true, "ssid" to ssid))
        } else {
            BridgeResponse(false, error = "Failed to forget network $ssid")
        }
    }

    private fun handleWifiEnable(): BridgeResponse {
        val success = wifiService.enable()
        return if (success) BridgeResponse(true)
        else BridgeResponse(false, error = "Failed to enable WiFi")
    }

    private fun handleWifiDisable(): BridgeResponse {
        val success = wifiService.disable()
        return if (success) BridgeResponse(true)
        else BridgeResponse(false, error = "Failed to disable WiFi")
    }

    // --- Mobile connection bridge ---

    private fun handleGetMobileConnectionInfo(): BridgeResponse {
        val info = mobileConnectionService.getConnectionInfo()
        return BridgeResponse(true, info)
    }

    // --- Newly implemented bridge operations ---

    private fun handleSimulateKey(params: Map<String, Any>): BridgeResponse {
        val key = params["key"] as? String
            ?: return BridgeResponse(false, error = "Missing 'key' parameter")
        val phase = params["phase"] as? String ?: "tap"
        val injector = keyInjector
        if (injector == null) {
            return BridgeResponse(false, error = "Key injector not available")
        }
        if (phase == "tap") {
            injector(key, "down")
            injector(key, "up")
        } else {
            injector(key, phase)
        }
        return BridgeResponse(true)
    }

    private fun handleMakeCall(params: Map<String, Any>): BridgeResponse {
        val number = params["number"] as? String
            ?: return BridgeResponse(false, error = "Missing 'number' parameter")
        return try {
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            BridgeResponse(true)
        } catch (e: Exception) {
            BridgeResponse(false, error = "Cannot open dialer: ${e.message}")
        }
    }

    private fun handleSendSms(params: Map<String, Any>): BridgeResponse {
        val number = params["number"] as? String ?: ""
        val body = params["body"] as? String ?: params["message"] as? String ?: ""
        return try {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
                putExtra("sms_body", body)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            BridgeResponse(true)
        } catch (e: Exception) {
            BridgeResponse(false, error = "Cannot open SMS app: ${e.message}")
        }
    }

    private fun handleGetConsoleLog(): BridgeResponse {
        // drain() removes returned entries so repeated calls deliver only new logs.
        return BridgeResponse(true, mapOf("logs" to DebugLogBuffer.drain()))
    }

    // --- Storage file I/O operations ---

    private fun handleListFiles(params: Map<String, Any>): BridgeResponse {
        val storageName = params["storageName"] as? String ?: "sdcard"
        val files = storageService.listFiles(storageName)
        return BridgeResponse(true, mapOf("files" to files))
    }

    private fun handleSaveFile(params: Map<String, Any>): BridgeResponse {
        val storageName = params["storageName"] as? String ?: "sdcard"
        val path = params["path"] as? String
            ?: return BridgeResponse(false, error = "Missing 'path' parameter")
        val data = params["data"] as? String
            ?: return BridgeResponse(false, error = "Missing 'data' parameter")
        val isBase64 = params["isBase64"] as? Boolean ?: false
        val savedPath = storageService.saveFile(storageName, path, data, isBase64)
        return if (savedPath != null) {
            BridgeResponse(true, mapOf("path" to savedPath))
        } else {
            BridgeResponse(false, error = "Failed to save file: $path")
        }
    }

    private fun handleReadFile(params: Map<String, Any>): BridgeResponse {
        val storageName = params["storageName"] as? String ?: "sdcard"
        val path = params["path"] as? String
            ?: return BridgeResponse(false, error = "Missing 'path' parameter")
        val fileData = storageService.readFile(storageName, path)
        return if (fileData != null) {
            BridgeResponse(true, fileData)
        } else {
            BridgeResponse(false, error = "File not found: $path")
        }
    }

    private fun handleDeleteFile(params: Map<String, Any>): BridgeResponse {
        val storageName = params["storageName"] as? String ?: "sdcard"
        val path = params["path"] as? String
            ?: return BridgeResponse(false, error = "Missing 'path' parameter")
        val success = storageService.deleteFile(storageName, path)
        return if (success) {
            BridgeResponse(true)
        } else {
            BridgeResponse(false, error = "Failed to delete file: $path")
        }
    }
}
