package com.rahul.airbridge.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.RingtoneManager
import android.net.Uri
import android.util.Base64
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.rahul.airbridge.MainActivity
import com.rahul.airbridge.network.AirBridgeClient
import org.json.JSONObject

class AirBridgeService : Service() {
    companion object {
        const val CHANNEL_ID = "airbridge_channel"
        const val ACTION_CONNECT = "com.rahul.airbridge.CONNECT"
        const val ACTION_DISCONNECT = "com.rahul.airbridge.DISCONNECT"
        const val ACTION_VOICE_START = "com.rahul.airbridge.VOICE_START"
        const val ACTION_VOICE_STOP = "com.rahul.airbridge.VOICE_STOP"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_PIN = "pin"
        var isVoiceActive: Boolean = false
            private set
        var onVoiceStateChanged: ((Boolean) -> Unit)? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var batteryRunnable: Runnable? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var voiceThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(1, buildForegroundNotification("AirBridge ready"))

        AirBridgeClient.onMessage = { msg ->
            mainHandler.post { handleMacMessage(msg) }
        }
        setupCallWatcher()
        startBatteryReporter()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val host = intent.getStringExtra(EXTRA_HOST) ?: return START_STICKY
                val port = intent.getIntExtra(EXTRA_PORT, 3030)
                val pin = intent.getStringExtra(EXTRA_PIN) ?: ""
                val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}"
                AirBridgeClient.connect(host, port, pin, deviceName)
                updateForegroundNotification("Connected to $host:$port")
            }
            ACTION_DISCONNECT -> {
                stopVoiceCall(false)
                AirBridgeClient.disconnect()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_VOICE_START -> startVoiceCall(true)
            ACTION_VOICE_STOP -> stopVoiceCall(true)
        }
        return START_STICKY
    }

    private fun handleMacMessage(msg: JSONObject) {
        when (msg.optString("type")) {
            "clipboard" -> {
                val text = msg.optString("text", "")
                if (text.isNotEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("AirBridge", text))
                }
            }
            "open_url" -> {
                val url = msg.optString("url", "")
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(browserIntent)
                }
            }
            "ring_phone" -> {
                val alertUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                val ringtone = RingtoneManager.getRingtone(applicationContext, alertUri)
                ringtone?.play()
                mainHandler.postDelayed({ ringtone?.stop() }, 5000)
            }
            "file_available" -> {
                val filename = msg.optString("filename", "file")
                val path = msg.optString("downloadPath", "")
                val fullUrl = "http://${AirBridgeClient.host}:${AirBridgeClient.port}$path?pin=${AirBridgeClient.pin}"
                val downloadIntent = Intent(Intent.ACTION_VIEW, Uri.parse(fullUrl))
                val pi = PendingIntent.getActivity(
                    this,
                    filename.hashCode(),
                    downloadIntent,
                    PendingIntent.FLAG_IMMUTABLE
                )
                val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Mac shared: $filename")
                    .setContentText("Tap to download from Mac")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build()
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(filename.hashCode(), notif)
            }
            "send_sms" -> {
                val to = msg.optString("to", "")
                val body = msg.optString("body", "")
                sendSmsIfPermitted(to, body)
            }
            "call_action" -> {
                val action = msg.optString("action", "")
                val number = msg.optString("number", "")
                val replyText = msg.optString("replyText", "I'll call you back soon.")
                when (action) {
                    "quick_reply" -> sendSmsIfPermitted(number, replyText)
                    "answer" -> answerRingingCall()
                    "reject" -> rejectCall()
                }
            }
            "make_call" -> {
                val number = msg.optString("number", "")
                placeCall(number)
            }
            "voice_start" -> startVoiceCall(false)
            "voice_stop" -> stopVoiceCall(false)
            "voice_audio" -> {
                val b64 = msg.optString("data", "")
                if (isVoiceActive && b64.isNotEmpty()) {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    audioTrack?.write(bytes, 0, bytes.size)
                }
            }
        }
    }

    private fun startVoiceCall(notifyPeer: Boolean) {
        if (isVoiceActive) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return

        val sampleRate = 16000
        val minRecBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(2048)
        val minPlayBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(2048)

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minRecBuf
        )
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(minPlayBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        isVoiceActive = true
        onVoiceStateChanged?.invoke(true)
        audioTrack?.play()
        audioRecord?.startRecording()
        if (notifyPeer) AirBridgeClient.sendVoiceStart()

        voiceThread = Thread {
            val buf = ByteArray(1024)
            while (isVoiceActive) {
                val read = audioRecord?.read(buf, 0, buf.size) ?: -1
                if (read > 0 && AirBridgeClient.isConnected) {
                    val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                    AirBridgeClient.sendVoiceAudio(b64)
                }
            }
        }.apply { start() }
    }

    private fun stopVoiceCall(notifyPeer: Boolean) {
        if (!isVoiceActive) return
        isVoiceActive = false
        onVoiceStateChanged?.invoke(false)
        if (notifyPeer && AirBridgeClient.isConnected) {
            AirBridgeClient.sendVoiceStop()
        }
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        try { audioTrack?.stop() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        audioRecord = null
        audioTrack = null
        voiceThread = null
    }

    private fun placeCall(number: String) {
        if (number.isBlank()) return
        val hasCallPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:${Uri.encode(number)}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    @Suppress("DEPRECATION")
    private fun answerRingingCall() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ANSWER_PHONE_CALLS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        tm.acceptRingingCall()
    }

    @Suppress("DEPRECATION")
    private fun rejectCall() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ANSWER_PHONE_CALLS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        tm.endCall()
    }

    @Suppress("DEPRECATION")
    private fun sendSmsIfPermitted(to: String, body: String) {
        if (to.isBlank() || body.isBlank()) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return

        val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(SmsManager::class.java)
        } else {
            SmsManager.getDefault()
        }
        val parts = smsManager.divideMessage(body)
        smsManager.sendMultipartTextMessage(to, null, parts, null, null)
    }

    @Suppress("DEPRECATION")
    private fun setupCallWatcher() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return

        val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        tm.listen(object : PhoneStateListener() {
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                if (!AirBridgeClient.isConnected) return
                when (state) {
                    TelephonyManager.CALL_STATE_RINGING ->
                        AirBridgeClient.sendCallEvent("ringing", phoneNumber ?: "Unknown")
                    TelephonyManager.CALL_STATE_OFFHOOK ->
                        AirBridgeClient.sendCallEvent("answered", phoneNumber ?: "Unknown")
                    TelephonyManager.CALL_STATE_IDLE ->
                        AirBridgeClient.sendCallEvent("ended", phoneNumber ?: "")
                }
            }
        }, PhoneStateListener.LISTEN_CALL_STATE)
    }

    private fun startBatteryReporter() {
        val runnable = object : Runnable {
            override fun run() {
                if (AirBridgeClient.isConnected) {
                    val status = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    val level = status?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                    val scale = status?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                    val plugged = status?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
                    if (level >= 0 && scale > 0) {
                        val pct = (level * 100) / scale
                        AirBridgeClient.sendBattery(pct, plugged > 0)
                    }
                }
                mainHandler.postDelayed(this, 30_000)
            }
        }
        batteryRunnable = runnable
        mainHandler.post(runnable)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AirBridge Sync",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("AirBridge")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
    }

    private fun updateForegroundNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(1, buildForegroundNotification(text))
    }

    override fun onDestroy() {
        stopVoiceCall(false)
        batteryRunnable?.let { mainHandler.removeCallbacks(it) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
