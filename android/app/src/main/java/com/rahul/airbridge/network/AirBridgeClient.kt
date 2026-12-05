package com.rahul.airbridge.network

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object AirBridgeClient {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null

    var host: String = ""
        private set
    var port: Int = 3030
        private set
    var pin: String = ""
        private set
    var isConnected: Boolean = false
        private set

    var onMessage: ((JSONObject) -> Unit)? = null
    var onConnectionChanged: ((Boolean, String) -> Unit)? = null

    fun connect(targetHost: String, targetPort: Int, targetPin: String, deviceName: String) {
        disconnect()
        host = targetHost.trim()
        port = targetPort
        pin = targetPin.trim()

        val encodedName = URLEncoder.encode(deviceName, "UTF-8")
        val wsUrl = "ws://$host:$port/ws?role=android&pin=$pin&deviceName=$encodedName"
        val request = Request.Builder().url(wsUrl).build()

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                isConnected = true
                onConnectionChanged?.invoke(true, "Connected to $host:$port")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val json = JSONObject(text)
                    onMessage?.invoke(json)
                } catch (_: Exception) {
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                isConnected = false
                onConnectionChanged?.invoke(false, reason.ifBlank { "Disconnected" })
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                isConnected = false
                onConnectionChanged?.invoke(false, t.message ?: "Connection failed")
            }
        })
    }

    fun disconnect() {
        webSocket?.close(1000, "User disconnected")
        webSocket = null
        isConnected = false
    }

    fun sendJson(payload: JSONObject) {
        webSocket?.send(payload.toString())
    }

    fun sendClipboard(text: String) {
        sendJson(JSONObject().apply {
            put("type", "clipboard")
            put("text", text)
        })
    }

    fun sendNotification(app: String, title: String, text: String) {
        sendJson(JSONObject().apply {
            put("type", "notification")
            put("app", app)
            put("title", title)
            put("text", text)
        })
    }

    fun sendCallEvent(state: String, number: String) {
        sendJson(JSONObject().apply {
            put("type", "call")
            put("state", state)
            put("number", number)
        })
    }

    fun sendSmsReceived(sender: String, body: String) {
        sendJson(JSONObject().apply {
            put("type", "sms_received")
            put("sender", sender)
            put("body", body)
        })
    }

    fun sendUrl(url: String) {
        sendJson(JSONObject().apply {
            put("type", "open_url")
            put("url", url)
        })
    }

    fun sendBattery(level: Int, charging: Boolean) {
        sendJson(JSONObject().apply {
            put("type", "battery")
            put("level", level)
            put("charging", charging)
        })
    }

    fun sendVoiceStart() {
        sendJson(JSONObject().apply { put("type", "voice_start") })
    }

    fun sendVoiceStop() {
        sendJson(JSONObject().apply { put("type", "voice_stop") })
    }

    fun sendVoiceAudio(base64Pcm: String) {
        sendJson(JSONObject().apply {
            put("type", "voice_audio")
            put("data", base64Pcm)
        })
    }

    fun uploadFile(contentResolver: ContentResolver, uri: Uri): Result<String> {
        if (host.isBlank()) return Result.failure(IllegalStateException("Not connected to Mac"))
        return try {
            val fileName = queryFileName(contentResolver, uri) ?: "shared_file"
            val mimeType = contentResolver.getType(uri) ?: "application/octet-stream"
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return Result.failure(IllegalStateException("Cannot read file"))

            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    fileName,
                    bytes.toRequestBody(mimeType.toMediaType())
                )
                .build()

            val request = Request.Builder()
                .url("http://$host:$port/api/files/upload")
                .addHeader("x-airbridge-pin", pin)
                .post(body)
                .build()

            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Result.failure(RuntimeException("Upload failed: HTTP ${resp.code}"))
                } else {
                    Result.success(fileName)
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun queryFileName(resolver: ContentResolver, uri: Uri): String? {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx)
            }
        }
        return uri.lastPathSegment
    }
}
