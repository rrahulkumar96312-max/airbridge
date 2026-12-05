package com.rahul.airbridge

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.rahul.airbridge.network.AirBridgeClient
import com.rahul.airbridge.network.DiscoveryManager
import com.rahul.airbridge.service.AirBridgeService
import com.rahul.airbridge.ui.AirBridgeScreen
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private lateinit var discoveryManager: DiscoveryManager

    private var host by mutableStateOf("")
    private var port by mutableStateOf("3030")
    private var pin by mutableStateOf("")
    private var urlInput by mutableStateOf("https://")
    private var isConnected by mutableStateOf(AirBridgeClient.isConnected)
    private var voiceCallActive by mutableStateOf(AirBridgeService.isVoiceActive)
    private var statusMessage by mutableStateOf("Looking for Mac on Wi-Fi...")

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) uploadUriToMac(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        discoveryManager = DiscoveryManager(this)
        requestNeededPermissions()

        AirBridgeClient.onConnectionChanged = { connected, msg ->
            runOnUiThread {
                isConnected = connected
                statusMessage = msg
            }
        }
        AirBridgeService.onVoiceStateChanged = { active ->
            runOnUiThread { voiceCallActive = active }
        }

        handleShareIntent(intent)

        setContent {
            val discoveredMacs by discoveryManager.devices.collectAsState()
            MaterialTheme {
                Surface {
                    AirBridgeScreen(
                        discoveredMacs = discoveredMacs,
                        host = host,
                        port = port,
                        pin = pin,
                        isConnected = isConnected,
                        statusMessage = statusMessage,
                        urlInput = urlInput,
                        onHostChange = { host = it },
                        onPortChange = { port = it },
                        onPinChange = { pin = it },
                        onUrlChange = { urlInput = it },
                        onSelectMac = { mac ->
                            host = mac.host
                            port = mac.port.toString()
                            statusMessage = "Selected ${mac.name}. Enter PIN from Mac."
                        },
                        onConnect = { connectToMac() },
                        onDisconnect = { disconnectFromMac() },
                        onSyncClipboard = { syncCurrentClipboard() },
                        onSendFile = { filePickerLauncher.launch("*/*") },
                        onSendUrl = {
                            AirBridgeClient.sendUrl(urlInput.trim())
                            statusMessage = "Sent URL to Mac"
                        },
                        onToggleVoiceCall = {
                            val action = if (voiceCallActive) {
                                AirBridgeService.ACTION_VOICE_STOP
                            } else {
                                AirBridgeService.ACTION_VOICE_START
                            }
                            startService(Intent(this, AirBridgeService::class.java).apply {
                                this.action = action
                            })
                        },
                        voiceCallActive = voiceCallActive,
                        onOpenNotificationSettings = {
                            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        }
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        discoveryManager.startDiscovery()
    }

    override fun onStop() {
        super.onStop()
        discoveryManager.stopDiscovery()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun connectToMac() {
        val parsedPort = port.toIntOrNull() ?: 3030
        if (host.isBlank() || pin.isBlank()) {
            statusMessage = "Enter Mac IP and 6-digit PIN"
            return
        }
        val serviceIntent = Intent(this, AirBridgeService::class.java).apply {
            action = AirBridgeService.ACTION_CONNECT
            putExtra(AirBridgeService.EXTRA_HOST, host.trim())
            putExtra(AirBridgeService.EXTRA_PORT, parsedPort)
            putExtra(AirBridgeService.EXTRA_PIN, pin.trim())
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        statusMessage = "Connecting to $host:$parsedPort..."
    }

    private fun disconnectFromMac() {
        val serviceIntent = Intent(this, AirBridgeService::class.java).apply {
            action = AirBridgeService.ACTION_DISCONNECT
        }
        startService(serviceIntent)
        isConnected = false
        statusMessage = "Disconnected"
    }

    private fun syncCurrentClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) {
            statusMessage = "Android clipboard is empty"
            return
        }
        AirBridgeClient.sendClipboard(text)
        statusMessage = "Clipboard sent to Mac"
    }

    private fun uploadUriToMac(uri: Uri) {
        statusMessage = "Sending file to Mac..."
        thread {
            val result = AirBridgeClient.uploadFile(contentResolver, uri)
            runOnUiThread {
                statusMessage = result.fold(
                    onSuccess = { "Sent $it to Mac" },
                    onFailure = { "Send failed: ${it.message}" }
                )
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null || !AirBridgeClient.isConnected) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                val streamUri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (streamUri != null) {
                    uploadUriToMac(streamUri)
                } else if (!sharedText.isNullOrBlank()) {
                    if (sharedText.startsWith("http://") || sharedText.startsWith("https://")) {
                        AirBridgeClient.sendUrl(sharedText)
                        statusMessage = "Opened shared link on Mac"
                    } else {
                        AirBridgeClient.sendClipboard(sharedText)
                        statusMessage = "Sent shared text to Mac clipboard"
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                uris?.forEach { uploadUriToMac(it) }
            }
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }
}
