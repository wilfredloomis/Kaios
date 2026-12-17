package com.kaios.runner.bridge

enum class AllowedOperation(val methodName: String) {
    VIBRATE("vibrate"),
    GET_BATTERY("getBattery"),
    GET_GEOLOCATION("getGeolocation"),
    SEND_NOTIFICATION("sendNotification"),
    GET_STORAGE_INFO("getStorageInfo"),
    GET_DEVICE_INFO("getDeviceInfo"),
    SET_ALARM("setAlarm"),
    CLEAR_ALARM("clearAlarm"),
    TAKE_PHOTO("takePhoto"),
    START_AUDIO_CAPTURE("startAudioCapture"),
    STOP_AUDIO_CAPTURE("stopAudioCapture"),
    GET_AUDIO_CAPTURE_STATUS("getAudioCaptureStatus"),
    GET_MOBILE_CONNECTION_INFO("getMobileConnectionInfo"),
    GET_BLUETOOTH_INFO("getBluetoothInfo"),
    GET_BLUETOOTH_BONDED_DEVICES("getBluetoothBondedDevices"),
    BLUETOOTH_START_DISCOVERY("bluetoothStartDiscovery"),
    BLUETOOTH_STOP_DISCOVERY("bluetoothStopDiscovery"),
    BLUETOOTH_PAIR("bluetoothPair"),
    BLUETOOTH_UNPAIR("bluetoothUnpair"),
    BLUETOOTH_ENABLE("bluetoothEnable"),
    BLUETOOTH_DISABLE("bluetoothDisable"),
    GET_NFC_INFO("getNfcInfo"),
    START_DOWNLOAD("startDownload"),
    LIST_DOWNLOADS("listDownloads"),
    CANCEL_DOWNLOAD("cancelDownload"),
    REMOVE_DOWNLOAD("removeDownload"),
    GET_FM_RADIO_STATE("getFmRadioState"),
    FM_RADIO_ENABLE("fmRadioEnable"),
    FM_RADIO_DISABLE("fmRadioDisable"),
    FM_RADIO_SET_FREQUENCY("fmRadioSetFrequency"),
    FM_RADIO_SEEK("fmRadioSeek"),
    FM_RADIO_CANCEL_SEEK("fmRadioCancelSeek"),
    FM_RADIO_SET_ANTENNA("fmRadioSetAntenna"),
    GET_SETTING("getSetting"),
    SET_SETTING("setSetting"),
    GET_ALL_SETTINGS("getAllSettings"),
    GET_DEFAULT_SETTINGS("getDefaultSettings"),
    GET_EMULATOR_TIME("getEmulatorTime"),
    SET_EMULATOR_TIME("setEmulatorTime"),
    GET_WIFI_INFO("getWifiInfo"),
    WIFI_START_SCAN("wifiStartScan"),
    WIFI_GET_SCAN_RESULTS("wifiGetScanResults"),
    WIFI_CONNECT("wifiConnect"),
    WIFI_DISCONNECT("wifiDisconnect"),
    WIFI_GET_CONFIGURED_NETWORKS("wifiGetConfiguredNetworks"),
    WIFI_FORGET_NETWORK("wifiForgetNetwork"),
    WIFI_ENABLE("wifiEnable"),
    WIFI_DISABLE("wifiDisable"),
    ACTIVITY("activity"),
    GET_CONTACTS("getContacts"),
    ADD_CONTACT("addContact"),
    MAKE_CALL("makeCall"),
    SEND_SMS("sendSms"),
    GET_NETWORK_INFO("getNetworkInfo"),
    SIMULATE_KEY("simulateKey"),
    GET_SCREEN_INFO("getScreenInfo"),
    SET_FAKE_GPS("setFakeGps"),
    SET_FAKE_BATTERY("setFakeBattery"),
    SET_FAKE_NETWORK("setFakeNetwork"),
    GET_CONSOLE_LOG("getConsoleLog"),
    LIST_FILES("listFiles"),
    SAVE_FILE("saveFile"),
    READ_FILE("readFile"),
    DELETE_FILE("deleteFile");

    companion object {
        private val map = entries.associateBy { it.methodName }
        fun fromString(name: String): AllowedOperation? = map[name]
    }
}

data class BridgeRequest(
    val method: String,
    val parameters: Map<String, Any> = emptyMap()
)

data class BridgeResponse(
    val success: Boolean,
    val data: Any? = null,
    val error: String? = null
)
