package com.kaios.runner.services

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.util.Log
import java.lang.reflect.Proxy

/**
 * Bridges the KaiOS `navigator.mozFMRadio` API to a real FM tuner.
 *
 * Android has no public FM radio API. `android.hardware.radio.RadioManager` exists but is
 * a `@SystemApi` guarded by `ACCESS_BROADCAST_RADIO` (signature|privileged), and the vendor
 * paths (Qualcomm's `qcom.fmradio`) live in framework JARs that are only on the classpath
 * of system apps. Both are therefore reached by reflection and both are expected to be
 * unavailable when this app is installed normally.
 *
 * When no tuner can be opened the service says so rather than pretending. That matters for
 * correctness, not just honesty: KaiOS radio apps scan the band by stepping the frequency
 * and keeping every point whose `signalStrength` clears a threshold, so a fabricated
 * constant signal makes a scan "find" a station at all ~205 channel steps.
 */
class FmRadioService(private val context: Context) {

    /** A tuner implementation. Only ever constructed if its backing classes are reachable. */
    private interface Backend {
        val name: String
        val lowerBoundKhz: Int
        val upperBoundKhz: Int
        val spacingKhz: Int
        fun enable(frequencyKhz: Int): Boolean
        fun disable()
        fun setFrequency(frequencyKhz: Int): Boolean
        /** Current tuned frequency in kHz, or null when it cannot be read. */
        fun currentFrequencyKhz(): Int?
        /** Normalized 0.0 - 1.0 signal strength, or null when it cannot be read. */
        fun signalStrength(): Float?
        fun seek(up: Boolean): Boolean
        fun cancelSeek()
        fun close()
    }

    private val audioManager: AudioManager?
        get() = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    @Volatile private var backend: Backend? = null
    @Volatile private var probed = false
    @Volatile private var enabled = false
    @Volatile private var frequencyKhz = DEFAULT_FREQUENCY_KHZ
    @Volatile private var speakerOutput = false
    @Volatile private var unavailableReason: String = "FM tuner has not been probed yet"

    /**
     * FM reception uses the wired headset cable as the antenna, which is why KaiOS radio
     * apps refuse to tune until this reports true. This is the real jack state — no headset
     * means no antenna, exactly as on a feature phone.
     */
    val antennaAvailable: Boolean
        get() = runCatching {
            val devices = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return false
            devices.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
        }.getOrDefault(false)

    /** True when a real tuner was opened. */
    val tunerAvailable: Boolean
        get() = ensureProbed() != null

    fun getState(): Map<String, Any?> {
        val tuner = ensureProbed()
        val liveFrequency = tuner?.currentFrequencyKhz() ?: frequencyKhz
        if (tuner != null) frequencyKhz = liveFrequency
        return mapOf(
            "tunerAvailable" to (tuner != null),
            "backend" to (tuner?.name ?: "none"),
            "unavailableReason" to if (tuner == null) unavailableReason else null,
            "enabled" to (enabled && tuner != null),
            "antennaAvailable" to antennaAvailable,
            "frequency" to khzToMhz(liveFrequency),
            "frequencyLowerBound" to khzToMhz(tuner?.lowerBoundKhz ?: DEFAULT_LOWER_KHZ),
            "frequencyUpperBound" to khzToMhz(tuner?.upperBoundKhz ?: DEFAULT_UPPER_KHZ),
            "channelWidth" to khzToMhz(tuner?.spacingKhz ?: DEFAULT_SPACING_KHZ),
            // Without a tuner there is no signal to report. Reporting 0 rather than a
            // placeholder is what stops a band scan from inventing a station per step.
            "signalStrength" to (if (tuner != null && enabled) tuner.signalStrength() ?: 0f else 0f),
            "speakerEnabled" to speakerOutput
        )
    }

