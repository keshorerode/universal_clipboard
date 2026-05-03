package com.kesho.linksync.features.connectivity

import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextDecoration
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kesho.linksync.core.db.TrustedDevice
import com.kesho.linksync.core.model.DeviceInfo
import com.kesho.linksync.core.model.DiscoverySource
import com.kesho.linksync.features.connectivity.ui.PermissionOnboardingScreen
import com.kesho.linksync.features.connectivity.ui.QrScanner
import com.kesho.linksync.ui.theme.StatusConnected
import com.kesho.linksync.ui.theme.StatusDisconnected
import com.kesho.linksync.ui.theme.StatusScanning
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectivityScreen(viewModel: ConnectivityViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    var isSettingsOpen by remember { mutableStateOf(false) }

    // 🛡️ Consolidated Permissions (matching user screenshot requirements)
    val requiredPermissions = remember {
        val list = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_SCAN)
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
            list.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.READ_MEDIA_IMAGES)
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        list.toTypedArray()
    }

    var permissionsGranted by remember {
        mutableStateOf(requiredPermissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        })
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        permissionsGranted = result.values.all { it }
        if (permissionsGranted) {
            viewModel.processIntent(ConnectivityIntent.StartDiscovery)
        } else {
            viewModel.processIntent(ConnectivityIntent.SetError("Some permissions were denied. LinkSync may not work correctly."))
        }
    }

    // Auto-discovery if permissions are already there
    LaunchedEffect(permissionsGranted) {
        if (permissionsGranted) {
            viewModel.processIntent(ConnectivityIntent.StartDiscovery)
        }
    }

    // 🗺️ NAVIGATION LOGIC: First-time user onboarding
    if (!permissionsGranted && state.trustedDevices.isEmpty()) {
        PermissionOnboardingScreen(onGrantAll = {
            permissionLauncher.launch(requiredPermissions)
        })
        return
    }

    LaunchedEffect(state.errorEvent) {
        state.errorEvent?.let { errorEvent ->
            snackbarHostState.showSnackbar(errorEvent.message)
            viewModel.processIntent(ConnectivityIntent.DismissError)
        }
    }

    if (state.isScannerOpen) {
        Box(modifier = Modifier.fillMaxSize()) {
            QrScanner(
                onCodeScanned = { rawValue ->
                    viewModel.updateScannerStatus(false)
                    try {
                        val json = JSONObject(rawValue)
                        val ip = json.optString("ip", "")
                        val port = json.optInt("port", 12716)
                        val token = json.optString("pairing_token", "")
                        val mac = json.optString("bluetooth_mac", "").takeIf { it.isNotEmpty() }
                        if (ip.isNotEmpty() && token.isNotEmpty()) {
                            viewModel.processIntent(ConnectivityIntent.PairDevice(ip, port, token, mac))
                        } else {
                            viewModel.processIntent(ConnectivityIntent.SetError("Invalid QR code format"))
                        }
                    } catch (e: Exception) {
                        viewModel.processIntent(ConnectivityIntent.SetError("Failed to parse QR: ${e.message}"))
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            Button(
                onClick = { viewModel.updateScannerStatus(false) },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(32.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error
                )
            ) {
                Text("Cancel")
            }
        }
        return
    }

    if (isSettingsOpen) {
        SettingsView(
            viewModel = viewModel,
            state = state,
            onBack = { isSettingsOpen = false }
        )
        return
    }

    DashboardView(
        state = state,
        snackbarHostState = snackbarHostState,
        onSettingsClick = { isSettingsOpen = true },
        onPairClick = {
            if (permissionsGranted) {
                viewModel.updateScannerStatus(true)
            } else {
                permissionLauncher.launch(requiredPermissions)
            }
        }
    )
}

@Composable
fun DashboardView(
    state: ConnectivityState,
    snackbarHostState: SnackbarHostState,
    onSettingsClick: () -> Unit,
    onPairClick: () -> Unit
) {
    var expandedCard by remember { mutableStateOf<String?>(null) }
    
    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // Header
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "LinkSync",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Black,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Home",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(8.dp))
                            Box(modifier = Modifier.size(4.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurfaceVariant))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (state.connectionStatus == ConnectionStatus.CONNECTED) "Device Connected" else "Waiting for Connection",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    IconButton(
                        onClick = onSettingsClick,
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Settings,
                            contentDescription = "Settings",
                            tint = MaterialTheme.colorScheme.onBackground
                        )
                    }
                }
            }

            // Big Blue Pair Button with Pulse Highlight
            if (state.trustedDevices.isEmpty()) {
                item {
                    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
                    val scale by infiniteTransition.animateFloat(
                        initialValue = 1f,
                        targetValue = 1.05f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(1200, easing = FastOutSlowInEasing),
                            repeatMode = RepeatMode.Reverse
                        ),
                        label = "scale"
                    )
                    
                    val glowAlpha by infiniteTransition.animateFloat(
                        initialValue = 0.3f,
                        targetValue = 0.8f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(1200, easing = FastOutSlowInEasing),
                            repeatMode = RepeatMode.Reverse
                        ),
                        label = "glow"
                    )

                    Button(
                        onClick = onPairClick,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(64.dp)
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                            }
                            .border(
                                width = 2.dp,
                                color = MaterialTheme.colorScheme.primary.copy(alpha = glowAlpha),
                                shape = RoundedCornerShape(20.dp)
                            )
                            .shadow(
                                elevation = (glowAlpha * 12).dp,
                                shape = RoundedCornerShape(20.dp),
                                spotColor = MaterialTheme.colorScheme.primary
                            ),
                        shape = RoundedCornerShape(20.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Filled.QrCodeScanner,
                                contentDescription = "Scan QR Code",
                                modifier = Modifier.size(24.dp),
                                tint = Color.White
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = "Scan QR to Pair",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                }
            }


            // Pairing Progress
            if (state.isPairing) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                        ),
                        shape = RoundedCornerShape(24.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 3.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.width(16.dp))
                            Text(
                                text = "Pairing in progress...",
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                        }
                    }
                }
            }
            
            // Auto Discovering text hidden unless scanning
            if (state.isScanning && state.connectionStatus != ConnectionStatus.CONNECTED) {
               item {
                   Row(
                       modifier = Modifier.fillMaxWidth(),
                       horizontalArrangement = Arrangement.Center,
                       verticalAlignment = Alignment.CenterVertically
                   ) {
                       CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.primary)
                       Spacer(Modifier.width(8.dp))
                       Text(
                           "Auto-discovering nearby PCs (mDNS → BLE)...",
                           style = MaterialTheme.typography.bodySmall,
                           color = MaterialTheme.colorScheme.onSurfaceVariant
                       )
                   }
               }
            }

            // Trust Manager Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { expandedCard = if (expandedCard == "trust") null else "trust" },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Column(modifier = Modifier.padding(24.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Box(
                                modifier = Modifier
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.1f), RoundedCornerShape(12.dp))
                                    .padding(10.dp)
                            ) {
                                Icon(Icons.Filled.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                        
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Trust Manager",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "${state.trustedDevices.size} Devices Bonded",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        
                        androidx.compose.animation.AnimatedVisibility(visible = expandedCard == "trust") {
                            Column(modifier = Modifier.padding(top = 16.dp).fillMaxWidth()) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f), thickness = 1.dp)
                                Spacer(modifier = Modifier.height(16.dp))
                                state.trustedDevices.forEach { device ->
                                    Box(modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background, RoundedCornerShape(12.dp)).padding(16.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(Icons.Filled.Smartphone, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(12.dp))
                                            Text(device.deviceName, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onBackground)
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(8.dp))
                                }
                            }
                        }
                    }
                }
            }

            // Session Status Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { expandedCard = if (expandedCard == "session") null else "session" },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Column(modifier = Modifier.padding(24.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Box(
                                modifier = Modifier
                                    .background(if (state.connectionStatus == ConnectionStatus.CONNECTED) StatusConnected.copy(alpha=0.1f) else MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                                    .padding(10.dp)
                            ) {
                                Icon(Icons.Filled.Analytics, contentDescription = null, tint = if (state.connectionStatus == ConnectionStatus.CONNECTED) StatusConnected else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Session Status",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        
                        Row(verticalAlignment = Alignment.CenterVertically) {
                           Text(
                               text = if (state.connectionStatus == ConnectionStatus.CONNECTED) "Encrypted • " else "Standard • ",
                               style = MaterialTheme.typography.bodyMedium,
                               color = MaterialTheme.colorScheme.onSurfaceVariant
                           )
                           
                           if (state.connectionStatus == ConnectionStatus.CONNECTED) {
                               val infiniteTransition = rememberInfiniteTransition()
                               val alpha by infiniteTransition.animateFloat(
                                   initialValue = 0.6f,
                                   targetValue = 1f,
                                   animationSpec = infiniteRepeatable(
                                       animation = tween(1500, easing = LinearEasing),
                                       repeatMode = RepeatMode.Reverse
                                   )
                               )
                               Text(
                                   text = "Active via ${state.activeMedium ?: "Wi-Fi"}",
                                   style = MaterialTheme.typography.bodyMedium,
                                   fontWeight = FontWeight.Bold,
                                   color = StatusConnected.copy(alpha = alpha)
                               )
                           } else {
                               Text(
                                   text = "Idle",
                                   style = MaterialTheme.typography.bodyMedium,
                                   color = MaterialTheme.colorScheme.onSurfaceVariant
                               )
                           }
                        }
                        
                        androidx.compose.animation.AnimatedVisibility(visible = expandedCard == "session") {
                            Column(modifier = Modifier.padding(top = 16.dp).fillMaxWidth()) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f), thickness = 1.dp)
                                Spacer(modifier = Modifier.height(16.dp))
                                Box(modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background, RoundedCornerShape(16.dp)).padding(16.dp)) {
                                    Column {
                                        Text("CONNECTION MEDIUMS", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.onSurfaceVariant, letterSpacing = 1.sp)
                                        Spacer(Modifier.height(12.dp))
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            val activeMd = state.activeMedium ?: "Wi-Fi"
                                            listOf("Wi-Fi", "Bluetooth").forEach { m ->
                                                val isActive = activeMd == m && state.connectionStatus == ConnectionStatus.CONNECTED
                                                Box(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .background(if(isActive) StatusConnected.copy(alpha=0.1f) else MaterialTheme.colorScheme.surfaceVariant)
                                                        .border(1.dp, if(isActive) StatusConnected.copy(alpha=0.3f) else Color.Transparent, RoundedCornerShape(8.dp))
                                                        .padding(horizontal = 12.dp, vertical = 6.dp)
                                                ) {
                                                    Text(m, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = if(isActive) StatusConnected else MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Sync Storage Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { expandedCard = if (expandedCard == "storage") null else "storage" },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Column(modifier = Modifier.padding(24.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Box(
                                modifier = Modifier
                                    .background(Color(0xFFA855F7).copy(alpha = 0.1f), RoundedCornerShape(12.dp))
                                    .padding(10.dp)
                            ) {
                                Icon(Icons.Filled.Storage, contentDescription = null, tint = Color(0xFFA855F7))
                            }
                        }
                        
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Sync Storage",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "2.4 GB used",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        
                        androidx.compose.animation.AnimatedVisibility(visible = expandedCard == "storage") {
                            Column(modifier = Modifier.padding(top = 16.dp).fillMaxWidth()) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f), thickness = 1.dp)
                                Spacer(modifier = Modifier.height(16.dp))
                                // Linebars
                                LineBar(label = "Used Storage", percentage = 0.12f, color = Color(0xFFA855F7))
                                Spacer(modifier = Modifier.height(12.dp))
                                LineBar(label = "Available", percentage = 0.88f, color = MaterialTheme.colorScheme.surfaceVariant)
                            }
                        }
                    }
                }
            }
            
            item { Spacer(Modifier.height(30.dp)) }
        }
    }
}

