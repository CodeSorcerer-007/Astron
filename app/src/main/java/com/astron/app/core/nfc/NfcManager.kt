package com.astron.app.core.nfc

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.tech.Ndef
import android.os.Build
import android.util.Log
import com.astron.app.core.model.PeerDevice
import com.astron.app.core.model.TransportType
import com.astron.app.core.util.PairingUtils
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets

@Serializable
data class NfcPairingPayload(
    val deviceName: String,
    val hostIp: String,
    val port: Int,
    val sessionToken: String = "",
    val transportType: String = "LAN",
    val hotspotSsid: String? = null,
    val hotspotPass: String? = null,
    val bluetoothMac: String? = null,
    val wifiDirectMac: String? = null,
    val preferredTransport: String = "AUTO",
    val supportedTransports: List<String> = listOf("LAN", "WIFI_DIRECT", "BLUETOOTH", "HOTSPOT")
) {
    fun toPeerDevice(): PeerDevice {
        val resolvedTransport = when (preferredTransport.uppercase()) {
            "WIFI_DIRECT", "P2P" -> TransportType.WIFI_DIRECT
            "BLUETOOTH", "BT" -> TransportType.BLUETOOTH
            "HOTSPOT" -> TransportType.HOTSPOT
            "LAN", "LOCAL_WIFI" -> TransportType.LOCAL_WIFI
            else -> {
                when {
                    !hotspotSsid.isNullOrBlank() && hotspotSsid.startsWith("DIRECT-", ignoreCase = true) -> TransportType.WIFI_DIRECT
                    !hotspotSsid.isNullOrBlank() -> TransportType.HOTSPOT
                    transportType == "P2P" || !wifiDirectMac.isNullOrBlank() -> TransportType.WIFI_DIRECT
                    !bluetoothMac.isNullOrBlank() && hostIp.isBlank() -> TransportType.BLUETOOTH
                    else -> TransportType.LOCAL_WIFI
                }
            }
        }
        return PeerDevice(
            id = if (hostIp.isNotBlank()) "$hostIp:$port" else (bluetoothMac ?: "$deviceName:nfc"),
            name = deviceName,
            hostAddress = hostIp,
            port = port,
            transportType = resolvedTransport,
            model = "NFC Tap Paired",
            isTrusted = true,
            signalStrength = 100,
            hotspotSsid = hotspotSsid,
            hotspotPass = hotspotPass,
            pairingToken = sessionToken.ifBlank { null }
        )
    }

    fun toJson(): String {
        return jsonConfig.encodeToString(this)
    }

    fun toNdefMessage(): NdefMessage {
        val mimeRecord = NdefRecord.createMime(
            MIME_TYPE,
            toJson().toByteArray(StandardCharsets.UTF_8)
        )
        val uriFallbackRecord = NdefRecord.createUri(
            PairingUtils.createPairingQr(
                name = deviceName,
                ip = hostIp,
                port = port,
                hotspotSsid = hotspotSsid,
                hotspotPass = hotspotPass,
                pairingToken = sessionToken.ifBlank { null }
            )
        )
        return NdefMessage(arrayOf(mimeRecord, uriFallbackRecord))
    }

    companion object {
        const val MIME_TYPE = "application/vnd.com.astron.transfer"

        private val jsonConfig = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            isLenient = true
        }

        fun fromJson(jsonStr: String): NfcPairingPayload? {
            return try {
                jsonConfig.decodeFromString<NfcPairingPayload>(jsonStr)
            } catch (_: Throwable) {
                null
            }
        }

        fun fromNdefMessage(message: NdefMessage): NfcPairingPayload? {
            val mimeRecord = message.records?.firstOrNull {
                try {
                    it.toMimeType() == MIME_TYPE || String(it.type, StandardCharsets.UTF_8) == MIME_TYPE
                } catch (_: Throwable) {
                    false
                }
            }
            if (mimeRecord != null) {
                val parsed = try {
                    fromJson(String(mimeRecord.payload, StandardCharsets.UTF_8))
                } catch (_: Throwable) {
                    null
                }
                if (parsed != null) return parsed
            }

            // Fallback: check URI record containing astron://pair?...
            message.records?.forEach { rec ->
                try {
                    val uri = rec.toUri()?.toString()
                    if (uri != null && uri.startsWith("${PairingUtils.SCHEME}://")) {
                        val peer = PairingUtils.parsePairingQr(uri)
                        if (peer != null) {
                            return NfcPairingPayload(
                                deviceName = peer.name,
                                hostIp = peer.hostAddress,
                                port = peer.port,
                                hotspotSsid = peer.hotspotSsid,
                                hotspotPass = peer.hotspotPass
                            )
                        }
                    }
                } catch (_: Throwable) {}
            }
            return null
        }
    }
}

object NfcManager {
    private const val TAG = "NfcManager"

    @Volatile
    var activeHcePayload: NfcPairingPayload? = null
        private set

    fun isNfcAvailable(context: Context): Boolean {
        return try {
            NfcAdapter.getDefaultAdapter(context) != null
        } catch (_: Throwable) {
            false
        }
    }

