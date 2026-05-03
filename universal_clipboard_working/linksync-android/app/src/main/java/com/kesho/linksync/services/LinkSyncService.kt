package com.kesho.linksync.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.kesho.linksync.MainActivity
import com.kesho.linksync.R
import com.kesho.linksync.core.db.AppDatabase
import com.kesho.linksync.core.security.IdentityManager
import com.kesho.linksync.features.connectivity.ConnectionStatus
import com.kesho.linksync.network.BluetoothClient
import com.kesho.linksync.network.ConnectionState
import com.kesho.linksync.network.TcpClient
import com.kesho.linksync.core.model.DeviceInfo
import com.kesho.linksync.network.ClipboardUpdateParams
import com.kesho.linksync.core.sync.SyncManager
import com.kesho.linksync.features.vpn.VpnConnectionManager
import com.kesho.linksync.features.vpn.ClipSyncVpnService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import androidx.core.content.FileProvider
import android.content.ClipData
import android.net.Uri
import android.widget.Toast
import kotlinx.coroutines.withContext
import android.content.ClipboardManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import android.provider.MediaStore
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper

/**
 * Foreground service hosting the background reconnect and socket logic.
 * Exposes a StateFlow for the ViewModel to observe safely.
 */
class LinkSyncService : Service() {

    companion object {
        private const val TAG = "LinkSyncService"
        private const val NOTIFICATION_ID = 12716
        private const val CHANNEL_ID = "linksync_service_channel"
        private const val ACTION_SYNC = "com.kesho.linksync.action.SYNC"
        
        private val _globalStatus = MutableStateFlow(ConnectionStatus.DISCONNECTED)
        val globalStatus: StateFlow<ConnectionStatus> = _globalStatus.asStateFlow()
        
        private val _activeMedium = MutableStateFlow<String?>(null)
        val activeMedium: StateFlow<String?> = _activeMedium.asStateFlow()
        
        private val _trustedDevices = MutableStateFlow<List<com.kesho.linksync.core.db.TrustedDevice>>(emptyList())
        private val _discoveredDevices = MutableStateFlow<List<DeviceInfo>>(emptyList())
        val discoveredDevices: StateFlow<List<DeviceInfo>> = _discoveredDevices.asStateFlow()
        
        fun updateDiscoveredDevices(devices: List<DeviceInfo>) {
            _discoveredDevices.value = devices
        }
        
        fun triggerManualConnect(device: DeviceInfo, token: String?) {
            instance?.let { srv ->
                srv.serviceScope.launch { srv.manualConnect(device, token) }
            }
        }
        
        fun triggerDisconnect() {
            instance?.let { srv ->
                srv.serviceScope.launch { srv.manualDisconnect() }
            }
        }

        /**
         * 📋 Public entry point for other components (Activities, Accessibility) to send clipboard data.
         */
        fun processLocalClipboard(text: String, force: Boolean = false) {
            instance?.let { srv ->
                Log.i(TAG, "📋 CLIPBOARD CAPTURE: Received call for sync (length=${text.length}, force=$force)")
                srv.serviceScope.launch {
                    srv.handleLocalClipboardChange(text, force)
                }
            } ?: Log.w(TAG, "⚠️ Clipboard skip: LinkSyncService instance is NULL. Service might not be running in foreground.")
        }

        /**
         * Returns true if the text is raw base64-encoded image data.
         * Samsung/Pixel store screenshots as base64 WebP in clipboard item.text with no URI
         * and with mime type reported as text/plain (not image-star). We detect this by checking
         * the well-known base64 magic byte prefixes so we never send image bytes as text.
         */
        fun looksLikeBase64Image(text: String): Boolean {
            return text.startsWith("iVBORw0KGgo") || // PNG
                   text.startsWith("UklGR") ||        // WebP (RIFF container)
                   text.startsWith("/9j/")             // JPEG
        }

        /**
         * 👻 Pulse Trigger: Briefly wake GhostSyncActivity to read clipboard from background.
         * This bypasses Android 15's background clipboard restriction.
         */
        fun triggerInvisiblePulse() {
            instance?.let { srv ->
                if (globalStatus.value != ConnectionStatus.CONNECTED) return
                
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    try {
                        val intent = Intent(srv, GhostSyncActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                            putExtra(GhostSyncActivity.EXTRA_ACTION, GhostSyncActivity.ACTION_READ)
                        }
                        srv.startActivity(intent)
                    } catch (e: Exception) {
                        Log.e(TAG, "Ghost Pulse Error: ${e.message}")
                    }
                }
            }
        }

