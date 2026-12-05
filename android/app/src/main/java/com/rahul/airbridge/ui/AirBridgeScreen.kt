package com.rahul.airbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.rahul.airbridge.network.DiscoveredMac

@Composable
fun AirBridgeScreen(
    discoveredMacs: List<DiscoveredMac>,
    host: String,
    port: String,
    pin: String,
    isConnected: Boolean,
    statusMessage: String,
    urlInput: String,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onPinChange: (String) -> Unit,
    onUrlChange: (String) -> Unit,
    onSelectMac: (DiscoveredMac) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onSyncClipboard: () -> Unit,
    onSendFile: () -> Unit,
    onSendUrl: () -> Unit,
    onToggleVoiceCall: () -> Unit,
    voiceCallActive: Boolean,
    onOpenNotificationSettings: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("AirBridge", style = MaterialTheme.typography.headlineMedium)
        Text(
            text = statusMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (discoveredMacs.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Nearby Macs on Wi-Fi", style = MaterialTheme.typography.titleMedium)
                    discoveredMacs.forEach { mac ->
                        OutlinedButton(
                            onClick = { onSelectMac(mac) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("${mac.name} (${mac.host}:${mac.port})")
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Pair with Mac", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = host,
                    onValueChange = onHostChange,
                    label = { Text("Mac IP Address") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = port,
                        onValueChange = onPortChange,
                        label = { Text("Port") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = pin,
                        onValueChange = onPinChange,
                        label = { Text("6-Digit PIN") },
                        singleLine = true,
                        modifier = Modifier.weight(1.5f)
                    )
                }
                if (!isConnected) {
                    Button(onClick = onConnect, modifier = Modifier.fillMaxWidth()) {
                        Text("Connect to Mac")
                    }
                } else {
                    OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
                        Text("Disconnect")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Continuity Actions", style = MaterialTheme.typography.titleMedium)
                Button(
                    onClick = onSyncClipboard,
                    enabled = isConnected,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Send Android Clipboard to Mac")
                }
                Button(
                    onClick = onSendFile,
                    enabled = isConnected,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("AirDrop File to Mac")
                }
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = onUrlChange,
                    label = { Text("URL to open on Mac") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = onSendUrl,
                    enabled = isConnected && urlInput.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Open URL on Mac")
                }
                OutlinedButton(
                    onClick = onToggleVoiceCall,
                    enabled = isConnected,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (voiceCallActive) "End Wi-Fi Voice Call" else "Start Wi-Fi Voice Call")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Notifications & Calls", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Allow Notification Access so Android notifications mirror to your Mac.",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(
                    onClick = onOpenNotificationSettings,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Enable Notification Mirroring")
                }
            }
        }
    }
}
