package com.example.pearchat.ui.components

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.pearchat.ui.theme.PearDarkGreen
import com.example.pearchat.ui.theme.PearTextSecondary

enum class CallPermissionRequirement {
    AUDIO_ONLY,
    VIDEO_AND_AUDIO
}

class CallPermissionRequester(
    private val onRequest: (CallPermissionRequirement, () -> Unit) -> Unit
) {
    fun runWithPermissions(
        requireVideo: Boolean,
        onGranted: () -> Unit
    ) {
        val req = if (requireVideo) {
            CallPermissionRequirement.VIDEO_AND_AUDIO
        } else {
            CallPermissionRequirement.AUDIO_ONLY
        }
        onRequest(req, onGranted)
    }
}

@Composable
fun rememberCallPermissionRequester(): CallPermissionRequester {
    val context = LocalContext.current
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var activeRequirement by remember { mutableStateOf<CallPermissionRequirement?>(null) }
    var showDeniedDialog by remember { mutableStateOf(false) }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val req = activeRequirement ?: CallPermissionRequirement.AUDIO_ONLY
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            hasPermission(context, Manifest.permission.RECORD_AUDIO)
        val camGranted = req == CallPermissionRequirement.AUDIO_ONLY ||
            results[Manifest.permission.CAMERA] == true ||
            hasPermission(context, Manifest.permission.CAMERA)

        if (micGranted && camGranted) {
            val action = pendingAction
            pendingAction = null
            activeRequirement = null
            action?.invoke()
        } else {
            showDeniedDialog = true
        }
    }

    if (showDeniedDialog) {
        PermissionRationaleDialog(
            requireVideo = activeRequirement == CallPermissionRequirement.VIDEO_AND_AUDIO,
            onDismiss = {
                showDeniedDialog = false
                pendingAction = null
                activeRequirement = null
            },
            onRetry = {
                showDeniedDialog = false
                val req = activeRequirement ?: CallPermissionRequirement.AUDIO_ONLY
                launcher.launch(requiredPermissionsFor(req))
            },
            onOpenSettings = {
                showDeniedDialog = false
                pendingAction = null
                activeRequirement = null
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                }
                context.startActivity(intent)
            }
        )
    }

    return remember(context, launcher) {
        CallPermissionRequester { requirement, onGranted ->
            val needed = missingPermissionsFor(context, requirement)
            if (needed.isEmpty()) {
                onGranted()
            } else {
                activeRequirement = requirement
                pendingAction = onGranted
                launcher.launch(needed)
            }
        }
    }
}

@Composable
private fun PermissionRationaleDialog(
    requireVideo: Boolean,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                text = "Arama İzni Gerekli",
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = if (requireVideo) {
                        "Görüntülü arama yapabilmeniz için kamera ve mikrofon izni vermeniz gerekiyor."
                    } else {
                        "Sesli arama yapabilmeniz için mikrofon izni vermeniz gerekiyor."
                    },
                    style = MaterialTheme.typography.bodyLarge
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Mic, contentDescription = null, tint = PearDarkGreen, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Sesiniz karşıya net gitsin diye Mikrofon", style = MaterialTheme.typography.bodyMedium, color = PearTextSecondary)
                }
                if (requireVideo) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Videocam, contentDescription = null, tint = PearDarkGreen, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Karşılıklı görüntü için Kamera", style = MaterialTheme.typography.bodyMedium, color = PearTextSecondary)
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Notifications, contentDescription = null, tint = PearDarkGreen, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Gelen aramaları görebilmeniz için Bildirimler", style = MaterialTheme.typography.bodyMedium, color = PearTextSecondary)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onRetry,
                colors = ButtonDefaults.buttonColors(containerColor = PearDarkGreen),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("permission_retry_button")
            ) {
                Text("Tekrar İzin Ver", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("permission_settings_button")
                ) {
                    Text("Ayarlar")
                }
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("permission_cancel_button")
                ) {
                    Text("Kapat")
                }
            }
        }
    )
}

private fun hasPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private fun requiredPermissionsFor(requirement: CallPermissionRequirement): Array<String> = buildList {
    add(Manifest.permission.RECORD_AUDIO)
    if (requirement == CallPermissionRequirement.VIDEO_AND_AUDIO) {
        add(Manifest.permission.CAMERA)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}.toTypedArray()

private fun missingPermissionsFor(
    context: Context,
    requirement: CallPermissionRequirement
): Array<String> = requiredPermissionsFor(requirement)
    .filterNot { hasPermission(context, it) }
    .toTypedArray()
