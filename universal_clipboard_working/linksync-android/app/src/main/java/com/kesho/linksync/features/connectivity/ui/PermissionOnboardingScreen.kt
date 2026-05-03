package com.kesho.linksync.features.connectivity.ui

import android.Manifest
import android.os.Build
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun PermissionOnboardingScreen(
    onGrantAll: () -> Unit
) {
    val permissions = remember {
        mutableListOf(
            PermissionItem(
                title = "Nearby Devices",
                reason = "Discover and connect to your PC via Bluetooth.",
                icon = Icons.Default.Bluetooth,
                color = Color(0xFF60A5FA),
                permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Manifest.permission.BLUETOOTH_SCAN
                } else {
                    Manifest.permission.BLUETOOTH
                }
            ),
            PermissionItem(
                title = "Location",
                reason = "Required for Wi-Fi discovery and Bluetooth search.",
                icon = Icons.Default.LocationOn,
                color = Color(0xFFF87171),
                permission = Manifest.permission.ACCESS_FINE_LOCATION
            ),
            PermissionItem(
                title = "Camera",
                reason = "Scan the registration QR code on your PC screen.",
                icon = Icons.Default.PhotoCamera,
                color = Color(0xFF34D399),
                permission = Manifest.permission.CAMERA
            ),
            PermissionItem(
                title = "Photos & Videos",
                reason = "Synchronize your screenshots across devices automatically.",
                icon = Icons.Default.Image,
                color = Color(0xFFFB923C),
                permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Manifest.permission.READ_MEDIA_IMAGES
                } else {
                    Manifest.permission.READ_EXTERNAL_STORAGE
                }
            ),
            PermissionItem(
                title = "Notifications",
                reason = "Keeps your connection alive and alerts you of data sync.",
                icon = Icons.Default.NotificationsActive,
                color = Color(0xFFA78BFA),
                permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Manifest.permission.POST_NOTIFICATIONS
                } else {
                    null // Granted by default on older versions
                }
            )
        ).filter { it.permission != null }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF020617)) // Slate-950
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp)
        ) {
            Spacer(modifier = Modifier.height(48.dp))
            
            // Header
            Text(
                text = "Welcome to LinkSync",
                style = MaterialTheme.typography.headlineLarge,
                color = Color.White,
                fontWeight = FontWeight.Black,
                letterSpacing = (-1).sp
            )
            
            Text(
                text = "Let's set up the permissions needed to keep your devices in sync.",
                style = MaterialTheme.typography.bodyLarge,
                color = Color(0xFFA1A1AA), // Slate-400
                modifier = Modifier.padding(top = 8.dp)
            )

            Spacer(modifier = Modifier.height(32.dp))

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(permissions) { item ->
                    PermissionCard(item)
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Action Button
            Button(
                onClick = onGrantAll,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .clip(RoundedCornerShape(24.dp)),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF2563EB) // Blue-600
                ),
                shape = RoundedCornerShape(24.dp)
            ) {
                Text(
                    text = "Grant & Get Started",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            }
            
            Spacer(modifier = Modifier.height(16.dp))
            
            Text(
                text = "LinkSync values your privacy. No data is stored on our servers.",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF475569), // Slate-500
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
fun PermissionCard(item: PermissionItem) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(Color(0xFF0F172A)) // Slate-900
            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(28.dp))
            .padding(20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(item.color.copy(alpha = 0.1f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = item.icon,
                contentDescription = null,
                tint = item.color,
                modifier = Modifier.size(24.dp)
            )
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = item.reason,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF64748B), // Slate-500
                lineHeight = 16.sp,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        
        Icon(
            imageVector = Icons.Default.CheckCircle,
            contentDescription = null,
            tint = Color(0xFF1E293B), // Slate-800
            modifier = Modifier.size(20.dp)
        )
    }
}

data class PermissionItem(
    val title: String,
    val reason: String,
    val icon: ImageVector,
    val color: Color,
    val permission: String?
)
