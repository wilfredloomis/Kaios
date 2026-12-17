package com.kaios.runner.services

import android.Manifest
import android.content.Context
import android.os.Build
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.NetworkRegistrationInfo
import android.telephony.PhoneStateListener
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicReference

/**
 * Exposes device SIM / cellular-network state to KaiOS web apps through the
 * bridge.  Uses Android's [TelephonyManager] and a [PhoneStateListener] to
 * read operator info, signal strength, network type, roaming status, ICC ID,
 * and data-connection state.
 *
 * The service returns snapshots on demand (lazy polling) rather than pushing
 * continuous updates, which is sufficient for the typical KaiOS app that
 * reads "voice" / "data" state once or every few seconds.
 */
class MobileConnectionService(private val context: Context) {

    private val TAG = "MobileConnectionService"

    /** Cache of the last-known signal strength (0–100 scale). */
    private val cachedSignalLevel = AtomicReference(50)

    /** Cache of the last-known signal strength in dBm. */
    private val cachedSignalDbm = AtomicReference(-85)

    private var telephonyManager: TelephonyManager? = null
    private var phoneStateListener: PhoneStateListener? = null

    init {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        telephonyManager = tm
        if (tm != null) startListening()
    }

    /** Registers a [PhoneStateListener] so we always have a fresh signal value. */
    private fun startListening() {
        val tm = telephonyManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+ — use the per-subscription listener approach
            val executor = ContextCompat.getMainExecutor(context)
            phoneStateListener = object : PhoneStateListener(executor) {
                override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                    updateSignalCache(signalStrength)
                }
            }
            tm.listen(phoneStateListener, PhoneStateListener.LISTEN_SIGNAL_STRENGTHS)
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                    updateSignalCache(signalStrength)
                }
            }
            phoneStateListener = listener
            @Suppress("DEPRECATION")
            tm.listen(listener, PhoneStateListener.LISTEN_SIGNAL_STRENGTHS)
        }
    }

    /**
     * Unregisters the [PhoneStateListener].
     *
     * The listener is registered for the lifetime of this service and holds a strong
     * reference from the system's telephony registry back into this object, so without
     * this the service — and the context it was built with — stayed reachable after the
     * runtime that owned it was destroyed. Safe to call more than once.
     */
    fun release() {
        val listener = phoneStateListener ?: return
        phoneStateListener = null
        runCatching {
            @Suppress("DEPRECATION")
            telephonyManager?.listen(listener, PhoneStateListener.LISTEN_NONE)
        }.onFailure { Log.w(TAG, "Failed to unregister phone state listener", it) }
    }

    private fun updateSignalCache(ss: SignalStrength) {
        val level = ss.level.takeIf { it in 0..4 } ?: 2
        // Convert level 0-4 to approximate percentage
        val percent = when (level) { 0 -> 15; 1 -> 35; 2 -> 55; 3 -> 75; else -> 90 }
        cachedSignalLevel.set(percent)

        // Get dBm from cell info if available
        val dbm = try {
            ss.cellSignalStrengths?.firstOrNull()?.let { cellSs ->
                // Different CellSignalStrength subclasses expose different dBm ranges
                cellSs.dbm
            }
        } catch (_: Exception) { null }
        if (dbm != null && dbm > -140 && dbm < 0) {
            cachedSignalDbm.set(dbm)
        }
    }

    /**
     * Returns the current mobile connection state as a Map compatible with the
     * KaiOS mozMobileConnection.voice / .data object contract.
     */
    fun getConnectionInfo(): Map<String, Any> {
        val tm = telephonyManager
        if (tm == null || !hasPhonePermission()) {
            return buildBasicInfo()
        }

        return try {
            val voiceNetwork = getVoiceNetwork(tm)
            val dataNetwork = getDataNetwork(tm)
            val iccInfo = getIccInfo(tm)

            mapOf(
                "voice" to voiceNetwork,
                "data" to dataNetwork,
                "iccId" to (iccInfo["iccId"] ?: ""),
                "iccInfo" to iccInfo,
                "radioTech" to getRadioTech(tm),
                "deviceInfo" to mapOf(
                    "phoneCount" to tm.phoneCount,
                    "dataNetworkType" to getNetworkTypeName(tm.dataNetworkType),
                    "voiceNetworkType" to getNetworkTypeName(tm.voiceNetworkType),
                    "simState" to simStateToString(tm.simState),
                    "hasIccCard" to tm.hasIccCard(),
                    "isNetworkRoaming" to tm.isNetworkRoaming
                ),                "multiSim" to (tm.phoneCount > 1)
        )
        } catch (e: SecurityException) {
            Log.w(TAG, "Phone permission denied", e)
            buildBasicInfo()
        } catch (e: Exception) {
            Log.e(TAG, "Error reading connection info", e)
            buildBasicInfo()
        }
    }

    /**
     * Returns basic info when phone permission is missing — just enough to
     * avoid crashing KaiOS apps that read `navigator.mozMobileConnection`.
     */
    private fun buildBasicInfo(): Map<String, Any> = mapOf(
        "voice" to mapOf(
            "connected" to false,
            "emergencyCallsOnly" to false,
            "roaming" to false,
            "network" to null,
            "type" to "none",
            "state" to "notSearching",
            "signalStrength" to null,
            "relSignalStrength" to 0
        ),
        "data" to mapOf(
            "connected" to false,
            "roaming" to false,
            "network" to null,
            "type" to "none",
            "state" to "notSearching",
            "signalStrength" to null
        ),
        "iccId" to "",
        "iccInfo" to mapOf(
            "mcc" to "",
            "mnc" to "",
            "spn" to "",
            "iccid" to ""
        ),
        "radioTech" to "none",
        "deviceInfo" to mapOf(
            "phoneCount" to 1,
            "dataNetworkType" to "unknown",
            "voiceNetworkType" to "unknown",
            "simState" to if (hasPhonePermission()) simStateToString(
                telephonyManager?.simState ?: TelephonyManager.SIM_STATE_UNKNOWN
            ) else "unknown",
            "hasIccCard" to false,
            "isNetworkRoaming" to false
        ),
        "multiSim" to false
    )

    private fun getVoiceNetwork(tm: TelephonyManager): Map<String, Any?> {
        val operatorName = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                tm.serviceState?.operatorAlphaLong?.toString()
            } else {
                @Suppress("DEPRECATION")
                tm.networkOperatorName
            }
        }.getOrNull() ?: tm.networkOperatorName.takeIf { it.isNotEmpty() }

        val networkType = getNetworkTypeName(tm.voiceNetworkType)
        val connected = tm.simState == TelephonyManager.SIM_STATE_READY &&
            tm.networkOperatorName.isNotEmpty()

        val signalInfo = getSignalInfo()

        return mapOf(
            "connected" to connected,
            // ServiceState.isEmergencyOnly() is not public API; STATE_EMERGENCY_ONLY is.
            "emergencyCallsOnly" to (runCatching {
                tm.serviceState?.state == ServiceState.STATE_EMERGENCY_ONLY
            }.getOrNull() ?: false),
            "roaming" to tm.isNetworkRoaming,
            "network" to if (operatorName.isNullOrEmpty()) null else mapOf(
                "longName" to operatorName,
                "shortName" to (tm.serviceState?.operatorAlphaShort?.toString() ?: operatorName),
                "mcc" to (runCatching {
                    val parts = tm.networkOperator.split("-").firstOrNull()?.take(3)
                    if (parts != null && parts.all { it.isDigit() }) parts else ""
                }.getOrNull() ?: ""),
                "mnc" to (runCatching {
                    val parts = tm.networkOperator.split("-").lastOrNull()
                    if (parts != null && parts.all { it.isDigit() }) parts else ""
                }.getOrNull() ?: ""),
                "state" to if (connected) "available" else "unavailable"
            ),
            "type" to networkType,
            "state" to when {
                tm.simState == TelephonyManager.SIM_STATE_READY && connected -> "registered"
                tm.simState == TelephonyManager.SIM_STATE_READY -> "searching"
                else -> "notSearching"
            },
            "signalStrength" to cachedSignalDbm.get(),
            "relSignalStrength" to cachedSignalLevel.get()
        )
    }

    private fun getDataNetwork(tm: TelephonyManager): Map<String, Any?> {
        val networkType = getNetworkTypeName(tm.dataNetworkType)

        // Determine if data is actually connected.
        // ServiceState.getDataRegistrationState() is hidden API; use the public
        // NetworkRegistrationInfo list (API 30+) and fall back to dataState.
        val dataConnected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                tm.serviceState
                    ?.getNetworkRegistrationInfoList()
                    ?.any { it.domain == NetworkRegistrationInfo.DOMAIN_PS && it.isRegistered }
                    ?: false
            }.getOrNull() ?: (tm.dataState == TelephonyManager.DATA_CONNECTED)
        } else {
            tm.dataState == TelephonyManager.DATA_CONNECTED
        }

        return mapOf(
            "connected" to dataConnected,
            "roaming" to tm.isNetworkRoaming,
            "network" to mapOf(
                "type" to networkType,
                "state" to if (dataConnected) "connected" else "disconnected"
            ),
            "type" to networkType,
            "state" to when {
                dataConnected -> "registered"
                tm.simState == TelephonyManager.SIM_STATE_READY -> "searching"
                else -> "notSearching"
            },
            "signalStrength" to cachedSignalDbm.get(),
            "relSignalStrength" to cachedSignalLevel.get()
        )
    }

    private fun getIccInfo(tm: TelephonyManager): Map<String, String> {
        val iccid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tm.simSerialNumber ?: ""
        } else {
            @Suppress("DEPRECATION")
            tm.simSerialNumber ?: ""
        }

        return mapOf(
            "mcc" to (tm.simOperator?.take(3) ?: ""),
            "mnc" to (tm.simOperator?.drop(3) ?: ""),
            "spn" to (tm.simOperatorName ?: ""),
            "iccid" to iccid,
            "mccName" to getMccName(tm.simOperator?.take(3) ?: ""),
            "networkCountry" to (tm.simCountryIso ?: "")
        )
    }

    private fun getRadioTech(tm: TelephonyManager): String {
        return when (tm.dataNetworkType) {
            TelephonyManager.NETWORK_TYPE_GSM -> "gsm"
            TelephonyManager.NETWORK_TYPE_EDGE -> "edge"
            TelephonyManager.NETWORK_TYPE_UMTS -> "umts"
            TelephonyManager.NETWORK_TYPE_HSDPA,
            TelephonyManager.NETWORK_TYPE_HSUPA,
            TelephonyManager.NETWORK_TYPE_HSPA,
            TelephonyManager.NETWORK_TYPE_HSPAP -> "hspa"
            TelephonyManager.NETWORK_TYPE_CDMA,
            TelephonyManager.NETWORK_TYPE_EVDO_0,
            TelephonyManager.NETWORK_TYPE_EVDO_A,
            TelephonyManager.NETWORK_TYPE_EVDO_B,
            TelephonyManager.NETWORK_TYPE_1xRTT -> "cdma"
            TelephonyManager.NETWORK_TYPE_LTE -> "lte"
            TelephonyManager.NETWORK_TYPE_NR -> "nr"
            else -> "unknown"
        }
    }

    private fun getSignalInfo(): Map<String, Any> {
        return mapOf(
            "dbm" to cachedSignalDbm.get(),
            "level" to cachedSignalLevel.get(),
            "bars" to ((cachedSignalLevel.get() / 25) + 1).coerceIn(1, 4)
        )
    }

    private fun getNetworkTypeName(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_GPRS -> "gprs"
        TelephonyManager.NETWORK_TYPE_EDGE -> "edge"
        TelephonyManager.NETWORK_TYPE_UMTS -> "umts"
        TelephonyManager.NETWORK_TYPE_HSDPA -> "hsdpa"
        TelephonyManager.NETWORK_TYPE_HSUPA -> "hsupa"
        TelephonyManager.NETWORK_TYPE_HSPA -> "hspa"
        TelephonyManager.NETWORK_TYPE_HSPAP -> "hspa+"
        TelephonyManager.NETWORK_TYPE_CDMA -> "cdma"
        TelephonyManager.NETWORK_TYPE_EVDO_0, TelephonyManager.NETWORK_TYPE_EVDO_A,
        TelephonyManager.NETWORK_TYPE_EVDO_B -> "evdo"
        TelephonyManager.NETWORK_TYPE_1xRTT -> "1xrtt"
        TelephonyManager.NETWORK_TYPE_LTE -> "lte"
        TelephonyManager.NETWORK_TYPE_NR -> "nr"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "iwlan"
        else -> "unknown"
    }

    private fun simStateToString(state: Int): String = when (state) {
        TelephonyManager.SIM_STATE_UNKNOWN -> "unknown"
        TelephonyManager.SIM_STATE_ABSENT -> "absent"
        TelephonyManager.SIM_STATE_PIN_REQUIRED -> "pinRequired"
        TelephonyManager.SIM_STATE_PUK_REQUIRED -> "pukRequired"
        TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "networkLocked"
        TelephonyManager.SIM_STATE_READY -> "ready"
        TelephonyManager.SIM_STATE_NOT_READY -> "notReady"
        TelephonyManager.SIM_STATE_PERM_DISABLED -> "permanentlyDisabled"
        TelephonyManager.SIM_STATE_CARD_IO_ERROR -> "cardIoError"
        TelephonyManager.SIM_STATE_CARD_RESTRICTED -> "cardRestricted"
        else -> "unknown"
    }

    private fun getMccName(mcc: String): String = when (mcc) {
        "310", "311", "312", "316" -> "United States"
        "302" -> "Canada"
        "234", "235" -> "United Kingdom"
        "262" -> "Germany"
        "208" -> "France"
        "222" -> "Italy"
        "214" -> "Spain"
        "460" -> "China"
        "440" -> "Japan"
        "250" -> "Russia"
        "724" -> "Brazil"
        "405" -> "India"
        "505" -> "Australia"
        "510" -> "Indonesia"
        "410" -> "Pakistan"
        "419" -> "Kuwait"
        "422" -> "Oman"
        "424" -> "Qatar"
        "420" -> "Saudi Arabia"
        "416" -> "Jordan"
        "415" -> "Lebanon"
        "425" -> "Israel"
        "425" -> "Palestine"
        "602" -> "Egypt"
        "603" -> "Algeria"
        "604" -> "Morocco"
        "605" -> "Tunisia"
        "606" -> "Libya"
        "607" -> "Gambia"
        "608" -> "Senegal"
        "639" -> "Kenya"
        "655" -> "South Africa"
        else -> ""
    }

    private fun hasPhonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
}
