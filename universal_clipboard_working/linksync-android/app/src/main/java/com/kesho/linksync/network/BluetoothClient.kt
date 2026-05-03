package com.kesho.linksync.network

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.util.Log
import com.kesho.linksync.core.db.AppDatabase
import com.kesho.linksync.core.security.IdentityManager
import com.kesho.linksync.core.security.SecureSession
import com.kesho.linksync.features.connectivity.discovery.BleDiscoveryService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID

/**
 * The Bluetooth offline-sync client.
 * Uses RFCOMM sockets to transfer data when Wi-Fi is unavailable.
 */
@SuppressLint("MissingPermission")
class BluetoothClient(
    private val context: android.content.Context,
    private val runtimeSessionId: String,
    private val identityManager: IdentityManager
) {
    private var socket: BluetoothSocket? = null
    private var dataStreamIn: DataInputStream? = null
    private var dataStreamOut: DataOutputStream? = null
    private var secureSession: SecureSession? = null
    private var heartbeatJob: Job? = null
    private var connectJob: Job? = null
    private val writeMutex = Mutex()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _clipboardUpdates = MutableSharedFlow<ClipboardUpdateParams>(
        extraBufferCapacity = 10,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    val clipboardUpdates = _clipboardUpdates.asSharedFlow()

    private val json = Json { 
        ignoreUnknownKeys = true 
        encodeDefaults = true
    }

    private var appDatabase: AppDatabase? = null

    fun setDatabase(db: AppDatabase) {
        appDatabase = db
    }

    private fun getDeviceByMac(macAddress: String): BluetoothDevice? {
        try {
            val bm = context.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
            val adapter = bm?.adapter
            if (adapter == null || !adapter.isEnabled) {
                Log.w("BluetoothClient", "Cannot get device: Bluetooth adapter is null or disabled")
                return null
            }
            return adapter.getRemoteDevice(macAddress)
        } catch (e: Exception) {
            Log.e("BluetoothClient", "Error getting remote device: ${e.message}")
            return null
        }
    }

    suspend fun connectAndPing(macAddress: String) = withContext(Dispatchers.IO) {
        connectJob?.cancel()

        _connectionState.value = ConnectionState.Connecting
        connectJob = scope.launch {
            if (socket != null && socket!!.isConnected) {
                closeSocket()
            }

            secureSession = null
            Log.d("BluetoothClient", "Connecting to $macAddress...")
                try {
                    val device = getDeviceByMac(macAddress) ?: throw Exception("Bluetooth disabled or invalid MAC")
                    
                    Log.d("BluetoothClient", "Opening RFCOMM socket...")
                    
                    // ⚡ FIX: Use insecure socket to bypass Windows SDP discovery failures
                    socket = try {
                        device.createInsecureRfcommSocketToServiceRecord(BleDiscoveryService.LINKSYNC_SERVICE_UUID)
                    } catch (e: Exception) {
                        Log.w("BluetoothClient", "Insecure socket creation failed, trying secure as last resort")
                        device.createRfcommSocketToServiceRecord(BleDiscoveryService.LINKSYNC_SERVICE_UUID)
                    }
                    
                    Log.d("BluetoothClient", "Connecting socket (15s timeout)...")
                    withTimeout(15000) {
                        runInterruptible { 
                            socket?.connect()
                        }
                    }
                    Log.i("BluetoothClient", "✅ Bluetooth RFCOMM socket connected to $macAddress")

                    val inputStream = socket?.inputStream ?: throw Exception("Unreachable inputStream")
                    val outputStream = socket?.outputStream ?: throw Exception("Unreachable outputStream")

                    dataStreamIn = DataInputStream(java.io.BufferedInputStream(inputStream))
                    dataStreamOut = DataOutputStream(java.io.BufferedOutputStream(outputStream))

                    val deviceId = identityManager.getDeviceId()
                    val pingParams = PingParams(
                        device_id = deviceId,
                        device_name = identityManager.getDeviceName(),
                        protocol_version = 1
                    )

                    val pingRequest = JsonRpcRequest(
                        jsonrpc = "2.0",
                        method = "linksync.ping",
                        params = json.encodeToJsonElement(pingParams),
                        id = UUID.randomUUID().toString()
                    )

                    val pingPayloadBytes = json.encodeToString(pingRequest).toByteArray(Charsets.UTF_8)
                    Log.i("BluetoothClient", "📤 Sending ping (id=${pingRequest.id}): ${String(pingPayloadBytes)}")
                    sendPayload(pingPayloadBytes)

                    startHeartbeatLoop(deviceId)

                    // Inner read loop: kept separate so connection errors break only this loop,
                    // not the outer reconnect loop.
                    while (isActive) {
                        try {
                            // 5-minute timeout: a large screenshot (3-7 MB) over a slow RFCOMM
                            // link (~60 KB/s) can take 50-120 s to transfer. The old 60 s limit
                            // fired mid-transfer, closed the socket, and silently dropped the image.
                            val payloadBytes = kotlinx.coroutines.withTimeout(300_000L) { receivePayload() }
                            val responseLine = String(payloadBytes, Charsets.UTF_8)
                            Log.i("BluetoothClient", "📥 Received response: $responseLine")
                            handleServerResponse(responseLine, appDatabase, macAddress)
                        } catch (e: java.io.EOFException) {
                            Log.w("BluetoothClient", "Server closed connection (EOF). Will reconnect.")
                            break // exits inner loop → reconnect delay → outer loop retries
                        } catch (e: java.io.IOException) {
                            Log.w("BluetoothClient", "IO error reading payload: ${e.message}. Will reconnect.")
                            break
                        }
                    }

                } catch (e: Exception) {
                    val msg = e.message ?: "Unknown error"
                    Log.w("BluetoothClient", "Connection attempt failed: $msg")
                    
                    val refinedMsg = if (msg.contains("Service discovery failed")) {
                        "Bluetooth Sync Refused: Please ensure your phone is PAIRED to your PC in Windows Settings."
                    } else if (msg.contains("read failed, socket might closed")) {
                        "Bluetooth Link Reset: Checking if PC LinkSync application is running."
                    } else {
                        "Bluetooth connection failed: $msg"
                    }
                    _connectionState.value = ConnectionState.Error(refinedMsg)
                } finally {
                    closeSocket()
                    
                    // ⚡ FIX: Prevent "sticky" Connected status when Bluetooth is lost or server drops connection
                    if (_connectionState.value is ConnectionState.Connected) {
                        _connectionState.value = ConnectionState.Disconnected
                    }
                    // ⚡ FIX: Add a short delay to prevent radio hammering on rapid failures
                    kotlinx.coroutines.delay(1000L)
                }
        }
    }

    suspend fun securePair(
        macAddress: String,
        pairingToken: String
    ): Result<PairResponseResult> = withContext(Dispatchers.IO) {
        connectJob?.cancel()
        connectJob = null
        closeSocket()

        try {
            _connectionState.value = ConnectionState.Connecting
            val device = getDeviceByMac(macAddress) ?: throw Exception("Bluetooth disabled or invalid MAC")
            
            Log.d("BluetoothClient", "🔄 Attempting INSECURE pairing connection to $macAddress")
            socket = device.createInsecureRfcommSocketToServiceRecord(BleDiscoveryService.LINKSYNC_SERVICE_UUID)
            
            // Allow SDP cache to stabilize
            delay(500)
            
            runInterruptible { socket?.connect() }

            val inputStream = socket?.inputStream ?: throw Exception("Unreachable inputStream")
            val outputStream = socket?.outputStream ?: throw Exception("Unreachable outputStream")

            dataStreamIn = DataInputStream(inputStream)
            dataStreamOut = DataOutputStream(outputStream)

            val pairParams = PairInitParams(
                device_id = identityManager.getDeviceId(),
                device_name = identityManager.getDeviceName(),
                public_key = identityManager.getPublicKeyHex(),
                x_public_key = identityManager.getXPublicKeyBytes().joinToString("") { "%02x".format(it) },
                pairing_token = pairingToken
            )

            val pairRequest = JsonRpcRequest(
                method = "linksync.pair_init",
                params = json.encodeToJsonElement(pairParams),
                id = UUID.randomUUID().toString()
            )

            val payloadBytes = json.encodeToString(pairRequest).toByteArray(Charsets.UTF_8)
            dataStreamOut?.writeInt(payloadBytes.size)
            dataStreamOut?.write(payloadBytes)
            dataStreamOut?.flush()

            val payloadLength = kotlinx.coroutines.withTimeout(15000) { runInterruptible { dataStreamIn?.readInt() } }
                ?: throw Exception("Socket disconnected during handshake")

            val responseBytes = ByteArray(payloadLength)
            kotlinx.coroutines.withTimeout(15000) { runInterruptible { dataStreamIn?.readFully(responseBytes) } }
            
            val responseLine = String(responseBytes, Charsets.UTF_8)
            val response = json.decodeFromString<JsonRpcResponse<PairResponseResult>>(responseLine)

            if (response.error != null) {
                val errorMsg = "Pairing rejected: ${response.error.message}"
                _connectionState.value = ConnectionState.Error(errorMsg)
                return@withContext Result.failure(Exception(errorMsg))
            }

            val result = response.result ?: throw Exception("Invalid pairing response")
            if (result.status == "linksync.pair_success") {
                val sharedSecret = identityManager.deriveSharedSecret(hexToBytes(result.x_public_key))
                secureSession = SecureSession(sharedSecret)
                
                startHeartbeatLoop(identityManager.getDeviceId())

                _connectionState.value = ConnectionState.Connected(result.device_name)
                Result.success(result)
            } else {
                Result.failure(Exception("Unknown status: ${result.status}"))
            }

        } catch (e: Exception) {
            e.printStackTrace()
            _connectionState.value = ConnectionState.Error("Pairing failed: ${e.message}")
            closeSocket()
            Result.failure(e)
        }
    }

    /**
     * Parses the incoming JSON-RPC payload from the Windows server.
     * ⚡ FIX: Ported from TcpClient — uses flexible JsonElement parsing instead of
     * rigid PongResult parsing. The old PongResult parse succeeded on clipboard broadcasts
     * (because ignoreUnknownKeys + nullable fields), producing null result/error,
     * which then fell into the error path and killed the BLE session.
     */
    private suspend fun handleServerResponse(responseLine: String, db: AppDatabase?, mac: String?) {
        try {
            // ⚡ OPTIMIZATION: Use a single parsing pass.
            // Check if it's a Request (has method) or Response (has result/error)
            val jsonElement = json.parseToJsonElement(responseLine).jsonObject
            
            if (jsonElement.containsKey("method")) {
                // It's a Request (e.g. linksync.clipboard.update)
                val method = jsonElement["method"]?.jsonPrimitive?.content
                if (method == "linksync.clipboard.update") {
                    val paramsElement = jsonElement["params"]
                    if (paramsElement != null) {
                        try {
                            val params = json.decodeFromJsonElement<ClipboardUpdateParams>(paramsElement)
                            Log.i("BluetoothClient", "📋 Received Clipboard Update (BT): ${params.hash}")
                            scope.launch {
                                _clipboardUpdates.emit(params)
                                Log.v("BluetoothClient", "✅ Emitted BT clipboard update to observers")
                            }
                        } catch (e: Exception) {
                            Log.e("BluetoothClient", "Malformed clipboard params: ${e.message}")
                        }
                    }
                } else {
                    Log.v("BluetoothClient", "Ignoring incoming BT request: $method")
                }
            } else if (jsonElement.containsKey("result") || jsonElement.containsKey("error")) {
                // It's a Response (e.g. Pong or result of an action)
                val genericResponse = try {
                    json.decodeFromString<JsonRpcResponse<JsonElement>>(responseLine)
                } catch (e: Exception) {
                    if (secureSession != null) {
                        Log.e("BluetoothClient", "❌ Decryption valid, but JSON malformed: $responseLine")
                    }
                    throw e
                }
                
                if (genericResponse.error != null) {
                    _connectionState.value = ConnectionState.Error(genericResponse.error.message)
                    return
                }

                val resultElement = genericResponse.result
                val status = resultElement?.jsonObject?.get("status")?.jsonPrimitive?.content

                if (status == "linksync.pong") {
                    val result = json.decodeFromJsonElement<PongResult>(resultElement)
                    processPong(result, db, mac)
                }
            } else {
                Log.w("BluetoothClient", "⚠️ Unrecognized BT message format: ${responseLine.take(100)}")
            }
        } catch (e: Exception) {
            Log.e("BluetoothClient", "Failed to parse BT server response: ${e.message}")
        }
    }

    private suspend fun processPong(result: PongResult, db: AppDatabase?, mac: String?) {
        if (db != null) {
            val trusted = db.deviceDao().getDeviceById(result.device_id)
            if (trusted != null) {
                Log.i("BluetoothClient", "📌 Pinning Check: Device ${result.device_name} is TRUSTED. Resuming session...")
                
                if (secureSession == null) {
                    try {
                        val sharedSecret = identityManager.deriveSharedSecret(hexToBytes(trusted.xPublicKey))
                        secureSession = SecureSession(sharedSecret)
                        Log.i("BluetoothClient", "🔒 Session upgraded via stored keys")
                    } catch (e: Exception) {
                        Log.e("BluetoothClient", "Failed to resume session: ${e.message}")
                    }
                } else if (_connectionState.value !is ConnectionState.Connected) {
                    _connectionState.value = ConnectionState.Connected(result.device_name)
                }
                
                if (mac != null) {
                    db.deviceDao().insertDevice(trusted.copy(
                        lastSeen = System.currentTimeMillis(),
                        connectionType = "Bluetooth"
                    ))
                    Log.d("BluetoothClient", "📍 Updated last seen for BT device: $mac")
                }
            } else {
                Log.w("BluetoothClient", "⚠️ Device ${result.device_name} is NOT trusted. Plain session only.")
            }
        }
        
        _connectionState.value = ConnectionState.Connected(result.device_name)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val cleanHex = if (hex.startsWith("0x")) hex.substring(2) else hex
        if (cleanHex.length % 2 != 0) {
            throw IllegalArgumentException("Hex string must have an even length")
        }
        
        val result = ByteArray(cleanHex.length / 2)
        for (i in result.indices) {
            val high = Character.digit(cleanHex[i * 2], 16)
            val low = Character.digit(cleanHex[i * 2 + 1], 16)
            result[i] = ((high shl 4) or low).toByte()
        }
        return result
    }

    // ⚡ FIX: writeMutex prevents heartbeat and clipboard writes from interleaving on the stream
    private suspend fun sendPayload(payload: ByteArray) = writeMutex.withLock {
        val finalPayload = secureSession?.encrypt(payload) ?: payload
        dataStreamOut?.writeInt(finalPayload.size)
        
        // ⚡ CRITICAL FIX: Standardize on 8KB chunks + 20ms delay to match Windows stability logic.
        // This prevents radio buffer overflows and 'Connection Aborted' errors on host PCs.
        val chunkSize = 8192 // 8KB
        if (finalPayload.size <= chunkSize) {
            dataStreamOut?.write(finalPayload)
        } else {
            var offset = 0
            while (offset < finalPayload.size) {
                val count = if (offset + chunkSize > finalPayload.size) finalPayload.size - offset else chunkSize
                dataStreamOut?.write(finalPayload, offset, count)
                offset += count
                
                // 🏁 Stutter delay to allow radio to drain (matches Windows side)
                if (offset < finalPayload.size) {
                    kotlinx.coroutines.delay(20)
                }
            }
        }
        dataStreamOut?.flush()
    }

    private suspend fun receivePayload(): ByteArray {
        val length = runInterruptible { dataStreamIn?.readInt() } 
            ?: throw Exception("Socket disconnected")
            
        // 🛡️ SAFETY LIMIT: Max 10MB per packet (matches Windows and TCP limits)
        // High-res screenshots encoded in Base64 often exceed 5MB.
        if (length <= 0 || length > 10 * 1024 * 1024) {
            throw Exception("Invalid or oversized payload: $length bytes (Max 10MB)")
        }
        
        val bytes = ByteArray(length)
        runInterruptible { dataStreamIn?.readFully(bytes) }
        
        return secureSession?.decrypt(bytes) ?: bytes
    }

    /**
     * Sends a clipboard update to the connected server via Bluetooth.
     */
    suspend fun sendClipboardUpdate(params: ClipboardUpdateParams) {
        val request = JsonRpcRequest(
            method = "linksync.clipboard.update",
            params = json.encodeToJsonElement(params),
            id = UUID.randomUUID().toString()
        )
        sendPayload(json.encodeToString(request).toByteArray(Charsets.UTF_8))
        Log.i("BluetoothClient", "📋 Clipboard update sent (BT): ${params.hash}")
    }

    private fun startHeartbeatLoop(deviceId: String) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            // ⚡ FIX: Staggered start (solves 1s collision drop)
            // Wait 3s before first heartbeat to let Pong/Resumed messages settle
            delay(3000)
            
            while (isActive) {
                try {
                    val params = HeartbeatParams(deviceId, System.currentTimeMillis())
                    val request = JsonRpcRequest(
                        method = "linksync.heartbeat",
                        params = json.encodeToJsonElement(params),
                        id = UUID.randomUUID().toString()
                    )
                    sendPayload(json.encodeToString(request).toByteArray(Charsets.UTF_8))
                    Log.i("BluetoothClient", "♥️ Heartbeat sent")
                } catch (e: Exception) {
                    Log.e("BluetoothClient", "Heartbeat failed: ${e.message}")
                    break
                }
                delay(15000) // Pulse every 15s for BT heartbeat
            }
        }
    }

    private fun closeSocket() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        try {
            dataStreamIn?.close()
            dataStreamOut?.close()
            socket?.close()
        } catch (e: Exception) {
            Log.w("BluetoothClient", "Socket cleanup error: ${e.message}")
        } finally {
            socket = null
            dataStreamIn = null
            dataStreamOut = null
        }
    }

    suspend fun disconnect() = withContext(Dispatchers.IO + NonCancellable) {
        connectJob?.cancel()
        connectJob = null
        closeSocket()
        secureSession = null

        withContext(Dispatchers.Main) {
            // Force transition to Disconnected to unblock the auto-reconnect loop
            // Previous code checked if state was NOT Error, but if it was stuck on Error
            // from a timed-out connection, it never reset!
            _connectionState.value = ConnectionState.Disconnected
        }
    }
}