    fun isNfcEnabled(context: Context): Boolean {
        return try {
            val adapter = NfcAdapter.getDefaultAdapter(context)
            adapter != null && adapter.isEnabled
        } catch (_: Throwable) {
            false
        }
    }

    fun isHceSupported(context: Context): Boolean {
        return try {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)
        } catch (_: Throwable) {
            false
        }
    }

    fun parseIntent(intent: Intent?): NfcPairingPayload? {
        if (intent == null || intent.action != NfcAdapter.ACTION_NDEF_DISCOVERED) {
            return null
        }

        val rawMsgs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, android.os.Parcelable::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)
        } ?: return null

        for (msg in rawMsgs) {
            if (msg is NdefMessage) {
                val payload = NfcPairingPayload.fromNdefMessage(msg)
                if (payload != null) return payload
            }
        }
        return null
    }

    /**
     * Publishes the active receiver pairing payload for NFC Forum Type 4 Tag Host Card Emulation.
     */
    fun setupNdefPush(activity: Activity, payload: NfcPairingPayload) {
        activeHcePayload = payload
        if (isNfcEnabled(activity) && isHceSupported(activity)) {
            Log.d(TAG, "NFC HCE Type-4 Tag active for receiver: ${payload.deviceName}")
        } else {
            Log.d(TAG, "NFC HCE staged (adapter disabled or unavailable on device)")
        }
    }

    /**
     * Clears the active HCE pairing payload when leaving receiver screen.
     */
    fun clearNdefPush(activity: Activity) {
        activeHcePayload = null
    }

    /**
     * Enables NFC Reader Mode on sender screens to automatically read an Astron receiver's
     * HCE Type-4 Tag or NDEF sticker when phones touch back-to-back.
     */
    fun enableReaderMode(activity: Activity, onPayloadRead: (NfcPairingPayload) -> Unit) {
        val adapter = try { NfcAdapter.getDefaultAdapter(activity) } catch (_: Throwable) { null } ?: return
        if (!adapter.isEnabled) return

        val flags = NfcAdapter.FLAG_READER_NFC_A or
                NfcAdapter.FLAG_READER_NFC_B or
                NfcAdapter.FLAG_READER_NFC_F or
                NfcAdapter.FLAG_READER_NFC_V

        try {
            adapter.enableReaderMode(
                activity,
                { tag ->
                    try {
                        val ndef = Ndef.get(tag) ?: return@enableReaderMode
                        ndef.connect()
                        val msg = ndef.ndefMessage ?: ndef.cachedNdefMessage
                        try { ndef.close() } catch (_: Exception) {}
                        if (msg != null) {
                            val parsed = NfcPairingPayload.fromNdefMessage(msg)
                            if (parsed != null) {
                                activity.runOnUiThread { onPayloadRead(parsed) }
                            }
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "NFC tag read error: ${t.message}")
                    }
                },
                flags,
                null
            )
            Log.d(TAG, "NFC Reader Mode enabled for tap-to-pair")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed enabling NFC Reader Mode: ${t.message}")
        }
    }

    fun disableReaderMode(activity: Activity) {
        try {
            NfcAdapter.getDefaultAdapter(activity)?.disableReaderMode(activity)
        } catch (_: Throwable) {}
    }

    /**
     * Negotiates the optimal bidirectional transport between two tapped devices
     * based on local radio capabilities and remote NDEF parameters.
     */
    fun negotiatePreferredTransport(
        localCapabilities: Set<TransportType>,
        remotePayload: NfcPairingPayload
    ): TransportType {
        val requested = when (remotePayload.preferredTransport.uppercase()) {
            "WIFI_DIRECT", "P2P" -> TransportType.WIFI_DIRECT
            "HOTSPOT" -> TransportType.HOTSPOT
            "BLUETOOTH", "BT" -> TransportType.BLUETOOTH
            "LAN", "LOCAL_WIFI" -> TransportType.LOCAL_WIFI
            else -> null
        }
        if (requested != null && localCapabilities.contains(requested)) {
            return requested
        }

        // Priority order: LAN > WIFI_DIRECT > HOTSPOT > BLUETOOTH
        return when {
            localCapabilities.contains(TransportType.LOCAL_WIFI) && remotePayload.hostIp.isNotBlank() -> TransportType.LOCAL_WIFI
            localCapabilities.contains(TransportType.WIFI_DIRECT) && (!remotePayload.wifiDirectMac.isNullOrBlank() || remotePayload.transportType == "P2P" || remotePayload.supportedTransports.contains("WIFI_DIRECT")) -> TransportType.WIFI_DIRECT
            localCapabilities.contains(TransportType.HOTSPOT) && !remotePayload.hotspotSsid.isNullOrBlank() -> TransportType.HOTSPOT
            localCapabilities.contains(TransportType.BLUETOOTH) && !remotePayload.bluetoothMac.isNullOrBlank() -> TransportType.BLUETOOTH
            else -> TransportType.LOCAL_WIFI
        }
    }
}