    fun enable(frequencyMhz: Double?): Result<Map<String, Any?>> {
        val tuner = ensureProbed()
            ?: return Result.failure(IllegalStateException(unavailableReason))
        if (!antennaAvailable) {
            return Result.failure(IllegalStateException("Plug in a wired headset: it is the FM antenna"))
        }
        val target = clampKhz(mhzToKhz(frequencyMhz ?: khzToMhz(frequencyKhz)), tuner)
        return runCatching {
            check(tuner.enable(target)) { "The FM tuner refused to start" }
            enabled = true
            frequencyKhz = tuner.currentFrequencyKhz() ?: target
            getState()
        }
    }

    fun disable(): Map<String, Any?> {
        runCatching { ensureProbed()?.disable() }
        enabled = false
        return getState()
    }

    fun setFrequency(frequencyMhz: Double?): Result<Map<String, Any?>> {
        val tuner = ensureProbed()
            ?: return Result.failure(IllegalStateException(unavailableReason))
        if (!enabled) return Result.failure(IllegalStateException("The FM radio is off"))
        val target = clampKhz(mhzToKhz(frequencyMhz ?: return Result.failure(
            IllegalArgumentException("A frequency is required")
        )), tuner)
        return runCatching {
            check(tuner.setFrequency(target)) { "Could not tune to ${khzToMhz(target)} MHz" }
            frequencyKhz = tuner.currentFrequencyKhz() ?: target
            getState()
        }
    }

    fun seek(direction: String?): Result<Map<String, Any?>> {
        val tuner = ensureProbed()
            ?: return Result.failure(IllegalStateException(unavailableReason))
        if (!enabled) return Result.failure(IllegalStateException("The FM radio is off"))
        val up = !direction.equals("down", ignoreCase = true)
        return runCatching {
            check(tuner.seek(up)) { "Seek failed" }
            frequencyKhz = tuner.currentFrequencyKhz() ?: frequencyKhz
            getState()
        }
    }

    fun cancelSeek(): Map<String, Any?> {
        runCatching { ensureProbed()?.cancelSeek() }
        return getState()
    }

    /**
     * Routes FM audio to the loudspeaker or back to the headset. The headset must stay
     * plugged in either way — it is the antenna, not just the output.
     */
    fun setAntenna(mode: String?): Map<String, Any?> {
        speakerOutput = mode.equals("speaker", ignoreCase = true)
        runCatching {
            audioManager?.let { manager ->
                @Suppress("DEPRECATION")
                manager.isSpeakerphoneOn = speakerOutput
            }
        }
        return getState()
    }

    fun release() {
        runCatching { backend?.close() }
        backend = null
        probed = false
        enabled = false
    }

    /** Opens a tuner once and caches the outcome, including the reason for failure. */
    private fun ensureProbed(): Backend? {
        if (probed) return backend
        synchronized(this) {
            if (probed) return backend
            val reasons = mutableListOf<String>()
            val opened = openAospTuner(reasons) ?: openQualcommTuner(reasons)
            if (opened == null) {
                unavailableReason = if (reasons.isEmpty()) {
                    "This device exposes no FM tuner to apps"
                } else {
                    "No FM tuner available: ${reasons.joinToString("; ")}"
                }
                Log.i(TAG, unavailableReason)
            } else {
                Log.i(TAG, "FM tuner opened via ${opened.name}")
            }
            backend = opened
            probed = true
            return opened
        }
    }

    // ---------------------------------------------------------------------------------
    // AOSP broadcast radio HAL (android.hardware.radio.*)
    // ---------------------------------------------------------------------------------

