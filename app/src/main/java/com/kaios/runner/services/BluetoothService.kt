package com.kaios.runner.services

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log

/**
 * Bridges the KaiOS navigator.mozBluetooth API to the Android BluetoothAdapter.
 *
 * Provides device status, discovery, and pairing operations.
 * KaiOS apps use mozBluetooth.getDefaultAdapter() then call methods
 * like startDiscovery(), pair(address), etc.
 */
class BluetoothService(private val context: Context) {

    private val TAG = "BluetoothService"
    private val bluetoothManager: BluetoothManager?
        get() = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    /** Whether Bluetooth hardware is available on this device. */
    val isAvailable: Boolean
        get() = adapter != null

    /** Whether Bluetooth is currently enabled. */
    val isEnabled: Boolean
        get() = adapter?.isEnabled ?: false

    /** Returns the Bluetooth adapter info suitable for the JS bridge. */
    fun getAdapterInfo(): Map<String, Any?> {
        val bt = adapter ?: return mapOf(
            "available" to false,
            "enabled" to false,
            "address" to "",
            "name" to "",
            "discoverable" to false,
            "discovering" to false,
            "state" to "unavailable"
        )
        return mapOf(
            "available" to true,
            "enabled" to bt.isEnabled,
            "address" to (bt.address ?: ""),
            "name" to (bt.name ?: ""),
            "discoverable" to (bt.scanMode != BluetoothAdapter.SCAN_MODE_NONE),
            "discovering" to bt.isDiscovering,
            "state" to when (bt.state) {
                BluetoothAdapter.STATE_ON -> "enabled"
                BluetoothAdapter.STATE_TURNING_ON -> "enabling"
                BluetoothAdapter.STATE_OFF -> "disabled"
                BluetoothAdapter.STATE_TURNING_OFF -> "disabling"
                else -> "unknown"
            }
        )
    }

    /** Returns a list of bonded (paired) devices. */
    fun getBondedDevices(): List<Map<String, Any?>> {
        val bt = adapter ?: return emptyList()
        return bt.bondedDevices?.map { device ->
            mapOf(
                "address" to (device.address ?: ""),
                "name" to (device.name ?: "Unknown"),
                "bonded" to true,
                "type" to deviceTypeString(device.type)
            )
        } ?: emptyList()
    }

    /**
     * Starts Bluetooth discovery (scanning for nearby devices).
     * Returns true if discovery was successfully started.
     */
    fun startDiscovery(): Boolean {
        val bt = adapter ?: return false
        if (!bt.isEnabled) return false
        // Cancel any existing discovery first
        bt.cancelDiscovery()
        return bt.startDiscovery()
    }

    /**
     * Cancels ongoing Bluetooth discovery.
     */
    fun stopDiscovery(): Boolean {
        val bt = adapter ?: return false
        return bt.cancelDiscovery()
    }

    /**
     * Attempts to pair with a remote device by its MAC address.
     */
    fun pairDevice(address: String): Boolean {
        if (!isEnabled) return false
        // createBond on the remote device requires BLUETOOTH_PRIVILEGED or
        // a UX flow on Android. Attempt the programmatic method anyway.
        try {
            val device = adapter?.getRemoteDevice(address) ?: return false
            if (device.bondState == BluetoothDevice.BOND_BONDED) return true
            return device.createBond()
        } catch (e: SecurityException) {
            Log.w(TAG, "Pairing requires BLUETOOTH_PRIVILEGED permission", e)
            return false
        } catch (e: Exception) {
            Log.e(TAG, "Pairing failed", e)
            return false
        }
    }

    /**
     * Removes bonding with a paired device.
     */
    fun unpairDevice(address: String): Boolean {
        if (!isEnabled) return false
        return try {
            val device = adapter?.getRemoteDevice(address) ?: return false
            // removeBond is a hidden API via reflection on most Android versions
            val method = device.javaClass.getMethod("removeBond")
            method.invoke(device) as? Boolean ?: false
        } catch (e: Exception) {
            Log.e(TAG, "Unpairing failed", e)
            false
        }
    }

    /**
     * Makes the device discoverable for a given duration in seconds.
     * Uses Android's BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE.
     */
    fun setDiscoverable(durationSeconds: Int = 120): Boolean {
        // Android 11+ no longer allows programmatic discoverable mode setting
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return false
        }
        return try {
            val bt = adapter ?: return false
            val method = bt.javaClass.getMethod("setScanMode", Int::class.java, Int::class.java)
            method.invoke(bt, BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE, durationSeconds * 1000)
            true
        } catch (e: Exception) {
            Log.e(TAG, "setDiscoverable failed", e)
            false
        }
    }

    /** Attempts to enable Bluetooth. */
    fun enable(): Boolean {
        return try {
            adapter?.enable() ?: false
        } catch (e: Exception) {
            Log.e(TAG, "enable() failed", e)
            false
        }
    }

    /** Attempts to disable Bluetooth. */
    fun disable(): Boolean {
        return try {
            adapter?.disable() ?: false
        } catch (e: Exception) {
            Log.e(TAG, "disable() failed", e)
            false
        }
    }

    private fun deviceTypeString(type: Int): String = when (type) {
        BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classic"
        BluetoothDevice.DEVICE_TYPE_LE -> "le"
        BluetoothDevice.DEVICE_TYPE_DUAL -> "dual"
        else -> "unknown"
    }

    /**
     * Returns the Bluetooth adapter name (device name shown to other devices).
     */
    fun getAdapterName(): String {
        return adapter?.name ?: ""
    }
}