@Composable
fun LineBar(label: String, percentage: Float, color: Color) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Black,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                letterSpacing = 1.sp
            )
            Text(
                text = "${(percentage * 100).toInt()}%",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Black,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                letterSpacing = 1.sp
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(percentage)
                    .height(8.dp)
                    .background(color, RoundedCornerShape(4.dp))
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsView(
    viewModel: ConnectivityViewModel,
    state: ConnectivityState,
    onBack: () -> Unit
) {
    var expandedSyncActivity by remember { mutableStateOf(false) }
    var expandedAppInfo by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { 
                    Text("Settings", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineSmall) 
                },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.padding(start=8.dp).background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp))) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                )
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            item { Spacer(Modifier.height(8.dp)) }

            // Device Identity
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Column(modifier = Modifier.padding(24.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Smartphone, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(12.dp))
                            Text("Phone Identity", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onBackground)
                        }
                        Spacer(Modifier.height(20.dp))
                        Box(modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background, RoundedCornerShape(16.dp)).padding(16.dp)) {
                            Column {
                                Text("DEVICE NAME", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.onSurfaceVariant, letterSpacing = 1.sp)
                                Spacer(Modifier.height(4.dp))
                                Text(viewModel.myDeviceName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Box(modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background, RoundedCornerShape(16.dp)).padding(16.dp)) {
                            Column {
                                Text("DEVICE ID", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.onSurfaceVariant, letterSpacing = 1.sp)
                                Spacer(Modifier.height(4.dp))
                                val rawId = viewModel.myDeviceId
                                val maskedId = if(rawId.length > 8) "${rawId.take(3)}**********${rawId.takeLast(3)}" else rawId
                                Text(maskedId, style = MaterialTheme.typography.bodyMedium, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }

            // Trusted PCs Management
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Column(modifier = Modifier.padding(24.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Laptop, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(12.dp))
                            Text("Trusted PCs Management", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onBackground)
                        }
                        
                        if (state.trustedDevices.isEmpty()) {
                            Spacer(Modifier.height(16.dp))
                            Text("No PCs bonded yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            Spacer(Modifier.height(20.dp))
                            state.trustedDevices.forEach { device ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(MaterialTheme.colorScheme.background, RoundedCornerShape(16.dp))
                                        .padding(16.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            modifier = Modifier
                                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                                                .padding(10.dp)
                                        ) {
                                            Icon(Icons.Filled.Laptop, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Spacer(Modifier.width(16.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(device.deviceName, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onBackground)
                                            val dId = device.deviceId
                                            val maskedDId = if(dId.length > 8) "${dId.take(3)}**********${dId.takeLast(3)}" else dId
                                            Text(maskedDId, style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        IconButton(
                                            onClick = { viewModel.removeTrustedDevice(device.deviceId) },
                                            modifier = Modifier.background(Color.Red.copy(alpha=0.1f), RoundedCornerShape(12.dp))
                                        ) {
                                            Icon(Icons.Filled.Delete, contentDescription = "Remove", tint = Color.Red, modifier = Modifier.size(20.dp))
                                        }
                                    }
                                }
                                Spacer(Modifier.height(12.dp))
                            }
                        }
                    }
                }
            }

            // Sync Activity (Recent) - Accordion
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { expandedSyncActivity = !expandedSyncActivity },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Column(modifier = Modifier.padding(24.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.GraphicEq, contentDescription = null, tint = Color(0xFFA855F7))
                                Spacer(Modifier.width(12.dp))
                                Text("Sync Activity (Recent)", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onBackground)
                            }
                            Icon(
                                imageVector = if (expandedSyncActivity) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        
                        androidx.compose.animation.AnimatedVisibility(visible = expandedSyncActivity) {
                            Column {
                                Spacer(Modifier.height(20.dp))
                                if (state.clipboardHistory.isEmpty()) {
                                    Text("No recent sync activity found.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                                } else {
                                    state.clipboardHistory.forEach { entry ->
                                        val isSent = entry.sourceDevice == "self"
                                        val isImage = entry.mimeType == "image/png"
                                        Card(
                                            modifier = Modifier.fillMaxWidth(),
                                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.background),
                                            shape = RoundedCornerShape(20.dp)
                                        ) {
                                            Column(modifier = Modifier.padding(16.dp)) {
                                               Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                                   Text(
                                                       text = if(isSent) "SENT TO PC" else "RECEIVED",
                                                       style = MaterialTheme.typography.labelSmall,
                                                       fontWeight = FontWeight.Black,
                                                       letterSpacing = 1.sp,
                                                       color = if(isSent) MaterialTheme.colorScheme.primary else StatusConnected,
                                                       modifier = Modifier.background((if(isSent) MaterialTheme.colorScheme.primary else StatusConnected).copy(alpha=0.1f), RoundedCornerShape(8.dp)).padding(horizontal=8.dp, vertical=4.dp)
                                                   )
                                                   Text(
                                                       text = android.text.format.DateFormat.format("HH:mm:ss", entry.timestamp).toString(),
                                                       style = MaterialTheme.typography.labelSmall,
                                                       fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                                       color = MaterialTheme.colorScheme.onSurfaceVariant
                                                   )
                                               }
                                               Spacer(Modifier.height(12.dp))
                                               Box(modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp)).padding(12.dp)) {
                                                   if (isImage) {
                                                       Row(verticalAlignment = Alignment.CenterVertically) {
                                                           Icon(Icons.Filled.Image, contentDescription=null, tint=Color(0xFFF59E0B), modifier = Modifier.size(16.dp))
                                                           Spacer(Modifier.width(8.dp))
                                                           Text("Synced Image Content", style=MaterialTheme.typography.labelSmall, fontWeight=FontWeight.Bold, color=Color(0xFFF59E0B))
                                                       }
                                                   } else {
                                                       Text(entry.content, style = MaterialTheme.typography.labelSmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, color=MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                                   }
                                               }
                                            }
                                        }
                                        Spacer(Modifier.height(8.dp))
            }

                                }
                            }
                        }
                    }
                }
            }

            // App Info & Performance Card
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { expandedAppInfo = !expandedAppInfo },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Column(modifier = Modifier.padding(24.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Text("App Info & Performance", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onBackground)
                            }
                            Icon(
                                imageVector = if (expandedAppInfo) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        androidx.compose.animation.AnimatedVisibility(visible = expandedAppInfo) {
                            Column {
                                Spacer(Modifier.height(20.dp))
                                Text(
                                    text = "LinkSync is basically Apple's Universal Clipboard, but custom-built for Windows and Android. You can copy text, links, or photos on your phone, and instantly hit Ctrl+V on your PC to paste it. What makes it special is that it doesn't need the internet or the cloud—it beams the data peer-to-peer using Wi-Fi, and if there's no Wi-Fi, it seamlessly falls back to Bluetooth. Plus, everything is secured with military-grade, end-to-end encryption, so nobody can intercept your clipboard data.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = 18.sp
                                )
                                
                                Spacer(Modifier.height(24.dp))
                                Text("TRANSFER LATENCY (ESTIMATED)", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.primary, letterSpacing = 1.sp)
                                Spacer(Modifier.height(12.dp))
                                
                                // Wi-Fi Table
                                LatencyTable(
                                    title = "Wi-Fi (mDNS/TCP)",
                                    textColor = MaterialTheme.colorScheme.onBackground,
                                    rows = listOf(
                                        "Clipboard (Text)" to "~40 ms",
                                        "Screenshot (~2MB)" to "~350 ms"
                                    )
                                )
                                
                                Spacer(Modifier.height(16.dp))
                                
                                // Bluetooth Table
                                LatencyTable(
                                    title = "Bluetooth (RFCOMM)",
                                    textColor = MaterialTheme.colorScheme.onBackground,
                                    rows = listOf(
                                        "Clipboard (Text)" to "~180 ms",
                                        "Screenshot (~2MB)" to "~7,200 ms"
                                    )
                                )

                                Spacer(Modifier.height(32.dp))
                                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 1.dp)
                                Spacer(Modifier.height(16.dp))

                                val uriHandler = LocalUriHandler.current
                                Text(
                                    text = buildAnnotatedString {
                                        append("Developed by: ")
                                        withStyle(style = SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline)) {
                                            append("Keshore Venkatachalam Murugesan")
                                        }
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Black,
                                    modifier = Modifier.clickable { 
                                        uriHandler.openUri("https://www.linkedin.com/in/keshorevm/") 
                                    }
                                )
                                Text("v1.0.0-stable", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha=0.5f))
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(40.dp)) }
        }
    }
}