    /**
     * Opens a tuner through the platform's broadcast radio service. Present on AOSP and
     * automotive builds; on a handset this normally fails at the permission check, which
     * is expected and reported rather than swallowed.
     */
    private fun openAospTuner(reasons: MutableList<String>): Backend? {
        return runCatching {
            val managerClass = Class.forName("android.hardware.radio.RadioManager")
            val manager = context.getSystemService(RADIO_SERVICE_NAME)
                ?: return null.also { reasons += "the platform radio service is not registered" }
            if (!managerClass.isInstance(manager)) {
                reasons += "the radio service is not a RadioManager"
                return null
            }

            val modules = ArrayList<Any>()
            val listModules = managerClass.getMethod("listModules", MutableList::class.java)
            val status = listModules.invoke(manager, modules) as? Int ?: -1
            if (status != 0 || modules.isEmpty()) {
                reasons += "the platform reports no broadcast radio modules"
                return null
            }

            // Find a module that actually advertises an FM band.
            val descriptorClass = Class.forName("android.hardware.radio.RadioManager\$BandDescriptor")
            val getType = descriptorClass.getMethod("getType")
            val getLower = descriptorClass.getMethod("getLowerLimit")
            val getUpper = descriptorClass.getMethod("getUpperLimit")
            val getSpacing = descriptorClass.getMethod("getSpacing")

            for (module in modules) {
                val moduleClass = module.javaClass
                val moduleId = moduleClass.getMethod("getId").invoke(module) as? Int ?: continue
                val bands = moduleClass.getMethod("getBands").invoke(module) as? Array<*> ?: continue
                val fmBand = bands.filterNotNull().firstOrNull { band ->
                    val type = getType.invoke(band) as? Int
                    type == BAND_FM || type == BAND_FM_HD
                } ?: continue

                val fmConfigBuilder = Class.forName("android.hardware.radio.RadioManager\$FmBandConfig\$Builder")
                val fmDescriptorClass = Class.forName("android.hardware.radio.RadioManager\$FmBandDescriptor")
                val builder = fmConfigBuilder.getConstructor(fmDescriptorClass).newInstance(fmBand)
                val config = fmConfigBuilder.getMethod("build").invoke(builder)

                val tuner = runCatching {
                    val bandConfigClass = Class.forName("android.hardware.radio.RadioManager\$BandConfig")
                    val callbackClass = Class.forName("android.hardware.radio.RadioTuner\$Callback")
                    val openTuner = managerClass.getMethod(
                        "openTuner",
                        Int::class.javaPrimitiveType,
                        bandConfigClass,
                        Boolean::class.javaPrimitiveType,
                        callbackClass,
                        android.os.Handler::class.java
                    )
                    // RadioTuner.Callback is an abstract class, so it cannot be supplied via
                    // a dynamic Proxy. Null is passed and tuner state is polled instead;
                    // platforms that reject a null callback simply fail this probe.
                    openTuner.invoke(manager, moduleId, config, true, null, null)
                }.getOrNull() ?: continue

                return AospBackend(
                    tuner = tuner,
                    lowerBoundKhz = getLower.invoke(fmBand) as? Int ?: DEFAULT_LOWER_KHZ,
                    upperBoundKhz = getUpper.invoke(fmBand) as? Int ?: DEFAULT_UPPER_KHZ,
                    spacingKhz = getSpacing.invoke(fmBand) as? Int ?: DEFAULT_SPACING_KHZ
                )
            }
            reasons += "no broadcast radio module advertises an FM band"
            null
        }.getOrElse { error ->
            reasons += describe(error, "the platform radio API is not reachable")
            null
        }
    }

