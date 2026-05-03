package com.kesho.linksync.network

import android.util.Log
import com.kesho.linksync.core.db.AppDatabase
import com.kesho.linksync.core.security.IdentityManager
import com.kesho.linksync.core.security.SecureSession
import com.kesho.linksync.services.LinkSyncService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Represents the pure MVI State of the socket connection.
 * The Jetpack Compose UI will observe this StateFlow to render the connection status safely.
 */
sealed class ConnectionState {
    data object Disconnected : ConnectionState()
    data object Connecting : ConnectionState()
    data class Connected(val serverName: String) : ConnectionState()
    data class Error(val message: String) : ConnectionState()
}
/**
 * The core LinkSync Android Client.

 *
 * BUG-C1 FIX: Uses a fresh SupervisorJob per connection instead of cancelling the entire scope.
 * BUG-H4 FIX: Passes the AppDatabase to handleServerResponse for pinning checks.
 * BUG-H6 FIX: Tracks the active connect job and cancels it before starting a new one.
 * BUG-M4 FIX: Properly closes the socket on securePair failure.
 * BUG-M7 FIX: Always uses identityManager.getDeviceId() for device identification.
 */
class TcpClient(
    private val runtimeSessionId: String,
    private val identityManager: IdentityManager
) {
    private var socket: Socket? = null
    private var dataStreamIn: DataInputStream? = null
    private var dataStreamOut: DataOutputStream? = null
    private var secureSession: SecureSession? = null
    private var heartbeatJob: Job? = null
    private var connectJob: Job? = null // BUG-H6 FIX: Track active connect coroutine
    private val writeMutex = Mutex()

    // BUG-C1 FIX: Use a scope that is never fully cancelled.
    // Create a new SupervisorJob for the scope so child failures don't propagate.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Private mutable state, exposed as immutable StateFlow to satisfy MVI architecture rules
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

    // BUG-H4 FIX: Store reference to app database for pinning checks
    private var appDatabase: AppDatabase? = null

    fun setDatabase(db: AppDatabase) {
        appDatabase = db
    }

    /**
     * Attempts to connect to the LinkSync Windows Server and sends the initial Ping packet.
     * Fully utilizes Kotlin Coroutines on the IO dispatcher.
     *
     * BUG-H6 FIX: Cancels any previous connect job before starting a new one.
     * BUG-M7 FIX: Uses identityManager.getDeviceId() consistently.
     */
    suspend fun connectAndPing(ipAddress: String, port: Int = 12716) = withContext(Dispatchers.IO) {
        // ⚡ FIX: Avoid redundant connection resets if we are already safely connected to this IP.
        val currentState = _connectionState.value
        if (currentState is ConnectionState.Connected && socket?.inetAddress?.hostAddress == ipAddress && !socket!!.isClosed) {
            Log.d("TcpClient", "🏠 Already connected to $ipAddress. Skipping redundant connectAndPing.")
            return@withContext
        }

        // BUG-H6 FIX: Cancel any existing connect loop before starting a new one
        connectJob?.cancel()

        _connectionState.value = ConnectionState.Connecting
        connectJob = scope.launch {
            // If socket is still open from a previous attempt, close it cleanly
            if (socket != null && !socket!!.isClosed) {
                closeSocket()
            }

            // ⚡ FIX: Clear session on new connection.
            secureSession = null
            Log.i("TcpClient", "Connecting to $ipAddress:$port...")
                try {
                    socket = Socket().apply {
                        soTimeout = 60000 // ⚡ FIX: Allow 60s idle time between messages before socket timeout
                        connect(java.net.InetSocketAddress(ipAddress, port), 5000)
                    }
                    Log.i("TcpClient", "Connected to $ipAddress:$port")

                    val inputStream = socket?.getInputStream() ?: throw Exception("Unreachable inputStream")
                    val outputStream = socket?.getOutputStream() ?: throw Exception("Unreachable outputStream")

                    dataStreamIn = DataInputStream(java.io.BufferedInputStream(inputStream))
                    dataStreamOut = DataOutputStream(java.io.BufferedOutputStream(outputStream))

                    // BUG-M7 FIX: Use persistent identityManager device ID, not random session ID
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
                    sendPayload(pingPayloadBytes)

                    // ⚡ FIX: Start heartbeat loop ONLY once, right after the initial Ping is sent.
                    // It will wait for its own delay, and handleServerResponse will upgrade the session if needed.
                    startHeartbeatLoop()

                    // Continuously wait for responses
                    while (isActive) {
                        try {
                            // ⚡ FIX: Remove the aggressive 10s timeout. We already have soTimeout on the socket.
                            // This prevents the app from reconnecting every 10 seconds during idle time.
                            val payloadBytes = receivePayload()
                            val responseLine = String(payloadBytes, Charsets.UTF_8)
                            // BUG-H4 FIX: Pass actual database for pinning checks
                            handleServerResponse(responseLine, appDatabase, ipAddress, port)
                        } catch (e: java.io.EOFException) {
                            Log.w("TcpClient", "Server closed connection (EOF). Will reconnect.")
                            break
                        } catch (e: java.io.IOException) {
                            Log.w("TcpClient", "IO error reading payload: ${e.message}. Will reconnect.")
                            break
                        }
                    }

                } catch (e: Exception) {
                    _connectionState.value = ConnectionState.Error(e.message ?: "Network unreachable")
                } finally {
                    // BUG-C1 FIX: Only close the socket and cancel heartbeat, NOT the entire scope
                    closeSocket()
                    
                    // ⚡ FIX: Prevent "sticky" Connected status when server drops connection (EOF/IOError)
                    if (_connectionState.value is ConnectionState.Connected) {
                        _connectionState.value = ConnectionState.Disconnected
                    }
                }
        }
    }

    /**
     * Performs the secure pairing handshake with a Windows server.
     *
     * BUG-M4 FIX: Properly closes socket on failure via finally block.
     */
    suspend fun securePair(
        ipAddress: String,
        port: Int = 12716,
        pairingToken: String
    ): Result<PairResponseResult> = withContext(Dispatchers.IO) {
        // Cancel any existing connection first
        connectJob?.cancel()
        connectJob = null
        closeSocket()

        try {
            _connectionState.value = ConnectionState.Connecting
            socket = Socket().apply {
                connect(java.net.InetSocketAddress(ipAddress, port), 5000)
            }

            val inputStream = socket?.getInputStream() ?: throw Exception("Unreachable inputStream")
            val outputStream = socket?.getOutputStream() ?: throw Exception("Unreachable outputStream")

            dataStreamIn = DataInputStream(inputStream)
            dataStreamOut = DataOutputStream(outputStream)

            // 1. Send linksync.pair_init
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

            // 2. Wait for linksync.pair_success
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
                // 3. Derive shared secret and upgrade to Encrypted Mode
                val sharedSecret = identityManager.deriveSharedSecret(hexToBytes(result.x_public_key))
                secureSession = SecureSession(sharedSecret)
                
                // Start heartbeat loop
                startHeartbeatLoop()

                _connectionState.value = ConnectionState.Connected(result.device_name)
                Log.i("TcpClient", "✅ securePair SUCCESS: Connected to ${result.device_name}")
                Result.success(result)
            } else {
                Log.w("TcpClient", "❌ securePair returned unexpected status: ${result.status}")
                Result.failure(Exception("Unknown status: ${result.status}"))
            }

        } catch (e: Exception) {
            e.printStackTrace()
            _connectionState.value = ConnectionState.Error("Pairing failed: ${e.message}")
            // BUG-M4 FIX: Close socket on pairing failure
            closeSocket()
            Result.failure(e)
        }
    }

    /**
     * Parses the incoming JSON-RPC payload from the Windows server.
     * BUG-H4 FIX: Now actually receives a non-null DB reference for pinning checks.
     */
    private suspend fun handleServerResponse(responseLine: String, db: AppDatabase?, ip: String?, port: Int?) {
        try {
            // 🐛 BUG-M7 FIX: Flexible response parsing. 
            // We previously tried to force parse everything as PongResult, which failed for simple "success" results.
            val genericResponse = try {
                json.decodeFromString<JsonRpcResponse<JsonElement>>(responseLine)
            } catch (e: Exception) {
                if (secureSession != null) {
                    Log.e("TcpClient", "❌ Decryption valid, but JSON malformed: $responseLine")
                    _connectionState.value = ConnectionState.Error("Session protocol error. Re-pair required.")
                }
                throw e
            }

            if (genericResponse.error != null) {
                _connectionState.value = ConnectionState.Error(genericResponse.error.message)
                return
            }

            // Check if it's a PongResult or a simple confirmation result
            val resultElement = genericResponse.result
            val status = resultElement?.jsonObject?.get("status")?.jsonPrimitive?.content

            if (status == "linksync.pong") {
                val result = json.decodeFromJsonElement<PongResult>(resultElement)
                if (db != null) {
                    val trusted = db.deviceDao().getDeviceById(result.device_id)
                    if (trusted != null) {
                        // Session Resumption: derive shared secret from stored X public key
                        if (secureSession == null) {
                            Log.i("TcpClient", "📌 Pinning Check: Device ${result.device_name} is TRUSTED. Resuming session...")
                            try {
                                val sharedSecret = identityManager.deriveSharedSecret(hexToBytes(trusted.xPublicKey))
                                secureSession = SecureSession(sharedSecret)
                                Log.i("TcpClient", "🔒 Session upgraded via stored keys")
                                
                                // ⚡ FIX: Transition to Connected state
                                _connectionState.value = ConnectionState.Connected(result.device_name)
                            } catch (e: Exception) {
                                Log.e("TcpClient", "Failed to resume session: ${e.message}")
                            }
                        } else {
                            // ⚡ FIX: If session was already secure, just ensure state is correct
                            if (_connectionState.value !is ConnectionState.Connected) {
                                _connectionState.value = ConnectionState.Connected(result.device_name)
                            }
                            if (heartbeatJob == null) {
                                startHeartbeatLoop()
                            }
                        }
                        
                        // ⚡ FIX (Auto-Connect): Save the IP and Port so we can reconnect without mDNS discovery
                        if (ip != null) {
                            db.deviceDao().insertDevice(trusted.copy(
                                lastKnownIp = ip,
                                lastKnownPort = port ?: 12716,
                                lastSeen = System.currentTimeMillis()
                            ))
                            Log.d("TcpClient", "📍 Saved last known IP for ${trusted.deviceName}: $ip")
                        }
                    } else {
                        Log.w("TcpClient", "⚠️ Device ${result.device_name} is NOT trusted. Plain session only.")
                    }
                }
                
                _connectionState.value = ConnectionState.Connected(result.device_name)
            } else {
                // Check if it's a clipboard update request
                val rpcRequest = try { json.decodeFromString<JsonRpcRequest>(responseLine) } catch (e: Exception) { null }
                if (rpcRequest?.method == "linksync.clipboard.update") {
                    val params = rpcRequest.params?.let { 
                        try { json.decodeFromJsonElement<ClipboardUpdateParams>(it) } catch (e: Exception) { null }
                    }
                    
                    if (params != null) {
                        Log.i("TcpClient", "📋 Received Clipboard Update: ${params.hash}")
                        scope.launch {
                            _clipboardUpdates.emit(params)
                            Log.v("TcpClient", "✅ Emitted clipboard update to observers")
                        }
                    } else {
                        Log.e("TcpClient", "Malformed clipboard update received: $responseLine")
                    }
                } else {
                    // Unknown message — log and ignore rather than killing the session.
                    Log.w("TcpClient", "⚠️ Unrecognized server message, ignoring: ${responseLine.take(120)}")
                }
            }
        } catch (e: Exception) {
            _connectionState.value = ConnectionState.Error("Failed to parse server response: ${e.message}")
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val cleanHex = if (hex.startsWith("0x")) hex.substring(2) else hex
        if (cleanHex.length % 2 != 0) {
            throw IllegalArgumentException("Hex string must have an even length (got ${cleanHex.length}: $cleanHex)")
        }
        
        val result = ByteArray(cleanHex.length / 2)
        for (i in result.indices) {
            val high = Character.digit(cleanHex[i * 2], 16)
            val low = Character.digit(cleanHex[i * 2 + 1], 16)
            
            if (high == -1 || low == -1) {
                throw IllegalArgumentException("Invalid hex character in string: $cleanHex")
            }
            
            result[i] = ((high shl 4) or low).toByte()
        }
        return result
    }

    // ⚡ FIX: writeMutex prevents heartbeat and clipboard writes from interleaving on the stream
    private suspend fun sendPayload(payload: ByteArray) = writeMutex.withLock {
        val finalPayload = secureSession?.encrypt(payload) ?: payload
        dataStreamOut?.writeInt(finalPayload.size)
        
        // ⚡ FIX: Chunked transmission for stability on Hotspots
        val chunkSize = 16384 // 16KB 
        var offset = 0
        while (offset < finalPayload.size) {
            val count = if (offset + chunkSize > finalPayload.size) finalPayload.size - offset else chunkSize
            dataStreamOut?.write(finalPayload, offset, count)
            offset += count
        }
        dataStreamOut?.flush()
    }

    private suspend fun receivePayload(): ByteArray {
        val length = runInterruptible { dataStreamIn?.readInt() } 
            ?: throw Exception("Socket disconnected")
            
        // 🛡️ SAFETY LIMIT: Max 5MB per packet for general messaging, 10MB for images
        if (length <= 0 || length > 10 * 1024 * 1024) {
            throw Exception("Invalid or oversized payload: $length bytes")
        }
        
        val bytes = ByteArray(length)
        runInterruptible { dataStreamIn?.readFully(bytes) }
        
        return if (secureSession != null) {
            try {
                secureSession!!.decrypt(bytes)
            } catch (e: Exception) {
                Log.e("TcpClient", "Failed to decrypt payload: ${e.message}")
                throw Exception("Decryption failed. Keys may be out of sync.")
            }
        } else {
            bytes
        }
    }

    /**
     * Sends a clipboard update to the connected server.
     */
    suspend fun sendClipboardUpdate(params: ClipboardUpdateParams) {
        val request = JsonRpcRequest(
            method = "linksync.clipboard.update",
            params = json.encodeToJsonElement(params),
            id = UUID.randomUUID().toString()
        )
        sendPayload(json.encodeToString(request).toByteArray(Charsets.UTF_8))
        Log.i("TcpClient", "📋 Clipboard update sent: ${params.hash}")
    }

    /**
     * BUG-C1 FIX: Heartbeat uses scope.launch which still works because
     * we no longer cancel the entire scope on disconnect.
     */
    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            val deviceId = identityManager.getDeviceId()
            // ⚡ safety delay: allow handshake/session-upgrade to fully settle
            delay(1000)
            while (isActive) {
                try {
                    val params = HeartbeatParams(deviceId, System.currentTimeMillis())
                    val request = JsonRpcRequest(
                        method = "linksync.heartbeat",
                        params = json.encodeToJsonElement(params),
                        id = UUID.randomUUID().toString()
                    )
                    sendPayload(json.encodeToString(request).toByteArray(Charsets.UTF_8))
                    Log.v("TcpClient", "♥️ Heartbeat sent")
                } catch (e: Exception) {
                    Log.e("TcpClient", "Heartbeat failed: ${e.message}")
                    break
                }
                delay(30000) // ⚡ FIXED: Stabilized 30s heartbeat interval
            }
        }
    }

    /**
     * BUG-C1 FIX: Closes just the socket resources without killing the CoroutineScope.
     * The scope remains alive for future connections and heartbeat loops.
     */
    private fun closeSocket() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        try {
            dataStreamIn?.close()
            dataStreamOut?.close()
            socket?.close()
        } catch (e: Exception) {
            Log.w("TcpClient", "Socket cleanup error: ${e.message}")
        } finally {
            socket = null
            dataStreamIn = null
            dataStreamOut = null
            // Don't clear secureSession here — it may be needed for reconnect
        }
    }

    /**
     * Full disconnect: closes socket and transitions UI state to Disconnected.
     * BUG-C1 FIX: No longer cancels the entire scope.
     */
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

    /**
     * Full teardown for temporary/one-shot clients (e.g. pairing handshake).
     * Cancels the internal SupervisorJob so all child coroutines are stopped
     * and the scope can be garbage-collected. Do NOT call this on long-lived
     * service clients — use disconnect() instead.
     */
    fun destroy() {
        connectJob?.cancel()
        connectJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        closeSocket()
        secureSession = null
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }
}