@Composable
fun LatencyTable(title: String, textColor: androidx.compose.ui.graphics.Color, rows: List<Pair<String, String>>) {
    androidx.compose.foundation.layout.Column(
        modifier = androidx.compose.ui.Modifier
            .fillMaxWidth()
            .background(androidx.compose.material3.MaterialTheme.colorScheme.background, androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
            .border(1.dp, androidx.compose.material3.MaterialTheme.colorScheme.surfaceVariant, androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
            .padding(16.dp)
    ) {
        androidx.compose.material3.Text(title, style = androidx.compose.material3.MaterialTheme.typography.labelSmall, fontWeight = androidx.compose.ui.text.font.FontWeight.Black, color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant)
        androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(12.dp))
        rows.forEachIndexed { index, pair ->
            androidx.compose.foundation.layout.Row(modifier = androidx.compose.ui.Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween) {
                androidx.compose.material3.Text(pair.first, style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant)
                androidx.compose.material3.Text(pair.second, style = androidx.compose.material3.MaterialTheme.typography.bodySmall, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = textColor)
            }
            if (index < rows.size - 1) {
                androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(8.dp))
                androidx.compose.material3.HorizontalDivider(color = androidx.compose.material3.MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), thickness = 0.5.dp)
                androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(8.dp))
            }
        }
    }
}