    private class AospBackend(
        private val tuner: Any,
        override val lowerBoundKhz: Int,
        override val upperBoundKhz: Int,
        override val spacingKhz: Int
    ) : Backend {
        override val name = "android.hardware.radio"
        private val tunerClass = tuner.javaClass

        override fun enable(frequencyKhz: Int): Boolean {
            setMuted(false)
            return setFrequency(frequencyKhz)
        }

        override fun disable() {
            setMuted(true)
        }

        private fun setMuted(muted: Boolean) {
            runCatching {
                tunerClass.getMethod("setMute", Boolean::class.javaPrimitiveType)
                    .invoke(tuner, muted)
            }
        }

        override fun setFrequency(frequencyKhz: Int): Boolean = runCatching {
            val tune = tunerClass.getMethod(
                "tune", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
            )
            tune.invoke(tuner, frequencyKhz, 0)
            true
        }.getOrDefault(false)

        override fun currentFrequencyKhz(): Int? = programInfo()?.let { info ->
            runCatching { info.javaClass.getMethod("getChannel").invoke(info) as? Int }.getOrNull()
        }

        override fun signalStrength(): Float? = programInfo()?.let { info ->
            runCatching {
                val raw = info.javaClass.getMethod("getSignalStrength").invoke(info) as? Int
                    ?: return@runCatching null
                // The HAL reports dBm-ish values in a platform-defined range; normalize to
                // 0..1 across a usable FM window so a scan threshold behaves sensibly.
                ((raw - SIGNAL_FLOOR).toFloat() / (SIGNAL_CEILING - SIGNAL_FLOOR))
                    .coerceIn(0f, 1f)
            }.getOrNull()
        }

        private fun programInfo(): Any? = runCatching {
            val infoClass = Class.forName("android.hardware.radio.RadioManager\$ProgramInfo")
            val holder = java.lang.reflect.Array.newInstance(infoClass, 1)
            val get = tunerClass.getMethod("getProgramInformation", holder.javaClass)
            val status = get.invoke(tuner, holder) as? Int ?: return@runCatching null
            if (status != 0) null else java.lang.reflect.Array.get(holder, 0)
        }.getOrNull()

        override fun seek(up: Boolean): Boolean = runCatching {
            val scan = tunerClass.getMethod(
                "scan", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
            )
            scan.invoke(tuner, if (up) DIRECTION_UP else DIRECTION_DOWN, true)
            true
        }.getOrDefault(false)

        override fun cancelSeek() {
            runCatching { tunerClass.getMethod("cancel").invoke(tuner) }
        }

        override fun close() {
            runCatching { tunerClass.getMethod("close").invoke(tuner) }
        }

        private companion object {
            const val SIGNAL_FLOOR = -110
            const val SIGNAL_CEILING = -30
        }
    }

    // ---------------------------------------------------------------------------------
    // Qualcomm vendor tuner (qcom.fmradio.*)
    // ---------------------------------------------------------------------------------

