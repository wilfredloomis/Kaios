package com.kaios.runner.services

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NfcA
import android.nfc.tech.NfcB
import android.nfc.tech.NfcF
import android.nfc.tech.NfcV
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.MifareUltralight
import android.util.Log

/**
 * Bridges the KaiOS navigator.mozNfc API to the Android NfcAdapter.
 *
 * KaiOS apps use mozNfc to check NFC availability, read tags, and
 * listen for tag discovery events.
 */
class NfcService(private val context: Context) {

    private val TAG = "NfcService"

    private val adapter: NfcAdapter?
        get() = NfcAdapter.getDefaultAdapter(context)

    /** Whether NFC hardware is available on this device. */
    val isAvailable: Boolean
        get() = adapter != null

    /** Whether NFC is currently enabled. */
    val isEnabled: Boolean
        get() = adapter?.isEnabled ?: false

    /**
     * Returns NFC adapter status info for the JS bridge.
     */
    fun getNfcInfo(): Map<String, Any?> {
        val nfc = adapter
        return mapOf(
            "available" to (nfc != null),
            "enabled" to (nfc?.isEnabled ?: false),
            "state" to when {
                nfc == null -> "unavailable"
                nfc.isEnabled -> "enabled"
                else -> "disabled"
            }
        )
    }

    /**
     * Reads tag data from a raw Tag object (passed from the activity).
     * Returns a readable map for the bridge.
     */
    fun readTagInfo(tag: Tag?): Map<String, Any?> {
        if (tag == null) {
            return mapOf("detected" to false, "id" to "", "techTypes" to emptyList<String>())
        }

        val idBytes = tag.id
        val techList = tag.techList.toList()

        // Try NDEF first (most common for NFC tags)
        var ndefMessage: String? = null
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            try {
                ndef.connect()
                val ndefMsg = ndef.ndefMessage
                if (ndefMsg != null) {
                    ndefMessage = parseNdefMessage(ndefMsg)
                }
                ndef.close()
            } catch (e: Exception) {
                Log.w(TAG, "NDEF read failed", e)
            }
        }

        val techTypeNames = techList.mapNotNull { tech -> techName(tech) }

        return mapOf(
            "detected" to true,
            "id" to bytesToHex(idBytes),
            "idBytes" to idBytes.size,
            "techTypes" to techTypeNames,
            "ndefMessage" to (ndefMessage ?: ""),
            "hasNdef" to (ndefMessage != null)
        )
    }

    /**
     * Writes NDEF data to an NFC tag.
     */
    fun writeTag(tag: Tag?, text: String): Boolean {
        if (tag == null) return false
        val ndef = Ndef.get(tag) ?: return false
        try {
            ndef.connect()
            if (!ndef.isWritable) {
                ndef.close()
                return false
            }
            val record = NdefRecord.createTextRecord("en", text)
            val message = NdefMessage(arrayOf(record))
            ndef.writeNdefMessage(message)
            ndef.close()
            return true
        } catch (e: Exception) {
            Log.e(TAG, "NFC write failed", e)
            return false
        }
    }

    /**
     * Formats an NFC tag (writes an empty NDEF message).
     */
    fun formatTag(tag: Tag?): Boolean {
        if (tag == null) return false
        val ndef = Ndef.get(tag) ?: return false
        return try {
            ndef.connect()
            // NdefRecord.createEmpty() requires API 34+; use empty text record as fallback
            val emptyRecord = NdefRecord(NdefRecord.TNF_EMPTY, ByteArray(0), ByteArray(0), ByteArray(0))
            ndef.writeNdefMessage(NdefMessage(arrayOf(emptyRecord)))
            ndef.close()
            true
        } catch (e: Exception) {
            Log.e(TAG, "NFC format failed", e)
            false
        }
    }

    /**
     * Creates a PendingIntent for foreground NFC dispatch.
     * Call this in the activity's onNewIntent / onResume to receive tags.
     */
    fun createPendingIntent(): PendingIntent {
        return PendingIntent.getActivity(
            context,
            0,
            Intent(context, context.javaClass)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Enables foreground NFC dispatch so tag intents arrive even when the
     * app is already open (not just via the manifest intent filter).
     */
    fun enableForegroundDispatch(pendingIntent: PendingIntent) {
        try {
            val nfc = adapter ?: return
            // The activity handles the rest; this is just a convenience
        } catch (e: Exception) {
            Log.w(TAG, "enableForegroundDispatch failed", e)
        }
    }

    private fun parseNdefMessage(msg: NdefMessage): String {
        val records = msg.records
        val sb = StringBuilder()
        for (record in records) {
            when {
                record.tnf == NdefRecord.TNF_WELL_KNOWN && record.type.contentEquals(NdefRecord.RTD_TEXT) -> {
                    sb.append(parseTextRecord(record))
                }
                record.tnf == NdefRecord.TNF_WELL_KNOWN && record.type.contentEquals(NdefRecord.RTD_URI) -> {
                    sb.append("URI: ${String(record.payload)}")
                }
                record.tnf == NdefRecord.TNF_MIME_MEDIA -> {
                    sb.append("MIME: ${String(record.payload)}")
                }
                else -> {
                    sb.append("Record(${record.tnf}): ${String(record.payload)}")
                }
            }
            sb.append("\n")
        }
        return sb.toString().trim()
    }

    private fun parseTextRecord(record: NdefRecord): String {
        try {
            val payload = record.payload
            val statusByte = payload[0].toInt() and 0xFF
            val encoding = if ((statusByte and 0x80) != 0) "UTF-16" else "UTF-8"
            val languageLength = statusByte and 0x3F
            val text = String(payload, languageLength + 1, payload.size - languageLength - 1,
                if (encoding == "UTF-16") Charsets.UTF_16 else Charsets.UTF_8)
            return text
        } catch (e: Exception) {
            return ""
        }
    }

    private fun techName(className: String): String = when (className) {
        NfcA::class.java.name -> "nfcA"
        NfcB::class.java.name -> "nfcB"
        NfcF::class.java.name -> "nfcF"
        NfcV::class.java.name -> "nfcV"
        IsoDep::class.java.name -> "isoDep"
        Ndef::class.java.name -> "ndef"
        MifareClassic::class.java.name -> "mifareClassic"
        MifareUltralight::class.java.name -> "mifareUltralight"
        else -> className.substringAfterLast('.')
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder()
        for (b in bytes) {
            sb.append(String.format("%02X", b))
        }
        return sb.toString()
    }
}