        var instance: LinkSyncService? = null
            private set
    }

    internal val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Thread-safe connection guards — accessed from multiple coroutines concurrently.
    private val isPairing = AtomicBoolean(false)
    private val isAttemptingConnect = AtomicBoolean(false)
    @Volatile private var lastConnectAttemptTime = 0L
    private val consecutiveFailures = AtomicInteger(0)

    private val runtimeSessionId = UUID.randomUUID().toString()
    private val lastReceivedHash = AtomicReference<String>("")
    private val lastSentHash = AtomicReference<String>("")
    private val isInjecting = AtomicBoolean(false)
    private lateinit var clipboardManager: ClipboardManager

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (isInjecting.get()) return@OnPrimaryClipChangedListener

        val clip = clipboardManager.primaryClip ?: return@OnPrimaryClipChangedListener
        if (clip.itemCount == 0) return@OnPrimaryClipChangedListener
        
        val item = clip.getItemAt(0)
        val text = item.text?.toString()
        val uri = item.uri
        val isImage = clip.description.hasMimeType("image/*")

        Log.v(TAG, "📋 CLIPBOARD EVENT (Service): text=${text?.take(5) != null}, uri=${uri != null}, isImage=$isImage")

        serviceScope.launch {
            // Samsung/Pixel screenshots: clip.description reports text/plain (isImage=false),
            // item.text = raw base64 WebP string, item.uri = null.
            // Guard 1: standard image mime detection.
            // Guard 2: base64 image magic-byte prefix detection for the Samsung/Pixel case.
            // The MediaStore screenshot observer is authoritative — it sends a real PNG.
            if (isImage && uri != null) {
                handleLocalImageChange(uri)
            } else if (!isImage && text != null && !looksLikeBase64Image(text)) {
                handleLocalClipboardChange(text)
            } else if (text != null && looksLikeBase64Image(text)) {
                Log.v(TAG, "📋 Skipping base64 image content in text field — MediaStore observer will handle it")
            }
            // If isImage && uri == null: MediaStore observer handles it.
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.i(TAG, "📶 Network available, resetting discovery and retries")
            consecutiveFailures.set(0)
            restartDiscovery(force = true)
        }

        override fun onLost(network: Network) {
            Log.i(TAG, "📶 Network lost — disconnecting TCP, restarting discovery for BLE fallback")
            serviceScope.launch { tcpClient.disconnect() }
            // Restart discovery so BLE scanning picks up immediately as a fallback.
            restartDiscovery(force = true)
        }
    }

    private val bluetoothReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)
                when (state) {
                    android.bluetooth.BluetoothAdapter.STATE_ON -> {
                        Log.i(TAG, "🔵 Bluetooth turned ON, resetting discovery and retries")
                        consecutiveFailures.set(0)
                        restartDiscovery(force = true)
                    }
                    android.bluetooth.BluetoothAdapter.STATE_OFF, 
                    android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF -> {
                        Log.i(TAG, "🔵 Bluetooth lost/off, disconnecting BT client")
                        serviceScope.launch { bluetoothClient.disconnect() }
                    }
                }
            }
        }
    }
    
    private lateinit var identityManager: IdentityManager
    private lateinit var db: AppDatabase
    private lateinit var tcpClient: TcpClient
    private lateinit var bluetoothClient: BluetoothClient
    private lateinit var windowManager: WindowManager
    private var floatingBubble: View? = null
    private lateinit var bleBroadcaster: com.kesho.linksync.features.connectivity.discovery.BleBroadcasterService
    
    private lateinit var mdnsDiscovery: com.kesho.linksync.features.connectivity.discovery.MdnsDiscoveryService
    private lateinit var bleDiscovery: com.kesho.linksync.features.connectivity.discovery.BleDiscoveryService

    private var screenshotObserver: ContentObserver? = null
    private var lastObservedScreenshotId: Long = -1L

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.i(TAG, "🔌 LinkSync Background Service created")

        try {
            createNotificationChannel()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID, 
                    buildNotification(ConnectionStatus.DISCONNECTED),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, buildNotification(ConnectionStatus.DISCONNECTED))
            }

            identityManager = (application as com.kesho.linksync.LinkSyncApp).identityManager
            db = AppDatabase.getDatabase(this)
            
            tcpClient = (application as com.kesho.linksync.LinkSyncApp).tcpClient.apply { setDatabase(db) }
            bluetoothClient = (application as com.kesho.linksync.LinkSyncApp).bluetoothClient.apply { setDatabase(db) }
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            bleBroadcaster = com.kesho.linksync.features.connectivity.discovery.BleBroadcasterService(this)
            
            mdnsDiscovery = com.kesho.linksync.features.connectivity.discovery.MdnsDiscoveryService(this)
            bleDiscovery = com.kesho.linksync.features.connectivity.discovery.BleDiscoveryService(this)
            
            // 🔄 Initialize the Sync Manager with networking clients
            SyncManager.initialize(tcpClient, bluetoothClient, identityManager.getDeviceId())

            clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboardManager.addPrimaryClipChangedListener(clipListener)
            Log.i(TAG, "📋 Main Clipboard Listener Active in LinkSyncService")

            // 📋 Unified Clipboard Sync Observer (TCP + Bluetooth)
            serviceScope.launch {
                kotlinx.coroutines.flow.merge(
                    tcpClient.clipboardUpdates,
                    bluetoothClient.clipboardUpdates
                ).collect { params ->
                    // 1. Process Update (Inject & Sync)
                    handleRemoteClipboardUpdate(params)
                }
            }
            
            // 🔄 Observe connection status for VPN updates and Queue flushing
            serviceScope.launch {
                globalStatus.collect { status ->
                    if (status == ConnectionStatus.CONNECTED) {
                        VpnConnectionManager.onPCConnected(this@LinkSyncService)
                        SyncManager.onConnectionRestored()
                    } else if (status == ConnectionStatus.DISCONNECTED || status == ConnectionStatus.ERROR) {
                        VpnConnectionManager.onPCDisconnected(this@LinkSyncService)
                    }
                }
            }

            // 📸 NEW: Automatic Screenshot Watcher
            setupScreenshotObserver()

            // Observe trusted devices
            serviceScope.launch {
                db.deviceDao().getAllDevices().collect { devices ->
                    _trustedDevices.value = devices
                    Log.d(TAG, "📦 Database loaded: ${devices.size} trusted devices")
                }
            }

            startAutoReconnectObserver()
            
            // Register monitors
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, networkCallback)
            
            val btFilter = android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            registerReceiver(bluetoothReceiver, btFilter)

            // Global Status Combiner
            serviceScope.launch {
                combine(tcpClient.connectionState, bluetoothClient.connectionState) { tcp, bt ->
                    val status = when {
                        tcp is ConnectionState.Connected || bt is ConnectionState.Connected -> ConnectionStatus.CONNECTED
                        tcp is ConnectionState.Connecting || bt is ConnectionState.Connecting -> ConnectionStatus.CONNECTING
                        tcp is ConnectionState.Error || bt is ConnectionState.Error -> ConnectionStatus.ERROR
                        else -> ConnectionStatus.DISCONNECTED
                    }
                    val medium = when {
                        tcp is ConnectionState.Connected -> "Wi-Fi"
                        bt is ConnectionState.Connected -> "Bluetooth"
                        else -> null
                    }
                    Pair(status, medium)
                }.collect { (status, medium) ->
                    Log.d(TAG, "📈 Global status update: $status via $medium")
                    _globalStatus.value = status
                    _activeMedium.value = medium
                    updateNotification(status, medium)
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "❌ FATAL ERROR in LinkSyncService.onCreate: ${e.message}", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SYNC) {
            Log.i(TAG, "🖱️ Manual Sync triggered via notification action")
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) instance = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.unregisterNetworkCallback(networkCallback)
        unregisterReceiver(bluetoothReceiver)
        clipboardManager.removePrimaryClipChangedListener(clipListener)
        screenshotObserver?.let { contentResolver.unregisterContentObserver(it) }
        serviceScope.cancel()
        Log.i(TAG, "🔌 LinkSync Background Service destroyed")
    }

    private suspend fun handleLocalClipboardChange(text: String, force: Boolean = false) {
        val hash = generateHash(text)
        
        var currentSent: String
        do {
            currentSent = lastSentHash.get()
            val currentReceived = lastReceivedHash.get()
            if (!force && (hash == currentSent || hash == currentReceived)) {
                return
            }
        } while (!lastSentHash.compareAndSet(currentSent, hash))

        Log.d(TAG, "Local clipboard changed: ${text.take(10)}...")
        
        val isUrl = android.util.Patterns.WEB_URL.matcher(text).matches()
        val mimeType = if (isUrl) "text/uri-list" else "text/plain"

        // Save to Local DB History for UI
        val entry = com.kesho.linksync.core.db.ClipboardHistory(
            content = text,
            mimeType = mimeType,
            hash = hash,
            sourceDevice = "self",
            timestamp = System.currentTimeMillis()
        )
        db.clipboardDao().insertClipboardHistory(entry)

        // 🚀 [SYNC-OUT] Centralized transmission via SyncManager (with VPN Queue support)
        serviceScope.launch {
            Log.i(TAG, "🚀 [SYNC-OUT] Sending through SyncManager: ${text.take(20)}...")
            SyncManager.sendTextToPC(text)
        }
    }

    private suspend fun handleLocalImageChange(uri: Uri) {
        try {
            val inputStream = contentResolver.openInputStream(uri) ?: return
            val bitmap = BitmapFactory.decodeStream(inputStream) ?: return
            
            val outputStream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream)
            val imgBytes = outputStream.toByteArray()
            
            val hash = generateHashFromBytes(imgBytes)
            
            var currentSent: String
            do {
                currentSent = lastSentHash.get()
                val currentReceived = lastReceivedHash.get()
                if (hash == currentSent || hash == currentReceived) {
                    return
                }
            } while (!lastSentHash.compareAndSet(currentSent, hash))

            Log.i(TAG, "Local image clipboard changed (PNG, ${imgBytes.size} bytes)")

            val b64Content = Base64.encodeToString(imgBytes, Base64.NO_WRAP)

            // Save to DB
            val entry = com.kesho.linksync.core.db.ClipboardHistory(
                content = b64Content,
                mimeType = "image/png",
                hash = hash,
                sourceDevice = "self",
                timestamp = System.currentTimeMillis()
            )
            db.clipboardDao().insertClipboardHistory(entry)

            // Send to remote
            val params = ClipboardUpdateParams(
                content = b64Content,
                mime = "image/png",
                hash = hash,
                timestamp = entry.timestamp,
                origin_device = identityManager.getDeviceId()
            )
            
            // ⚡ FIX: Use individual try-catch blocks so a "stuck" TCP connection
            // doesn't block the Bluetooth client from attempting transmission.
            if (tcpClient.connectionState.value is ConnectionState.Connected) {
                try {
                    tcpClient.sendClipboardUpdate(params)
                    Log.i(TAG, "✅ [SYNC-OUT] Image TCP Success")
                } catch (e: Exception) {
                    Log.w(TAG, "⚠️ TCP Image Sync failed: ${e.message}")
                }
            }
            
            if (bluetoothClient.connectionState.value is ConnectionState.Connected) {
                try {
                    // RFCOMM is slow (~60-300 KB/s). PNG screenshots are 3-7 MB and take
                    // 30-120 s to transfer. Re-encode as JPEG 85% (~300-800 KB) to keep
                    // the transfer under 15 s even on a weak BT link.
                    val btStream = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, btStream)
                    val jpegBytes = btStream.toByteArray()
                    val jpegHash = generateHashFromBytes(jpegBytes)
                    val btParams = params.copy(
                        content = Base64.encodeToString(jpegBytes, Base64.NO_WRAP),
                        mime = "image/jpeg",
                        hash = jpegHash
                    )
                    Log.i(TAG, "📸 BT image: PNG ${imgBytes.size} bytes → JPEG ${jpegBytes.size} bytes (${(jpegBytes.size * 100) / imgBytes.size}%)")
                    bluetoothClient.sendClipboardUpdate(btParams)
                    Log.i(TAG, "✅ [SYNC-OUT] Image Bluetooth Success")
                } catch (e: Exception) {
                    Log.w(TAG, "⚠️ Bluetooth Image Sync failed: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to process local image: ${e.message}")
        }
    }

    private suspend fun handleRemoteClipboardUpdate(params: ClipboardUpdateParams) {
        Log.d(TAG, "📥 [SYNC-IN] Processing update: mime=${params.mime}, size=${params.content.length} chars, hash=${params.hash.take(8)}")
        var currentReceived: String
        do {
            currentReceived = lastReceivedHash.get()
            val currentSent = lastSentHash.get()
            if (params.hash == currentReceived || params.hash == currentSent) {
                return
            }
        } while (!lastReceivedHash.compareAndSet(currentReceived, params.hash))

        Log.i(TAG, "Incoming remote clipboard: ${params.content.take(10)}...")

        // 1. Try immediate text injection via Accessibility Service (Fastest)
        if (params.mime != "image/png") {
            LinkSyncAccessibilityService.injectText(params.content)
        }

        // 2. Silent Clipboard write via GhostSyncActivity (Bypass Android 10+ background restriction)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                val intent = Intent(this, GhostSyncActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
                    putExtra(GhostSyncActivity.EXTRA_ACTION, GhostSyncActivity.ACTION_WRITE)
                    
                    if (params.mime == "image/png") {
                        val bytes = Base64.decode(params.content, Base64.DEFAULT)
                        val uri = saveImageToCache(bytes, params.hash)
                        putExtra(GhostSyncActivity.EXTRA_CONTENT, uri.toString())
                    } else {
                        putExtra(GhostSyncActivity.EXTRA_CONTENT, params.content)
                    }
                    putExtra(GhostSyncActivity.EXTRA_MIME, params.mime)
                    putExtra(GhostSyncActivity.EXTRA_HASH, params.hash)
                }

                // ⚡ CRITICAL FIX (Android 15): Background Activity Launches are blocked unless
                // we explicitly opt-in using MODE_BACKGROUND_ACTIVITY_START_ALLOWED.
                val options = if (android.os.Build.VERSION.SDK_INT >= 34) {
                    android.app.ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                        .toBundle()
                } else {
                    null
                }
                
                startActivity(intent, options)
                Log.d(TAG, "🚀 Triggered Silent Sync via GhostActivity (Context: Foreground Service)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch silent sync: ${e.message}")
            }
        }

        // Save to DB
        val entry = com.kesho.linksync.core.db.ClipboardHistory(
            content = params.content,
            mimeType = params.mime,
            hash = params.hash,
            sourceDevice = params.origin_device,
            timestamp = System.currentTimeMillis()
        )
        db.clipboardDao().insertClipboardHistory(entry)
    }

    private fun generateHash(input: String): String {
        return generateHashFromBytes(input.toByteArray(Charsets.UTF_8))
    }

    private fun generateHashFromBytes(input: ByteArray): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(input)
            hash.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            "fallback-" + System.currentTimeMillis()
        }
    }

    private fun saveImageToCache(bytes: ByteArray, hash: String): Uri? {
        return try {
            val cacheDir = File(cacheDir, "shared_images")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val file = File(cacheDir, "sync_$hash.png")
            FileOutputStream(file).use { it.write(bytes) }
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        } catch (e: Exception) {
            null
        }
    }

    private fun getBluetoothAdapter(): android.bluetooth.BluetoothAdapter? {
        val bm = application.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        return bm?.adapter
    }

    private var discoveryJob: kotlinx.coroutines.Job? = null

    fun restartDiscovery(force: Boolean = false) {
        // Prevent rapid/redundant restarts unless a network/BT event forces a refresh.
        if (!force && discoveryJob?.isActive == true) {
            Log.d(TAG, "Discovery already active, skipping redundant call (use force=true to override)")
            return
        }

        Log.i(TAG, "🔍 Restarting Discovery (mDNS + BLE, force=$force)...")
        discoveryJob?.cancel()
        
        val mdnsFlow = mdnsDiscovery.startDiscovery()
        val bleFlow = bleDiscovery.startScan()
        
        discoveryJob = serviceScope.launch {
            try {
                bleBroadcaster.startBroadcasting(identityManager.getDeviceId())
            } catch (e: Exception) {
                Log.w(TAG, "⚠️ BLE broadcasting failed: ${e.message}")
            }

            combine(mdnsFlow, bleFlow) { mdns, ble ->
                val combined = mutableMapOf<String, DeviceInfo>()
                ble.forEach { combined[it.id] = it }
                // mDNS wins on conflict because it carries an IP address
                mdns.forEach { combined[it.id] = it }
                combined.values.toList()
            }.collect { allDevices ->
                // Always update so the auto-reconnect observer can see new peers
                // (e.g. Wi-Fi coming back while connected via BLE triggers an upgrade).
                Log.v(TAG, "🔍 Discovered devices: ${allDevices.size}")
                _discoveredDevices.value = allDevices
            }
        }
    }

    private fun startAutoReconnectObserver() {
        consecutiveFailures.set(0)

        serviceScope.launch {
            combine(discoveredDevices, globalStatus) { discovered, status ->
                Pair(discovered, status)
            }.collect { (discovered, status) ->
                if (status == ConnectionStatus.CONNECTED) {
                    consecutiveFailures.set(0)
                    if (activeMedium.value == "Wi-Fi") {
                        // Tear down BLE whenever Wi-Fi is active to free the radio.
                        serviceScope.launch { bluetoothClient.disconnect() }
                    } else if (activeMedium.value == "Bluetooth") {
                        // Opportunistic upgrade: if a trusted Wi-Fi peer just appeared in
                        // discovery while we are on BLE, switch to the faster path.
                        val trustedWifi = discovered.firstOrNull { d ->
                            d.ipAddress != null && _trustedDevices.value.any { t -> t.deviceId.trim() == d.id.trim() }
                        }
                        if (trustedWifi != null && !isAttemptingConnect.get()) {
                            Log.i(TAG, "📶 Trusted Wi-Fi peer appeared — upgrading from Bluetooth: ${trustedWifi.name}")
                            serviceScope.launch { manualConnect(trustedWifi, null) }
                        }
                    }
                    return@collect
                }

                if (status == ConnectionStatus.CONNECTING || isPairing.get() || isAttemptingConnect.get()) return@collect
                if (_trustedDevices.value.isEmpty()) return@collect

                val now = System.currentTimeMillis()
                val failures = consecutiveFailures.get()
                val backoffMs = (2_000L * (1L shl minOf(failures, 4))).coerceAtMost(60_000L)
                if (now - lastConnectAttemptTime < backoffMs) return@collect

                Log.d(TAG, "🔄 Reactive reconnect trigger: failures=$failures")
                attemptAutoConnect(discovered, _trustedDevices.value)
            }
        }

        serviceScope.launch {
            val powerManager = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            while (isActive) {
                val isScreenOn = powerManager.isInteractive
                val delayMs = if (isScreenOn) 5000L else 60000L
                
                if (globalStatus.value == ConnectionStatus.CONNECTED) {
                    triggerInvisiblePulse()
                } else {
                    if (!isAttemptingConnect.get() && globalStatus.value == ConnectionStatus.DISCONNECTED) {
                        Log.d(TAG, "💓 Periodic reconnect pulse")
                        attemptAutoConnect(discoveredDevices.value, _trustedDevices.value)
                    }
                }
                
                // Aggressive 15s delay when screen is on but disconnected
                val finalDelay = if (isScreenOn && globalStatus.value != ConnectionStatus.CONNECTED) 15000L else delayMs
                delay(finalDelay)
            }
        }
    }

    private suspend fun attemptAutoConnect(discovered: List<DeviceInfo>, trusted: List<com.kesho.linksync.core.db.TrustedDevice>) {
        // Atomic guard: only one attempt at a time. compareAndSet returns false if already true.
        if (!isAttemptingConnect.compareAndSet(false, true)) return
        if (globalStatus.value == ConnectionStatus.CONNECTED) {
            isAttemptingConnect.set(false)
            return
        }

        lastConnectAttemptTime = System.currentTimeMillis()

        try {
            var connected = false

            val trustedWifi = discovered.firstOrNull { d ->
                d.ipAddress != null && trusted.any { t -> t.deviceId.trim() == d.id.trim() }
            }
            if (trustedWifi != null) {
                Log.i(TAG, "⚡ Auto-connecting to Trusted Wi-Fi: ${trustedWifi.name}")
                connected = manualConnect(trustedWifi, null)
            }

            if (!connected) {
                val trustedBle = discovered.firstOrNull { d ->
                    d.source == com.kesho.linksync.core.model.DiscoverySource.BLE &&
                    trusted.any { t -> t.deviceId.trim() == d.id.trim() }
                }
                if (trustedBle != null) {
                    Log.i(TAG, "⚡ Auto-connecting to Trusted BLE: ${trustedBle.name}")
                    connected = manualConnect(trustedBle, null)
                }
            }

            if (!connected) {
                connected = tryTrustedBluetoothReconnect(trusted)
            }

            // Fallback: mDNS may not have resolved yet (takes 5-30s after Wi-Fi reconnects).
            // Try the last known IP stored in the DB directly.
            if (!connected) {
                for (t in trusted) {
                    val ip = t.lastKnownIp ?: continue
                    val port = t.lastKnownPort ?: 12716
                    // Skip if mDNS already found this device at the same IP (already tried above)
                    if (discovered.any { it.id == t.deviceId && it.ipAddress == ip }) continue
                    Log.i(TAG, "⚡ Auto-connect fallback to lastKnownIp for ${t.deviceName}: $ip:$port")
                    val synthetic = DeviceInfo(
                        id = t.deviceId,
                        name = t.deviceName,
                        ipAddress = ip,
                        port = port,
                        os = "windows",
                        source = com.kesho.linksync.core.model.DiscoverySource.MDNS
                    )
                    connected = manualConnect(synthetic, null)
                    if (connected) break
                }
            }

            if (connected) consecutiveFailures.set(0) else consecutiveFailures.incrementAndGet()
        } finally {
            isAttemptingConnect.set(false)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun tryBondedBluetoothFallback(trusted: List<com.kesho.linksync.core.db.TrustedDevice>): Boolean {
        val adapter = getBluetoothAdapter() ?: return false
        if (!adapter.isEnabled) return false
        
        return try {
            val bonded = adapter.bondedDevices ?: emptySet()
            val match = bonded.find { b -> 
                trusted.any { t -> 
                    t.deviceName.equals(b.name ?: "", true) || 
                    t.deviceId.replace(":", "").equals(b.address.replace(":", ""), true)
                } 
            } ?: return false

            Log.i(TAG, "⚡ Fallback auto-connect found Bonded BT: ${match.name} (${match.address})")
            val synthetic = DeviceInfo(
                id = trusted.find { t -> 
                    t.deviceName.equals(match.name, true) || 
                    t.deviceId.replace(":", "").equals(match.address.replace(":", ""), true)
                }?.deviceId ?: match.address,
                name = match.name ?: "Unknown",
                ipAddress = null,
                macAddress = match.address,
                port = 12716,
                os = "windows",
                source = com.kesho.linksync.core.model.DiscoverySource.BLE
            )
            manualConnect(synthetic, null)
        } catch (e: Exception) {
            Log.e(TAG, "❌ Bonded fallback error: ${e.message}")
            false
        }
    }


    @SuppressLint("MissingPermission")
    private suspend fun tryTrustedBluetoothReconnect(trusted: List<com.kesho.linksync.core.db.TrustedDevice>): Boolean {
        val adapter = getBluetoothAdapter() ?: return false
        if (!adapter.isEnabled) return false
        
        for (t in trusted) {
            val mac = t.macAddress ?: continue
            Log.i(TAG, "⚡ Attempting Direct Reconnect to Trusted BT: ${t.deviceName} ($mac)")
            
            val synthetic = DeviceInfo(
                id = t.deviceId,
                name = t.deviceName,
                ipAddress = null,
                macAddress = mac,
                port = 12716,
                os = "windows",
                source = com.kesho.linksync.core.model.DiscoverySource.BLE
            )
            
            if (manualConnect(synthetic, null)) return true
            delay(2000)
        }
        return false
    }

    private suspend fun manualConnect(device: DeviceInfo, pairingToken: String?): Boolean {
        isPairing.set(pairingToken != null)
        var ip = device.ipAddress
        var mac = device.macAddress ?: db.deviceDao().getDeviceById(device.id)?.macAddress

        if (ip == null) {
            ip = _discoveredDevices.value.find { it.id == device.id }?.ipAddress
        }

        if (mac == null && device.source == com.kesho.linksync.core.model.DiscoverySource.BLE) {
            @SuppressLint("MissingPermission")
            fun resolveMac(): String? {
                val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
                if (adapter?.isEnabled == true) {
                    try {
                        return adapter.bondedDevices.find { it.name?.equals(device.name, true) == true }?.address
                    } catch (e: SecurityException) {}
                }
                return null
            }
            mac = resolveMac()
        }

        suspend fun awaitConnection(isBluetooth: Boolean = false): Boolean {
            val timeout = if (isBluetooth) 30000L else 10000L
            val stateFlow = if (!isBluetooth) tcpClient.connectionState else bluetoothClient.connectionState
            
            Log.d(TAG, "⏳ Waiting for ${if (isBluetooth) "Bluetooth" else "Wi-Fi"} connection (timeout: ${timeout}ms)...")
            
            return try {
                kotlinx.coroutines.withTimeout(timeout) {
                    stateFlow.first { it is ConnectionState.Connected || it is ConnectionState.Error } is ConnectionState.Connected
                }
            } catch (e: Exception) {
                Log.w(TAG, "⌛ ${if (isBluetooth) "Bluetooth" else "Wi-Fi"} connection TIMEOUT after ${timeout}ms")
                false
            }
        }

        val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val activeNet = connectivityManager.activeNetwork
        val capabilities = connectivityManager.getNetworkCapabilities(activeNet)
        val isWifiActuallyOn = capabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true

        var connected = if (ip != null && isWifiActuallyOn) {
            val wifiSuccess = if (pairingToken != null) {
                val result = tcpClient.securePair(ip, device.port, pairingToken)
                if (result.isSuccess) {
                    val pairRes = result.getOrNull()!!
                    db.deviceDao().insertDevice(com.kesho.linksync.core.db.TrustedDevice(
                        deviceId = pairRes.device_id,
                        deviceName = pairRes.device_name,
                        publicKey = pairRes.public_key,
                        xPublicKey = pairRes.x_public_key,
                        tlsFingerprint = null,
                        lastSeen = System.currentTimeMillis(),
                        connectionType = "Wi-Fi",
                        lastKnownIp = ip,
                        lastKnownPort = device.port,
                        macAddress = device.macAddress
                    ))
                    isPairing.set(false)
                    tcpClient.connectAndPing(ip, device.port)
                    val conn = awaitConnection(isBluetooth = false)
                    if (!conn) tcpClient.disconnect()
                    conn
                } else {
                    isPairing.set(false)
                    false
                }
            } else {
                tcpClient.connectAndPing(ip, device.port)
                val conn = awaitConnection(isBluetooth = false)
                if (!conn) tcpClient.disconnect()
                conn
            }

            if (wifiSuccess) {
                // Keep lastKnownIp fresh so autoconnect can reach the PC without mDNS
                serviceScope.launch {
                    db.deviceDao().updateLastKnownIp(device.id, ip, device.port)
                }
            }

            if (!wifiSuccess && mac != null) {
                Log.w(TAG, "🔀 Wi-Fi connection failed, falling back to Bluetooth...")
                delay(1000)
                false
            } else {
                wifiSuccess
            }
        } else if (ip != null) {
            Log.i(TAG, "⏭️ Skipping Wi-Fi attempt (Radio is OFF or No Wi-Fi Network)")
            false
        } else {
            false
        }

        if (!connected && mac != null) {
            connected = if (pairingToken != null) {
                val result = bluetoothClient.securePair(mac, pairingToken)
                if (result.isSuccess) {
                    val pairRes = result.getOrNull()!!
                    db.deviceDao().insertDevice(com.kesho.linksync.core.db.TrustedDevice(
                        deviceId = pairRes.device_id,
                        deviceName = pairRes.device_name,
                        publicKey = pairRes.public_key,
                        xPublicKey = pairRes.x_public_key,
                        tlsFingerprint = null,
                        lastSeen = System.currentTimeMillis(),
                        connectionType = "Bluetooth",
                        lastKnownIp = null,
                        lastKnownPort = null,
                        macAddress = mac
                    ))
                    isPairing.set(false)
                    bluetoothClient.connectAndPing(mac)
                    val connected = awaitConnection(isBluetooth = true)
                    if (!connected) bluetoothClient.disconnect()
                    connected
                } else {
                    isPairing.set(false)
                    false
                }
            } else {
                bluetoothClient.connectAndPing(mac)
                val connected = awaitConnection(isBluetooth = true)
                if (!connected) bluetoothClient.disconnect()
                connected
            }
        }
        
        if (connected) {
            // Toast removed as requested for silent background operations
        }
        
        return connected
    }

    private suspend fun manualDisconnect() {
        isPairing.set(false)
        tcpClient.disconnect()
        bluetoothClient.disconnect()
        _globalStatus.value = ConnectionStatus.DISCONNECTED
        _activeMedium.value = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "LinkSync Background Service", NotificationManager.IMPORTANCE_LOW)
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(status: ConnectionStatus, medium: String?) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(status, medium))
    }

    private fun buildNotification(status: ConnectionStatus, medium: String? = null): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        var text = when (status) {
            ConnectionStatus.CONNECTED -> "LinkSync is connected"
            ConnectionStatus.CONNECTING -> "Connecting..."
            ConnectionStatus.ERROR -> "Connection Error"
            ConnectionStatus.DISCONNECTED -> "Disconnected"
        }

        val syncActionIntent = Intent(this, GhostSyncActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
        }
        val syncPendingIntent = PendingIntent.getActivity(this, 1, syncActionIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LinkSync")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .addAction(NotificationCompat.Action(0, "Sync", syncPendingIntent))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun showSyncBubble(content: String, mime: String, hash: String) {
        if (floatingBubble != null) {
            try { windowManager.removeView(floatingBubble) } catch (e: Exception) {}
        }
 
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
 
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 100
        }
 
        val bubble = TextView(this).apply {
            text = if (mime == "image/png") "🖼️ Tap to Paste Image from PC" else "📋 Tap to Copy from PC"
            setBackgroundColor(android.graphics.Color.parseColor("#2196F3"))
            setTextColor(android.graphics.Color.WHITE)
            setPadding(48, 24, 48, 24)
            textSize = 15f
            elevation = 15f
            setOnClickListener {
                try {
                    Log.i(TAG, "🖱️ Bubble clicked. Type: $mime")
                    
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    
                    val clip = if (mime == "image/png") {
                        val bytes = Base64.decode(content, Base64.DEFAULT)
                        val uri = saveImageToCache(bytes, hash)
                        if (uri != null) {
                            ClipData.newUri(contentResolver, "LinkSync", uri)
                        } else null
                    } else {
                        ClipData.newPlainText("LinkSync", content)
                    }
 
                    if (clip != null) {
                        clipboard.setPrimaryClip(clip)
                        Log.i(TAG, "✅ Data copied to system clipboard")
                    }
                    
                    text = "✅ Synced!"
                    setBackgroundColor(android.graphics.Color.parseColor("#4CAF50"))
                    
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        try { windowManager.removeView(floatingBubble) } catch (e: Exception) {}
                        floatingBubble = null
                    }, 1500)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to copy via bubble: ${e.message}")
                    try { windowManager.removeView(floatingBubble) } catch (e: Exception) {}
                    floatingBubble = null
                }
            }
        }

        try {
            windowManager.addView(bubble, params)
            floatingBubble = bubble
            serviceScope.launch {
                delay(15_000)
                serviceScope.launch(Dispatchers.Main) {
                    if (floatingBubble == bubble) {
                        try { windowManager.removeView(bubble) } catch (e: Exception) {}
                        floatingBubble = null
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not show sync bubble: ${e.message}. Missing permission?")
        }
    }

    private fun setupScreenshotObserver() {
        screenshotObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                serviceScope.launch {
                    delay(800)
                    checkForNewScreenshots()
                }
            }
        }
        
        contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            screenshotObserver!!
        )
        Log.i(TAG, "📸 Screenshot Watcher Active (MediaStore Observer)")
    }
 
    private fun checkForNewScreenshots() {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Images.Media.RELATIVE_PATH else MediaStore.Images.Media.DATA
        )
 
        val sortOrder = "${MediaStore.Images.Media.DATE_TAKEN} DESC"
        
        contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            sortOrder
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val pathColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                } else {
                    cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)
                }
 
                val id = cursor.getLong(idColumn)
                val path = cursor.getString(pathColumn)
                
                Log.d(TAG, "📸 Watching gallery: ID=$id, Path=$path")
                
                val isScreenshot = path.contains("Screenshots", ignoreCase = true) || 
                                  path.contains("DCIM/Screenshots", ignoreCase = true) ||
                                  path.contains("Pictures/Screenshots", ignoreCase = true)
                
                if (isScreenshot && id != lastObservedScreenshotId) {
                    lastObservedScreenshotId = id
                    val contentUri = android.content.ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    Log.i(TAG, "📸 ✅ AUTO-SYNC: Detected new screenshot at $contentUri (Path: $path)")
                    
                    serviceScope.launch {
                        handleLocalImageChange(contentUri)
                    }
                }
            }
        }
    }
}
