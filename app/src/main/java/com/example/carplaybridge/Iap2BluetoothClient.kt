package com.example.carplaybridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.UUID

data class HeadUnitWifiCredentials(
    val ssid: String,
    val passphrase: String?,
    val bssid: String? = null,
    val source: String = "iAP2"
)

class Iap2BluetoothClient(
    private val context: Context
) : Closeable {

    companion object {
        private const val LOG_TAG = "iAP2"

        const val HEAD_UNIT_NAME = "S5"
        const val HEAD_UNIT_MAC = "41:42:00:00:03:33"
        const val HEAD_UNIT_WIFI_BSSID = "a4:1f:12:84:18:8d"

        val IAP2_CARPLAY_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacaff")
        val IAP2_DEVICE_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        val ANDROID_AUTO_UUID: UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66")

        // Standard audio/HID/AA profiles that must NEVER be probed for CarPlay iAP2 RFCOMM
        private val EXCLUDED_PROFILE_UUIDS: Set<UUID> = setOf(
            ANDROID_AUTO_UUID,
            UUID.fromString("00001108-0000-1000-8000-00805f9b34fb"), // HSP
            UUID.fromString("0000110a-0000-1000-8000-00805f9b34fb"), // A2DP Source
            UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb"), // A2DP Sink
            UUID.fromString("0000110c-0000-1000-8000-00805f9b34fb"), // AVRCP Target
            UUID.fromString("0000110e-0000-1000-8000-00805f9b34fb"), // AVRCP Controller
            UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb"), // HFP
            UUID.fromString("0000111f-0000-1000-8000-00805f9b34fb"), // HFP AG
            UUID.fromString("00001124-0000-1000-8000-00805f9b34fb"), // HID
            UUID.fromString("0000112f-0000-1000-8000-00805f9b34fb"), // PBAP
            UUID.fromString("00001200-0000-1000-8000-00805f9b34fb")  // PnP Info
        )

        // iAP2 Detect sequence: FF 55 02 00 EE 10
        val IAP2_DETECT_SEQUENCE = byteArrayOf(
            0xFF.toByte(), 0x55, 0x02, 0x00, 0xEE.toByte(), 0x10
        )

        // iAP2 Link Layer constants
        private const val LINK_START_0 = 0xFF
        private const val LINK_START_1 = 0x5A
        private const val CTRL_SYN = 0x80
        private const val CTRL_ACK = 0x40
        private const val CTRL_EAK = 0x20
        private const val CTRL_RST = 0x10
        private const val CTRL_SLP = 0x08

        private const val SESSION_CONTROL = 0x01

        // iAP2 Control Session message IDs
        private const val MSG_START_IDENTIFICATION = 0x1D00
        private const val MSG_IDENTIFICATION_INFO = 0x1D01
        private const val MSG_IDENTIFICATION_ACCEPTED = 0x1D02
        private const val MSG_IDENTIFICATION_REJECTED = 0x1D03
        private const val MSG_REQUEST_AUTH_CERT = 0xAA00
        private const val MSG_AUTH_CERT = 0xAA01
        private const val MSG_REQUEST_AUTH_CHALLENGE = 0xAA02
        private const val MSG_AUTH_CHALLENGE_RESPONSE = 0xAA03
        private const val MSG_AUTH_FAILED = 0xAA04
        private const val MSG_AUTH_SUCCEEDED = 0xAA05
        private const val MSG_REQUEST_WIFI_INFO = 0x5700
        private const val MSG_WIFI_INFO = 0x5701
        private const val MSG_START_BT_UPDATES = 0x4E01
        private const val MSG_BT_CONNECTION_UPDATE = 0x4E00

        // WPP (Wireless Projection Protocol) RFCOMM message IDs (shared scn=1 on 7090P)
        private const val WPP_START_REQUEST = 1
        private const val WPP_INFO_REQUEST = 2
        private const val WPP_INFO_RESPONSE = 3
        private const val WPP_VERSION_REQUEST = 4
        private const val WPP_VERSION_RESPONSE = 5
        private const val WPP_START_RESPONSE = 7
        private const val WPP_PING_REQUEST = 8
        private const val WPP_PING_RESPONSE = 9

        private val SSID_REGEX = Regex("""carplaywifi_[A-Za-z0-9_\-]{2,20}""", RegexOption.IGNORE_CASE)
    }

    @Volatile
    private var socket: BluetoothSocket? = null
    @Volatile
    private var pendingSocket: BluetoothSocket? = null
    @Volatile
    private var serverSocket: BluetoothServerSocket? = null
    @Volatile
    private var closed: Boolean = false
    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null

    private var localSeq: Int = 1
    private var lastPeerSeq: Int = 0
    private var linkSynced: Boolean = false
    private var iap2Detected: Boolean = false
    private var wppMode: Boolean = false
    private var wppInfoRequested: Boolean = false
    private var extractedSsid: String? = null
    private var extractedPassphrase: String? = null
    private var extractedBssid: String? = null
    private var credentialSource: String = "iAP2"

    /**
     * Queries SDP UUIDs exposed by the head unit (both cached and live via fetchUuidsWithSdp)
     * in case the 7090P exposes a custom SPP or alternate iAP2 channel.
     */
    @SuppressLint("MissingPermission")
    suspend fun querySdpUuids(device: BluetoothDevice, timeoutMs: Long = 5_000L): List<UUID> =
        withContext(Dispatchers.IO) {
            val discovered = LinkedHashSet<UUID>()
            device.uuids?.forEach { parcelUuid ->
                discovered.add(parcelUuid.uuid)
            }
            BridgeLog.i(
                LOG_TAG,
                "Cached SDP UUIDs for ${device.address} (${device.name}): " +
                    if (discovered.isEmpty()) "<none>" else discovered.joinToString()
            )

            val deferred = CompletableDeferred<List<UUID>>()
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    if (intent.action != BluetoothDevice.ACTION_UUID) return
                    val extraDevice: BluetoothDevice? =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }
                    if (extraDevice?.address?.equals(device.address, ignoreCase = true) != true) return

                    val parcelUuids: Array<ParcelUuid>? =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID, ParcelUuid::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
                                ?.mapNotNull { it as? ParcelUuid }
                                ?.toTypedArray()
                        }

                    val liveList = parcelUuids?.map { it.uuid }.orEmpty()
                    BridgeLog.i(
                        LOG_TAG,
                        "Live SDP ACTION_UUID response: " +
                            if (liveList.isEmpty()) "<none>" else liveList.joinToString()
                    )
                    if (!deferred.isCompleted) {
                        deferred.complete(liveList)
                    }
                }
            }

            val filter = IntentFilter(BluetoothDevice.ACTION_UUID)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }

            try {
                val triggered = device.fetchUuidsWithSdp()
                BridgeLog.d(LOG_TAG, "fetchUuidsWithSdp() triggered=$triggered")
                if (triggered) {
                    val liveUuids = withTimeoutOrNull(timeoutMs) { deferred.await() }.orEmpty()
                    discovered.addAll(liveUuids)
                }
            } catch (e: Exception) {
                BridgeLog.w(LOG_TAG, "SDP query warning: ${e.message}")
            } finally {
                runCatching { context.unregisterReceiver(receiver) }
            }

            val ordered = LinkedHashSet<UUID>()
            ordered.add(IAP2_CARPLAY_UUID)
            discovered
                .filterNot { it in EXCLUDED_PROFILE_UUIDS }
                .forEach { ordered.add(it) }
            ordered.add(SPP_UUID)
            BridgeLog.i(LOG_TAG, "Filtered RFCOMM candidate UUIDs (excluding audio/HID/AA): ${ordered.joinToString()}")
            ordered.toList()
        }

    /**
     * Connects via insecure RFCOMM to the 7090P head unit, runs the iAP2 detect + Link SYN/ACK
     * handshake and control message exchange, and returns the discovered SoftAP credentials.
     */
    @SuppressLint("MissingPermission")
    suspend fun bootstrapWifiCredentials(
        macAddress: String = HEAD_UNIT_MAC,
        handshakeTimeoutMs: Long = 18_000L,
        iap2ServerOnly: Boolean = false
    ): HeadUnitWifiCredentials? = withContext(Dispatchers.IO) {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = btManager?.adapter
            ?: throw IOException("BluetoothAdapter is unavailable on this device")

        if (!adapter.isEnabled) {
            throw IOException("Bluetooth is disabled. Enable Bluetooth before starting the bridge.")
        }

        val device = resolveTargetDevice(adapter, macAddress)
        BridgeLog.i(
            LOG_TAG,
            "Target head unit resolved: name=${device.name ?: "unknown"} mac=${device.address} bondState=${device.bondState} mode=${if (iap2ServerOnly) "iAP2-CAFE-SERVER" else "DUAL"}"
        )

        runCatching {
            if (adapter.isDiscovering) {
                adapter.cancelDiscovery()
            }
        }

        val rfcommSocket = connectRfcommSocket(adapter, device, iap2ServerOnly)
        socket = rfcommSocket
        inputStream = rfcommSocket.inputStream
        outputStream = rfcommSocket.outputStream
        localSeq = 1
        lastPeerSeq = 0
        linkSynced = false
        iap2Detected = false
        wppMode = false
        wppInfoRequested = false
        extractedSsid = null
        extractedPassphrase = null
        extractedBssid = null
        credentialSource = "iAP2"

        val isInboundServer = iap2ServerOnly
        BridgeLog.i(
            LOG_TAG,
            "RFCOMM connected to ${rfcommSocket.remoteDevice?.address ?: device.address}. " +
                if (isInboundServer) "Inbound iAP2 CAFE session active — listening for 7090P FF 55 Detect..."
                else "Listening 3.5s for 7090P iAP2/WPP banner before probing..."
        )

        val deadlineMs = System.currentTimeMillis() + handshakeTimeoutMs
        val readBuf = ByteArray(2048)
        val streamBuffer = ByteArrayOutputStream()
        val connectedAtMs = System.currentTimeMillis()
        var wppProbed = false
        var iap2Started = false
        var detectRetryCount = 0
        var lastSendTime = connectedAtMs
        var authRequested = false

        while (currentCoroutineContext().isActive && System.currentTimeMillis() < deadlineMs) {
            val ins = inputStream ?: break
            val available = runCatching { ins.available() }.getOrDefault(0)
            if (available > 0) {
                val read = ins.read(readBuf, 0, available.coerceAtMost(readBuf.size))
                if (read > 0) {
                    val chunk = readBuf.copyOf(read)
                    BridgeLog.i(
                        LOG_TAG,
                        "RX ($read B): ${chunk.toHexString()} | ASCII: ${chunk.toPrintableAscii()}"
                    )
                    streamBuffer.write(chunk)
                    processIncomingBuffer(streamBuffer)

                    if (linkSynced && !authRequested) {
                        authRequested = true
                        BridgeLog.i(LOG_TAG, "iAP2 Link Synced -> starting Device-role Authentication (RequestAuthenticationCertificate 0xAA00)")
                        sendControlMessage(MSG_REQUEST_AUTH_CERT, ByteArray(0), "RequestAuthenticationCertificate")
                    }

                    val ssid = extractedSsid
                    if (ssid != null) {
                        BridgeLog.i(
                            LOG_TAG,
                            "Extracted Wi-Fi credentials from $credentialSource: SSID='$ssid', pass='${extractedPassphrase ?: "<none>"}', bssid='${extractedBssid ?: "<any>"}'"
                        )
                        return@withContext HeadUnitWifiCredentials(
                            ssid = ssid,
                            passphrase = extractedPassphrase,
                            bssid = extractedBssid,
                            source = credentialSource
                        )
                    }
                } else if (read < 0) {
                    BridgeLog.w(LOG_TAG, "RFCOMM stream closed by head unit (EOF)")
                    break
                }
            } else {
                val now = System.currentTimeMillis()
                if (wppMode) {
                    if (extractedSsid == null && now - lastSendTime > 2_000L) {
                        lastSendTime = now
                        BridgeLog.i(LOG_TAG, "WPP active; sending WifiInfoRequest (id=2)")
                        sendWppFrame(WPP_INFO_REQUEST, ByteArray(0), "WifiInfoRequest")
                    }
                } else if (!linkSynced && !iap2Detected) {
                    if (isInboundServer) {
                        if (!iap2Started && now - connectedAtMs >= 2_000L) {
                            iap2Started = true
                            lastSendTime = now
                            BridgeLog.i(LOG_TAG, "Inbound CAFE silent for 2s; sending iAP2 Detect (FF 55 02 00 EE 10)")
                            sendRaw(IAP2_DETECT_SEQUENCE, "iAP2 Detect")
                        } else if (iap2Started && detectRetryCount < 3 && now - lastSendTime >= 2_500L) {
                            detectRetryCount++
                            lastSendTime = now
                            sendRaw(IAP2_DETECT_SEQUENCE, "iAP2 Detect Retry #$detectRetryCount")
                        }
                    } else {
                        // Phase A (at +3.5s): give 7090P time to send unsolicited iAP2/WPP banner, then probe WPP cleanly
                        if (!wppProbed && now - connectedAtMs >= 3_500L) {
                            wppProbed = true
                            lastSendTime = now
                            BridgeLog.i(LOG_TAG, "No unsolicited banner after 3.5s; probing WPP (WifiVersionResponse + WifiInfoRequest)")
                            sendWppFrame(WPP_VERSION_RESPONSE, buildWppVersionResponse(), "WifiVersionResponse")
                            delay(150L)
                            sendWppFrame(WPP_INFO_REQUEST, ByteArray(0), "WifiInfoRequest")
                        } else if (wppProbed && !iap2Started && now - lastSendTime >= 2_500L) {
                            // Phase B (at +6.0s): no WPP response -> send iAP2 Detect
                            iap2Started = true
                            lastSendTime = now
                            BridgeLog.i(LOG_TAG, "No WPP reply; sending iAP2 Detect (FF 55 02 00 EE 10)")
                            sendRaw(IAP2_DETECT_SEQUENCE, "iAP2 Detect")
                        } else if (iap2Started && detectRetryCount < 3 && now - lastSendTime >= 2_500L) {
                            detectRetryCount++
                            lastSendTime = now
                            BridgeLog.i(LOG_TAG, "No link sync yet; sending iAP2 Detect retry #$detectRetryCount")
                            sendRaw(IAP2_DETECT_SEQUENCE, "iAP2 Detect Retry #$detectRetryCount")
                        }
                    }
                }
                delay(60L)
            }
        }

        val finalSsid = extractedSsid
        if (finalSsid != null) {
            HeadUnitWifiCredentials(
                ssid = finalSsid,
                passphrase = extractedPassphrase,
                bssid = extractedBssid,
                source = credentialSource
            )
        } else {
            BridgeLog.w(
                LOG_TAG,
                "iAP2 handshake timed out after ${handshakeTimeoutMs}ms without receiving carplaywifi_XXXX SSID"
            )
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveTargetDevice(adapter: BluetoothAdapter, macAddress: String): BluetoothDevice {
        val bonded = adapter.bondedDevices.orEmpty()
        bonded.firstOrNull { it.address.equals(macAddress, ignoreCase = true) }?.let { return it }
        bonded.firstOrNull {
            it.name?.equals(HEAD_UNIT_NAME, ignoreCase = true) == true ||
                it.name?.startsWith("CAR-XTD-BT", ignoreCase = true) == true
        }?.let {
            BridgeLog.i(LOG_TAG, "Matched bonded device by name '${it.name}': ${it.address}")
            return it
        }
        return adapter.getRemoteDevice(macAddress.uppercase())
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectRfcommSocket(
        adapter: BluetoothAdapter,
        device: BluetoothDevice,
        iap2ServerOnly: Boolean
    ): BluetoothSocket = coroutineScope {
        closed = false
        val winner = CompletableDeferred<BluetoothSocket>()

        // 1. Register iAP2 Mobile Device RFCOMM server (00000000-deca-fade-deca-deafdecacafe)
        //    so the 7090P head unit sees an iPhone-like iAP2 SDP record and can initiate inbound RFCOMM.
        val serverTimeoutMs = if (iap2ServerOnly) 90_000 else 35_000
        val serverJob = launch(Dispatchers.IO) {
            var srv: BluetoothServerSocket? = null
            try {
                srv = adapter.listenUsingRfcommWithServiceRecord("iAP2", IAP2_DEVICE_UUID)
                serverSocket = srv
                BridgeLog.i(
                    LOG_TAG,
                    "Advertising iPhone iAP2 SDP ($IAP2_DEVICE_UUID) and waiting up to ${serverTimeoutMs / 1000}s for 7090P to connect..."
                )
                val accepted = srv.accept(serverTimeoutMs)
                if (accepted != null) {
                    BridgeLog.i(
                        LOG_TAG,
                        "Accepted inbound iAP2 RFCOMM from ${accepted.remoteDevice?.address ?: "unknown"}!"
                    )
                    if (!winner.complete(accepted)) {
                        runCatching { accepted.close() }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (!closed && !winner.isCompleted) {
                    if (iap2ServerOnly) {
                        winner.completeExceptionally(
                            IOException("Timed out waiting for 7090P to dial iAP2 CAFE server: ${e.message}", e)
                        )
                    } else {
                        BridgeLog.d(LOG_TAG, "Inbound iAP2 server listener ended: ${e.message}")
                    }
                }
            } finally {
                runCatching { srv?.close() }
                if (serverSocket === srv) serverSocket = null
            }
        }

        // 2. Unless running pure CAFE Server Mode, also attempt outbound RFCOMM to Accessory UUID (CAFF) on scn=1
        val clientJob = if (!iap2ServerOnly) {
            launch(Dispatchers.IO) {
                val attempts = listOf<Pair<String, () -> BluetoothSocket>>(
                    "secure iAP2 UUID ($IAP2_CARPLAY_UUID)" to {
                        device.createRfcommSocketToServiceRecord(IAP2_CARPLAY_UUID)
                    },
                    "insecure iAP2 UUID ($IAP2_CARPLAY_UUID)" to {
                        device.createInsecureRfcommSocketToServiceRecord(IAP2_CARPLAY_UUID)
                    },
                    "secure RFCOMM channel 1" to {
                        val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                        method.invoke(device, 1) as BluetoothSocket
                    }
                )

                var lastError: Exception? = null
                for ((label, socketFactory) in attempts) {
                    if (closed || winner.isCompleted || !isActive) break

                    var candidate: BluetoothSocket? = null
                    try {
                        BridgeLog.i(LOG_TAG, "Connecting RFCOMM via $label...")
                        candidate = socketFactory()
                        pendingSocket = candidate
                        candidate.connect()
                        if (closed || !isActive) {
                            runCatching { candidate.close() }
                            return@launch
                        }
                        pendingSocket = null
                        BridgeLog.i(LOG_TAG, "RFCOMM connected via $label")
                        if (!winner.complete(candidate)) {
                            runCatching { candidate.close() }
                        }
                        return@launch
                    } catch (ce: CancellationException) {
                        runCatching { candidate?.close() }
                        if (pendingSocket === candidate) pendingSocket = null
                        throw ce
                    } catch (e: Exception) {
                        lastError = e
                        runCatching { candidate?.close() }
                        if (pendingSocket === candidate) pendingSocket = null
                        if (closed || winner.isCompleted || !isActive) return@launch
                        BridgeLog.w(LOG_TAG, "RFCOMM $label failed: ${e.message}")
                        delay(200L)
                    }
                }

                if (!winner.isCompleted) {
                    winner.completeExceptionally(
                        IOException(
                            "RFCOMM iAP2 timed out on ${device.address} (scn=1 did not answer PN/SABME). " +
                                "Toggle Bluetooth off/on or reconnect CAR-XTD-BT_30CE to reset the head unit's RFCOMM multiplexer, " +
                                "and ensure Android Auto is not holding channel 1.",
                            lastError
                        )
                    )
                }
            }
        } else {
            null
        }

        try {
            winner.await()
        } finally {
            serverJob.cancel()
            clientJob?.cancel()
            runCatching { serverSocket?.close() }
            serverSocket = null
            if (!winner.isCompleted) {
                runCatching { pendingSocket?.close() }
                pendingSocket = null
            }
        }
    }

    private fun processIncomingBuffer(buffer: ByteArrayOutputStream) {
        var data = buffer.toByteArray()
        var cursor = 0

        // Also perform a lightweight ASCII credential scan across raw frames for bring-up resilience
        scanRawAsciiForWifiCredentials(data)

        while (cursor < data.size) {
            // Check iAP2 Detect request/ACK: FF 55 02 00 EE 10 (6 bytes)
            if (cursor + 6 <= data.size &&
                (data[cursor].toInt() and 0xFF) == 0xFF &&
                (data[cursor + 1].toInt() and 0xFF) == 0x55 &&
                (data[cursor + 2].toInt() and 0xFF) == 0x02 &&
                (data[cursor + 3].toInt() and 0xFF) == 0x00 &&
                (data[cursor + 4].toInt() and 0xFF) == 0xEE &&
                (data[cursor + 5].toInt() and 0xFF) == 0x10
            ) {
                iap2Detected = true
                linkSynced = false
                BridgeLog.i(LOG_TAG, "Received iAP2 Detect (FF 55 02 00 EE 10) -> echoing Detect ACK to 7090P")
                sendRaw(IAP2_DETECT_SEQUENCE, "iAP2 Detect ACK")
                cursor += 6
                continue
            }

            // Check iAP2 Link Layer packet header: FF 5A [lenHi lenLo] [ctrl] [seq] [ack] [sessionId] [hdrCsum]
            if (cursor + 9 <= data.size &&
                (data[cursor].toInt() and 0xFF) == LINK_START_0 &&
                (data[cursor + 1].toInt() and 0xFF) == LINK_START_1
            ) {
                val packetLen = ((data[cursor + 2].toInt() and 0xFF) shl 8) or
                    (data[cursor + 3].toInt() and 0xFF)
                if (packetLen < 9 || packetLen > 4096) {
                    cursor++
                    continue
                }
                if (cursor + packetLen > data.size) {
                    // Wait for remaining bytes of this packet
                    break
                }

                val packet = data.copyOfRange(cursor, cursor + packetLen)
                handleLinkPacket(packet)
                cursor += packetLen
                continue
            }

            // Check WPP frame header: [u16 BE payloadLen][u16 BE msgId (1..11)][protobuf payload]
            if (cursor + 4 <= data.size) {
                val wppLen = ((data[cursor].toInt() and 0xFF) shl 8) or (data[cursor + 1].toInt() and 0xFF)
                val wppId = ((data[cursor + 2].toInt() and 0xFF) shl 8) or (data[cursor + 3].toInt() and 0xFF)
                if (wppLen in 0..1024 && wppId in 1..11) {
                    if (cursor + 4 + wppLen > data.size) {
                        // Wait for remaining bytes of this WPP frame
                        break
                    }
                    val payload = data.copyOfRange(cursor + 4, cursor + 4 + wppLen)
                    handleWppFrame(wppId, payload)
                    cursor += 4 + wppLen
                    continue
                }
            }

            // Advance until next recognizable frame marker
            cursor++
        }

        buffer.reset()
        if (cursor < data.size) {
            buffer.write(data, cursor, data.size - cursor)
        }
    }

    private fun handleWppFrame(msgId: Int, payload: ByteArray) {
        if (!wppMode) {
            wppMode = true
            BridgeLog.i(
                LOG_TAG,
                "Detected 7090P WPP RFCOMM bootstrap protocol on scn=1 (msgId=$msgId, len=${payload.size}B); switching from iAP2 Detect to WPP credential exchange"
            )
        }
        when (msgId) {
            WPP_VERSION_REQUEST -> {
                BridgeLog.i(LOG_TAG, "WPP RX WifiVersionRequest (${payload.size} B): ${payload.toHexString()}")
                sendWppFrame(WPP_VERSION_RESPONSE, buildWppVersionResponse(), "WifiVersionResponse")
                if (!wppInfoRequested) {
                    wppInfoRequested = true
                    Thread.sleep(150L)
                    sendWppFrame(WPP_INFO_REQUEST, ByteArray(0), "WifiInfoRequest")
                }
            }

            WPP_START_REQUEST -> {
                val fields = parseProtobufStringFields(payload)
                BridgeLog.i(LOG_TAG, "WPP RX WifiStartRequest (${payload.size} B) strings=$fields hex=${payload.toHexString()}")
                // WifiStartResponse: status = 0
                sendWppFrame(WPP_START_RESPONSE, byteArrayOf(0x08, 0x00), "WifiStartResponse")
                if (!wppInfoRequested) {
                    wppInfoRequested = true
                    Thread.sleep(150L)
                    sendWppFrame(WPP_INFO_REQUEST, ByteArray(0), "WifiInfoRequest")
                }
            }

            WPP_INFO_RESPONSE -> {
                val fields = parseProtobufStringFields(payload)
                val ssid = fields[1]?.trim()?.takeIf { it.isNotEmpty() }
                val pass = fields[2]?.takeIf { it.isNotEmpty() }
                val bssid = fields[3]?.trim()?.takeIf { it.isNotEmpty() }
                BridgeLog.i(
                    LOG_TAG,
                    "WPP RX WifiInfoResponse: ssid='$ssid' passLen=${pass?.length ?: 0} bssid='$bssid' hex=${payload.toHexString()}"
                )
                if (ssid != null) {
                    extractedSsid = ssid
                    extractedPassphrase = pass
                    extractedBssid = bssid
                    credentialSource = "WPP"
                }
            }

            WPP_PING_REQUEST -> {
                BridgeLog.d(LOG_TAG, "WPP RX PingRequest -> replying PingResponse")
                sendWppFrame(WPP_PING_RESPONSE, payload, "WifiPingResponse")
            }

            else -> {
                BridgeLog.i(LOG_TAG, "WPP RX msgId=$msgId (${payload.size} B): ${payload.toHexString()} | ASCII: ${payload.toPrintableAscii()}")
            }
        }
    }

    private fun buildWppVersionResponse(): ByteArray {
        val deviceInfo = ByteArrayOutputStream().apply {
            writeProtoString(1, "carplaybridge-7090p")
            writeProtoString(3, "CarPlayBridge")
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            writeProtoVarint(1, 1) // major = 1
            writeProtoVarint(2, 0) // minor = 0
            writeProtoString(3, "CARPLAYBRIDGE1") // device_serial
            writeProtoVarint(4, 0) // status = SUCCESS
            writeProtoVarint(5, 0) // selected_wifi_channel_type = 5 GHz
            writeProtoBytes(6, deviceInfo) // device_info
        }.toByteArray()
    }

    private fun sendWppFrame(msgId: Int, payload: ByteArray, label: String) {
        val frame = ByteArray(4 + payload.size)
        frame[0] = ((payload.size ushr 8) and 0xFF).toByte()
        frame[1] = (payload.size and 0xFF).toByte()
        frame[2] = ((msgId ushr 8) and 0xFF).toByte()
        frame[3] = (msgId and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 4, payload.size)
        sendRaw(frame, "WPP $label (id=$msgId)")
    }

    private fun ByteArrayOutputStream.writeProtoVarint(fieldNum: Int, value: Int) {
        write((fieldNum shl 3) or 0)
        var v = value
        while (true) {
            if ((v and 0x7F.inv()) == 0) {
                write(v and 0x7F)
                break
            }
            write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
    }

    private fun ByteArrayOutputStream.writeProtoBytes(fieldNum: Int, bytes: ByteArray) {
        write((fieldNum shl 3) or 2)
        var len = bytes.size
        while (true) {
            if ((len and 0x7F.inv()) == 0) {
                write(len and 0x7F)
                break
            }
            write((len and 0x7F) or 0x80)
            len = len ushr 7
        }
        write(bytes)
    }

    private fun ByteArrayOutputStream.writeProtoString(fieldNum: Int, value: String) {
        writeProtoBytes(fieldNum, value.toByteArray(StandardCharsets.UTF_8))
    }

    private fun parseProtobufStringFields(data: ByteArray): Map<Int, String> {
        val result = LinkedHashMap<Int, String>()
        var idx = 0
        while (idx < data.size) {
            val (tag, afterTag) = readProtoVarint(data, idx) ?: break
            idx = afterTag
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            when (wireType) {
                0 -> { // varint
                    val (_, afterVal) = readProtoVarint(data, idx) ?: break
                    idx = afterVal
                }
                1 -> idx += 8 // 64-bit
                2 -> { // length-delimited
                    val (lenLong, afterLen) = readProtoVarint(data, idx) ?: break
                    val len = lenLong.toInt()
                    if (len < 0 || afterLen + len > data.size) break
                    result[fieldNum] = String(data, afterLen, len, StandardCharsets.UTF_8)
                    idx = afterLen + len
                }
                5 -> idx += 4 // 32-bit
                else -> break
            }
        }
        return result
    }

    private fun readProtoVarint(data: ByteArray, start: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var idx = start
        while (idx < data.size && shift < 64) {
            val b = data[idx++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result to idx
            shift += 7
        }
        return null
    }

    private fun handleLinkPacket(packet: ByteArray) {
        val ctrl = packet[4].toInt() and 0xFF
        val seq = packet[5].toInt() and 0xFF
        val ack = packet[6].toInt() and 0xFF
        val sessionId = packet[7].toInt() and 0xFF
        val payloadLen = (packet.size - 10).coerceAtLeast(0)
        val payload = if (payloadLen > 0) packet.copyOfRange(9, 9 + payloadLen) else ByteArray(0)

        val flags = buildList {
            if ((ctrl and CTRL_SYN) != 0) add("SYN")
            if ((ctrl and CTRL_ACK) != 0) add("ACK")
            if ((ctrl and CTRL_EAK) != 0) add("EAK")
            if ((ctrl and CTRL_RST) != 0) add("RST")
            if ((ctrl and CTRL_SLP) != 0) add("SLP")
        }.joinToString("+").ifEmpty { "0x%02X".format(ctrl) }

        BridgeLog.i(
            LOG_TAG,
            "Link RX [$flags] seq=$seq ack=$ack sess=$sessionId payload=${payload.size}B hex=${payload.toHexString()}"
        )

        lastPeerSeq = seq

        if ((ctrl and CTRL_SYN) != 0) {
            iap2Detected = true
            if ((ctrl and CTRL_ACK) == 0) {
                // Accessory (7090P) initiated SYN -> echo its negotiated link payload in our SYN+ACK
                BridgeLog.i(LOG_TAG, "Peer initiated iAP2 Link SYN -> replying SYN+ACK (echoing peer params)")
                sendLinkSyn(includeAck = true, peerPayload = payload.takeIf { it.size >= 10 })
            } else {
                // Peer answered our SYN with SYN+ACK -> reply ACK, link is synced
                BridgeLog.i(LOG_TAG, "iAP2 Link SYN+ACK received -> sending final ACK (Link Synced)")
                linkSynced = true
                sendLinkAck(sessionId = 0)
            }
            return
        }

        if ((ctrl and CTRL_ACK) != 0 && payload.isEmpty()) {
            if (!linkSynced) {
                linkSynced = true
                BridgeLog.i(LOG_TAG, "iAP2 Link ACK received -> Link Synced")
            }
            return
        }

        if ((ctrl and CTRL_RST) != 0) {
            BridgeLog.w(LOG_TAG, "Received iAP2 Link RST from head unit")
            linkSynced = false
            return
        }

        if (payload.isNotEmpty()) {
            // Acknowledge received data frame
            sendLinkAck(sessionId = 0)
            parseControlSessionPayload(payload)
        }
    }

    private fun parseControlSessionPayload(payload: ByteArray) {
        var offset = 0
        while (offset + 6 <= payload.size) {
            val s0 = payload[offset].toInt() and 0xFF
            val s1 = payload[offset + 1].toInt() and 0xFF
            if (s0 != 0x40 || s1 != 0x40) {
                offset++
                continue
            }
            val msgLen = ((payload[offset + 2].toInt() and 0xFF) shl 8) or
                (payload[offset + 3].toInt() and 0xFF)
            val msgId = ((payload[offset + 4].toInt() and 0xFF) shl 8) or
                (payload[offset + 5].toInt() and 0xFF)

            if (msgLen < 6 || offset + msgLen > payload.size) {
                BridgeLog.w(LOG_TAG, "Truncated iAP2 control msgId=${"0x%04X".format(msgId)} len=$msgLen avail=${payload.size - offset}")
                break
            }

            val paramBytes = payload.copyOfRange(offset + 6, offset + msgLen)
            val params = parseTlvParameters(paramBytes)
            BridgeLog.i(
                LOG_TAG,
                "Control RX ${controlMessageName(msgId)} (${"0x%04X".format(msgId)}) params=${params.size}"
            )
            params.forEach { (id, value) ->
                val hexPreview = if (value.size > 64) {
                    value.toHexString(0, 64) + "...(${value.size}B)"
                } else {
                    value.toHexString()
                }
                BridgeLog.i(
                    LOG_TAG,
                    "  TLV id=${"0x%04X".format(id)} len=${value.size} hex=$hexPreview ascii='${value.toPrintableAscii(0, value.size.coerceAtMost(80))}'"
                )
            }

            handleControlMessage(msgId, params)
            offset += msgLen
        }
    }

    private fun handleControlMessage(msgId: Int, params: List<Pair<Int, ByteArray>>) {
        when (msgId) {
            MSG_AUTH_CERT -> {
                val certLen = params.firstOrNull { it.first == 0x0000 }?.second?.size ?: 0
                BridgeLog.i(LOG_TAG, "Received 7090P AuthenticationCertificate (0xAA01, certLen=$certLen B) -> sending RequestAuthenticationChallengeResponse (0xAA02)")
                val challenge = ByteArray(20).also { SecureRandom().nextBytes(it) }
                val out = ByteArrayOutputStream()
                writeTlvBytes(out, 0x0000, challenge)
                sendControlMessage(MSG_REQUEST_AUTH_CHALLENGE, out.toByteArray(), "RequestAuthenticationChallengeResponse")
            }
            MSG_AUTH_CHALLENGE_RESPONSE -> {
                val sigLen = params.firstOrNull { it.first == 0x0000 }?.second?.size ?: 0
                BridgeLog.i(LOG_TAG, "Received 7090P AuthenticationChallengeResponse (0xAA03, sigLen=$sigLen B) -> sending AuthenticationSucceeded (0xAA05) + StartIdentification (0x1D00)")
                sendControlMessage(MSG_AUTH_SUCCEEDED, ByteArray(0), "AuthenticationSucceeded")
                sendControlMessage(MSG_START_IDENTIFICATION, ByteArray(0), "StartIdentification")
            }
            MSG_START_IDENTIFICATION -> {
                BridgeLog.i(LOG_TAG, "Head unit sent StartIdentification -> sending IdentificationInformation")
                sendIdentificationInformation()
            }
            MSG_IDENTIFICATION_INFO -> {
                BridgeLog.i(LOG_TAG, "Received 7090P IdentificationInformation (0x1D01) -> sending IdentificationAccepted (0x1D02) + RequestWiFiInformation (0x5700)")
                extractCredentialsFromTlvs(params)
                sendControlMessage(MSG_IDENTIFICATION_ACCEPTED, ByteArray(0), "IdentificationAccepted")
                sendControlMessage(MSG_REQUEST_WIFI_INFO, ByteArray(0), "RequestWiFiInformation")
            }
            MSG_IDENTIFICATION_ACCEPTED -> {
                BridgeLog.i(LOG_TAG, "IdentificationAccepted by head unit -> requesting Wi-Fi info (0x5700)")
                sendControlMessage(MSG_REQUEST_WIFI_INFO, ByteArray(0), "RequestWiFiInformation")
            }
            MSG_WIFI_INFO, MSG_REQUEST_WIFI_INFO -> {
                BridgeLog.i(LOG_TAG, "Received WiFiInformation (0x%04X) -> extracting SSID/passphrase/BSSID".format(msgId))
                // Standard Apple iAP2 WiFiInformation (0x5701) parameter IDs:
                // 0x0000 = RequestStatus (uint8), 0x0001 = WiFiSSID (utf8), 0x0002 = SecurityType,
                // 0x0003 = WiFiPassphrase (utf8), 0x0004 = WiFiBSSID (utf8 or 6B)
                for ((id, raw) in params) {
                    val text = String(raw.dropLastWhile { it == 0.toByte() }.toByteArray(), StandardCharsets.UTF_8).trim()
                    when (id) {
                        0x0001 -> if (text.isNotEmpty()) {
                            extractedSsid = text
                            credentialSource = "iAP2"
                            BridgeLog.i(LOG_TAG, "iAP2 WiFiInformation SSID (0x0001): '$text'")
                        }
                        0x0003 -> if (text.isNotEmpty()) {
                            extractedPassphrase = text
                            BridgeLog.i(LOG_TAG, "iAP2 WiFiInformation Passphrase (0x0003): len=${text.length}")
                        }
                        0x0004 -> if (raw.size == 6) {
                            extractedBssid = raw.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
                            BridgeLog.i(LOG_TAG, "iAP2 WiFiInformation BSSID (0x0004): $extractedBssid")
                        } else if (text.isNotEmpty()) {
                            extractedBssid = text
                            BridgeLog.i(LOG_TAG, "iAP2 WiFiInformation BSSID (0x0004): $extractedBssid")
                        }
                    }
                }
                extractCredentialsFromTlvs(params)
            }
            MSG_REQUEST_AUTH_CERT -> {
                BridgeLog.w(
                    LOG_TAG,
                    "Head unit sent RequestAuthenticationCertificate (0xAA00). Requesting WiFiInfo."
                )
                sendControlMessage(MSG_REQUEST_WIFI_INFO, ByteArray(0), "RequestWiFiInformation")
            }
            MSG_AUTH_SUCCEEDED -> {
                BridgeLog.i(LOG_TAG, "Head unit reported AuthenticationSucceeded (0xAA05) -> sending StartIdentification (0x1D00)")
                sendControlMessage(MSG_START_IDENTIFICATION, ByteArray(0), "StartIdentification")
            }
            else -> {
                extractCredentialsFromTlvs(params)
            }
        }
    }

    private fun extractCredentialsFromTlvs(params: List<Pair<Int, ByteArray>>) {
        val candidateStrings = mutableListOf<Pair<Int, String>>()
        for ((id, raw) in params) {
            val cleaned = raw.dropLastWhile { it == 0.toByte() }.toByteArray()
            if (cleaned.isEmpty()) continue
            val text = String(cleaned, StandardCharsets.UTF_8).trim()
            if (text.all { it.code in 0x20..0x7E }) {
                candidateStrings.add(id to text)
            }
        }

        // 1. Look for explicit carplaywifi_XXXX SSID match
        candidateStrings.forEach { (_, text) ->
            val match = SSID_REGEX.find(text)
            if (match != null) {
                extractedSsid = match.value
                BridgeLog.i(LOG_TAG, "Detected CarPlay SoftAP SSID in TLV: ${match.value}")
            }
        }

        // 2. Look for WPA2 passphrase (8..63 ASCII chars, distinct from SSID and device name)
        if (extractedSsid != null && extractedPassphrase == null) {
            val passCandidate = candidateStrings
                .map { it.second }
                .firstOrNull { value ->
                    value != extractedSsid &&
                        !value.equals(HEAD_UNIT_NAME, ignoreCase = true) &&
                        !value.contains("carplaywifi_", ignoreCase = true) &&
                        value.length in 8..63
                }
            if (passCandidate != null) {
                extractedPassphrase = passCandidate
                BridgeLog.i(LOG_TAG, "Detected WPA2 passphrase candidate in TLV (len=${passCandidate.length})")
            }
        }
    }

    private fun scanRawAsciiForWifiCredentials(data: ByteArray) {
        val ascii = data.toPrintableAscii()
        val ssidMatch = SSID_REGEX.find(ascii)
        if (ssidMatch != null && extractedSsid == null) {
            extractedSsid = ssidMatch.value
            BridgeLog.i(LOG_TAG, "Detected SSID via raw ASCII scan: ${ssidMatch.value}")
        }
    }

    private fun parseTlvParameters(data: ByteArray): List<Pair<Int, ByteArray>> {
        val list = mutableListOf<Pair<Int, ByteArray>>()
        var offset = 0
        while (offset + 4 <= data.size) {
            val paramLen = ((data[offset].toInt() and 0xFF) shl 8) or
                (data[offset + 1].toInt() and 0xFF)
            val paramId = ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)
            if (paramLen < 4 || offset + paramLen > data.size) break
            val value = data.copyOfRange(offset + 4, offset + paramLen)
            list.add(paramId to value)
            offset += paramLen
        }
        return list
    }

    private fun sendLinkSyn(includeAck: Boolean, peerPayload: ByteArray? = null) {
        // Echo the accessory's negotiated Link SYN parameters when replying SYN+ACK
        val synPayload = peerPayload ?: byteArrayOf(
            0x01,       // Link version
            0x05,       // Max num outstanding packets
            0x04, 0x00, // Max received packet length = 1024
            0x03, 0xE8.toByte(), // Retransmission timeout = 1000 ms
            0x00, 0xC8.toByte(), // Cumulative ACK timeout = 200 ms
            0x03,       // Max num retransmissions
            0x01,       // Max cumulative ACKs
            SESSION_CONTROL.toByte(), 0x00, 0x01 // Session ID=1, Type=Control(0), Version=1
        )
        val ctrl = if (includeAck) (CTRL_SYN or CTRL_ACK) else CTRL_SYN
        val ackByte = if (includeAck) lastPeerSeq else 0
        val packet = buildLinkPacket(
            controlByte = ctrl,
            seq = localSeq,
            ack = ackByte,
            sessionId = 0,
            payload = synPayload
        )
        localSeq = (localSeq + 1) and 0xFF
        sendRaw(packet, if (includeAck) "Link SYN+ACK" else "Link SYN")
    }

    private fun sendLinkAck(sessionId: Int) {
        // iAP2 spec: pure ACK (no payload) carries the last transmitted sequence number, NOT a new one
        val ackSeq = (localSeq - 1) and 0xFF
        val packet = buildLinkPacket(
            controlByte = CTRL_ACK,
            seq = ackSeq,
            ack = lastPeerSeq,
            sessionId = sessionId,
            payload = ByteArray(0)
        )
        sendRaw(packet, "Link ACK(seq=$ackSeq ack=$lastPeerSeq)")
    }

    private fun sendIdentificationInformation() {
        val out = ByteArrayOutputStream()
        writeTlvString(out, 0x0000, "CarPlayBridge")
        writeTlvString(out, 0x0001, "AndroidCarPlayBridge")
        writeTlvString(out, 0x0002, "CarPlayBridge")
        writeTlvString(out, 0x0003, "CPB-7090P-0001")
        writeTlvString(out, 0x0004, "1.0.0")
        writeTlvString(out, 0x0005, "1.0.0")
        // MessagesSentByAccessory (0x0006): WiFiInformation (0x5701), RequestWiFiInformation (0x5700)
        writeTlvBytes(out, 0x0006, byteArrayOf(0x57, 0x00, 0x57, 0x01))
        // MessagesReceivedFromDevice (0x0007): WiFiInformation (0x5701), BluetoothConnectionUpdate (0x4E00)
        writeTlvBytes(out, 0x0007, byteArrayOf(0x57, 0x01, 0x4E, 0x00))
        writeTlvBytes(out, 0x0008, byteArrayOf(0x00)) // PowerProvidingCapability = None
        writeTlvString(out, 0x000C, "en")
        writeTlvString(out, 0x000D, "en")

        sendControlMessage(MSG_IDENTIFICATION_INFO, out.toByteArray(), "IdentificationInformation")
    }

    private fun sendControlMessage(messageId: Int, tlvPayload: ByteArray, label: String) {
        val msgLen = 6 + tlvPayload.size
        val ctrlMsg = ByteArray(msgLen)
        ctrlMsg[0] = 0x40
        ctrlMsg[1] = 0x40
        ctrlMsg[2] = ((msgLen ushr 8) and 0xFF).toByte()
        ctrlMsg[3] = (msgLen and 0xFF).toByte()
        ctrlMsg[4] = ((messageId ushr 8) and 0xFF).toByte()
        ctrlMsg[5] = (messageId and 0xFF).toByte()
        System.arraycopy(tlvPayload, 0, ctrlMsg, 6, tlvPayload.size)

        val linkPacket = buildLinkPacket(
            controlByte = CTRL_ACK,
            seq = localSeq,
            ack = lastPeerSeq,
            sessionId = SESSION_CONTROL,
            payload = ctrlMsg
        )
        localSeq = (localSeq + 1) and 0xFF
        sendRaw(linkPacket, "Control $label (0x%04X)".format(messageId))
    }

    private fun buildLinkPacket(
        controlByte: Int,
        seq: Int,
        ack: Int,
        sessionId: Int,
        payload: ByteArray
    ): ByteArray {
        val totalLen = if (payload.isEmpty()) 9 else 9 + payload.size + 1
        val packet = ByteArray(totalLen)
        packet[0] = LINK_START_0.toByte()
        packet[1] = LINK_START_1.toByte()
        packet[2] = ((totalLen ushr 8) and 0xFF).toByte()
        packet[3] = (totalLen and 0xFF).toByte()
        packet[4] = (controlByte and 0xFF).toByte()
        packet[5] = (seq and 0xFF).toByte()
        packet[6] = (ack and 0xFF).toByte()
        packet[7] = (sessionId and 0xFF).toByte()
        packet[8] = iap2Checksum(packet, 0, 8)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, packet, 9, payload.size)
            packet[9 + payload.size] = iap2Checksum(payload, 0, payload.size)
        }
        return packet
    }

    private fun iap2Checksum(data: ByteArray, offset: Int, length: Int): Byte {
        var sum = 0
        for (i in offset until offset + length) {
            sum = (sum + (data[i].toInt() and 0xFF)) and 0xFF
        }
        return ((-sum) and 0xFF).toByte()
    }

    private fun writeTlvString(out: ByteArrayOutputStream, id: Int, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8) + byteArrayOf(0x00)
        writeTlvBytes(out, id, bytes)
    }

    private fun writeTlvBytes(out: ByteArrayOutputStream, id: Int, value: ByteArray) {
        val len = 4 + value.size
        out.write((len ushr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write((id ushr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write(value)
    }

    private fun sendRaw(bytes: ByteArray, description: String) {
        val os = outputStream ?: throw IOException("RFCOMM OutputStream not open")
        BridgeLog.i(LOG_TAG, "TX $description (${bytes.size} B): ${bytes.toHexString()}")
        os.write(bytes)
        os.flush()
    }

    private fun controlMessageName(msgId: Int): String = when (msgId) {
        MSG_START_IDENTIFICATION -> "StartIdentification"
        MSG_IDENTIFICATION_INFO -> "IdentificationInformation"
        MSG_IDENTIFICATION_ACCEPTED -> "IdentificationAccepted"
        MSG_IDENTIFICATION_REJECTED -> "IdentificationRejected"
        MSG_REQUEST_AUTH_CERT -> "RequestAuthenticationCertificate"
        MSG_AUTH_CERT -> "AuthenticationCertificate"
        MSG_REQUEST_AUTH_CHALLENGE -> "RequestAuthenticationChallengeResponse"
        MSG_AUTH_CHALLENGE_RESPONSE -> "AuthenticationChallengeResponse"
        MSG_AUTH_FAILED -> "AuthenticationFailed"
        MSG_AUTH_SUCCEEDED -> "AuthenticationSucceeded"
        MSG_REQUEST_WIFI_INFO -> "RequestWiFiInformation"
        MSG_WIFI_INFO -> "WiFiInformation"
        MSG_START_BT_UPDATES -> "StartBluetoothConnectionUpdates"
        MSG_BT_CONNECTION_UPDATE -> "BluetoothConnectionUpdate"
        else -> "Unknown"
    }

    override fun close() {
        closed = true
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { pendingSocket?.close() }
        pendingSocket = null
        runCatching { inputStream?.close() }
        runCatching { outputStream?.close() }
        runCatching { socket?.close() }
        inputStream = null
        outputStream = null
        socket = null
        linkSynced = false
        wppMode = false
        wppInfoRequested = false
        BridgeLog.i(LOG_TAG, "RFCOMM socket closed")
    }
}