    /**
     * Opens Qualcomm's vendor FM receiver. The classes live in a framework JAR that is only
     * on the classpath for system apps, so this succeeds only on a privileged install.
     */
    private fun openQualcommTuner(reasons: MutableList<String>): Backend? {
        return runCatching {
            val receiverClass = Class.forName("qcom.fmradio.FmReceiver")
            val configClass = Class.forName("qcom.fmradio.FmConfig")
            val callbacksClass = Class.forName("qcom.fmradio.FmRxEvCallbacks")

            val config = configClass.getDeclaredConstructor().newInstance()
            configClass.getMethod("setRadioBand", Int::class.javaPrimitiveType)
                .invoke(config, 0)
            configClass.getMethod("setEmphasis", Int::class.javaPrimitiveType)
                .invoke(config, 0)
            configClass.getMethod("setChSpacing", Int::class.javaPrimitiveType)
                .invoke(config, 0)
            configClass.getMethod("setLowerLimit", Int::class.javaPrimitiveType)
                .invoke(config, DEFAULT_LOWER_KHZ)
            configClass.getMethod("setUpperLimit", Int::class.javaPrimitiveType)
                .invoke(config, DEFAULT_UPPER_KHZ)

            // FmRxEvCallbacks is an interface, so a no-op dynamic proxy is enough; the
            // service polls for frequency and RSSI rather than relying on the callbacks.
            val callbacks = Proxy.newProxyInstance(
                callbacksClass.classLoader,
                arrayOf(callbacksClass)
            ) { _, method, _ ->
                when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    else -> null
                }
            }

            val receiver = receiverClass.getDeclaredConstructor().newInstance()
            QualcommBackend(receiver, config, callbacks)
        }.getOrElse { error ->
            reasons += describe(error, "the Qualcomm FM framework is not on the classpath")
            null
        }
    }

    private class QualcommBackend(
        private val receiver: Any,
        private val config: Any,
        private val callbacks: Any
    ) : Backend {
        override val name = "qcom.fmradio"
        override val lowerBoundKhz = DEFAULT_LOWER_KHZ
        override val upperBoundKhz = DEFAULT_UPPER_KHZ
        override val spacingKhz = DEFAULT_SPACING_KHZ
        private val receiverClass = receiver.javaClass

        override fun enable(frequencyKhz: Int): Boolean = runCatching {
            val enable = receiverClass.getMethod(
                "enable", config.javaClass, callbacks.javaClass.interfaces.first()
            )
            val ok = enable.invoke(receiver, config, callbacks) as? Boolean ?: false
            if (ok) setFrequency(frequencyKhz) else false
        }.getOrDefault(false)

        override fun disable() {
            runCatching { receiverClass.getMethod("disable").invoke(receiver) }
        }

        override fun setFrequency(frequencyKhz: Int): Boolean = runCatching {
            receiverClass.getMethod("setStation", Int::class.javaPrimitiveType)
                .invoke(receiver, frequencyKhz) as? Boolean ?: false
        }.getOrDefault(false)

        override fun currentFrequencyKhz(): Int? = runCatching {
            receiverClass.getMethod("getTunedFrequency").invoke(receiver) as? Int
        }.getOrNull()

        override fun signalStrength(): Float? = runCatching {
            val rssi = receiverClass.getMethod("getRssi").invoke(receiver) as? Int
                ?: return@runCatching null
            // Vendor RSSI is reported roughly across -110..-30 dBm.
            ((rssi + 110).toFloat() / 80f).coerceIn(0f, 1f)
        }.getOrNull()

        override fun seek(up: Boolean): Boolean = runCatching {
            receiverClass.getMethod(
                "searchStations",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).invoke(receiver, 0, 0, if (up) 1 else 0) as? Boolean ?: false
        }.getOrDefault(false)

        override fun cancelSeek() {
            runCatching { receiverClass.getMethod("cancelSearch").invoke(receiver) }
        }

        override fun close() = disable()
    }

    private fun clampKhz(value: Int, tuner: Backend): Int {
        val spacing = tuner.spacingKhz.coerceAtLeast(1)
        val bounded = value.coerceIn(tuner.lowerBoundKhz, tuner.upperBoundKhz)
        // Snap onto the channel grid the tuner actually uses.
        val steps = Math.round((bounded - tuner.lowerBoundKhz).toDouble() / spacing).toInt()
        return (tuner.lowerBoundKhz + steps * spacing).coerceIn(tuner.lowerBoundKhz, tuner.upperBoundKhz)
    }

    private fun describe(error: Throwable, fallback: String): String = when (error) {
        is ClassNotFoundException, is NoClassDefFoundError -> fallback
        is SecurityException -> "the app lacks the privileged permission this API requires"
        is NoSuchMethodException -> "the platform radio API has a different shape than expected"
        else -> error.message ?: fallback
    }

    companion object {
        private const val TAG = "FmRadioService"

        /** `Context.RADIO_SERVICE`, which is hidden from the public SDK. */
        private const val RADIO_SERVICE_NAME = "radio"

        private const val BAND_FM = 1
        private const val BAND_FM_HD = 2
        private const val DIRECTION_UP = 0
        private const val DIRECTION_DOWN = 1

        internal const val DEFAULT_LOWER_KHZ = 87_500
        internal const val DEFAULT_UPPER_KHZ = 108_000
        internal const val DEFAULT_SPACING_KHZ = 100
        private const val DEFAULT_FREQUENCY_KHZ = DEFAULT_LOWER_KHZ

        internal fun khzToMhz(khz: Int): Double = Math.round(khz / 100.0) / 10.0

        internal fun mhzToKhz(mhz: Double): Int = Math.round(mhz * 1000.0).toInt()
    }
}
