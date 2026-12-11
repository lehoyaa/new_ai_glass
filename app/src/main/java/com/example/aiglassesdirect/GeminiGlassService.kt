package com.example.aiglassesdirect

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.speech.tts.TextToSpeech
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * connectedDevice | microphone Foreground Service:
 * Keeps BLE GATT (fa00/ea02/ea01), background wake-word standby, Opus voice pipeline, and Google Gemini Vision/Voice QA alive.
 */
class GeminiGlassService : Service(), TextToSpeech.OnInitListener {
    inner class LocalBinder : Binder() {
        fun getService(): GeminiGlassService = this@GeminiGlassService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var opusPipeline: OpusAudioPipeline
        private set
    lateinit var bleManager: BleGlassManager
        private set
    lateinit var wifiSyncClient: WifiMediaSyncClient
        private set
    lateinit var wakeWordManager: WakeWordStandbyManager
        private set

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val _lastGeminiReply = MutableStateFlow("Gemini AI 대기 중 — VisualQA 또는 음성 질의를 시작하세요.")
    val lastGeminiReply: StateFlow<String> = _lastGeminiReply.asStateFlow()

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    override fun onCreate() {
        super.onCreate()
        opusPipeline = OpusAudioPipeline(this, enableDebugDump = true)
        bleManager = BleGlassManager(this, serviceScope, opusPipeline)
        wifiSyncClient = WifiMediaSyncClient(this, bleManager)
        wakeWordManager = WakeWordStandbyManager(this)
        tts = runCatching { TextToSpeech(this, this) }.getOrNull()

        // Automatically process VisualQA / PhotoRecognition + IntentImageData(4619) via Gemini
        serviceScope.launch {
            bleManager.incomingAiEvents.collect { (intentType, imageData) ->
                if (imageData != null && imageData.imageBody.isNotEmpty()) {
                    val prompt = when (intentType) {
                        AiIntentType.PhotoRecognition -> "이 스마트 글래스 시점 사진에 보이는 사물·텍스트를 한국어로 2문장 이내로 명확히 알려주세요."
                        else -> "착용자 시점 사진을 보고 핵심 상황만 2문장 이내의 짧고 자연스러운 한국어 구어체로 답변해 주세요."
                    }
                    askGemini(prompt = prompt, imageBytes = imageData.imageBody)
                }
            }
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.KOREAN
            ttsReady = true
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForegroundIfPermitted()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { wakeWordManager.destroy() }
        runCatching { bleManager.disconnect() }
        runCatching { wifiSyncClient.unbindSoftAp() }
        runCatching { tts?.shutdown() }
        serviceScope.cancel()
        super.onDestroy()
    }

    /**
     * Android 14/15 (targetSdk 35) safe foreground promotion:
     * Only passes foreground service types whose runtime permissions are actually granted.
     */
    fun promoteToForegroundIfPermitted() {
        runCatching {
            val hasBtConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

            var fgsTypes = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasBtConnect) {
                fgsTypes = fgsTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMic) {
                fgsTypes = fgsTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            // On Android 14+ (API 34), never call startForeground if required runtime permissions are not yet granted
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && fgsTypes == 0) {
                return
            }

            val channelId = "gemini_glass_channel"
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(channelId, "Hoyas Direct AI 글래스 연결", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(channel)

            val notification: Notification = NotificationCompat.Builder(this, channelId)
                .setContentTitle("Hoyas Direct AI 대기 중")
                .setContentText("AI 글래스 연동 · 호출어(하이호·하이찬) 백그라운드 대기")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && fgsTypes != 0) {
                startForeground(1001, notification, fgsTypes)
            } else {
                startForeground(1001, notification)
            }
        }
    }

    private fun safePrefs(): SharedPreferences = runCatching {
        EncryptedSharedPreferences.create(
            this,
            "gemini_glass_secure_prefs",
            MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.getOrElse {
        getSharedPreferences("gemini_glass_fallback_prefs", Context.MODE_PRIVATE)
    }

    fun saveGeminiApiKey(apiKey: String) {
        runCatching { safePrefs().edit().putString("gemini_api_key", apiKey.trim()).apply() }
    }

    fun getGeminiApiKey(): String = runCatching {
        safePrefs().getString("gemini_api_key", "").orEmpty()
    }.getOrDefault("")

    fun speakTts(text: String) {
        val clean = text.trim()
        if (clean.isNotEmpty() && ttsReady) {
            runCatching { tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "glass_web_tts") }
        }
    }

    suspend fun askGemini(
        prompt: String,
        imageBytes: ByteArray? = null,
        mimeType: String = "image/jpeg",
    ): String = withContext(Dispatchers.IO) {
        val apiKey = getGeminiApiKey()
        if (apiKey.isBlank()) {
            val msg = "Gemini API 키가 설정되지 않았습니다. 앱 상단 설정에서 키를 입력해 주세요."
            _lastGeminiReply.value = msg
            return@withContext msg
        }

        val parts = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            if (imageBytes != null && imageBytes.isNotEmpty()) {
                put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", mimeType)
                            .put("data", Base64.encodeToString(imageBytes, Base64.NO_WRAP)),
                    )
                )
            }
        }

        val payload = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "text",
                            "당신은 스마트 글래스 착용자를 돕는 한국어 AI 비서입니다. 이어폰으로 듣기 좋게 핵심만 2~3문장 이내로 간결하게 말하세요.",
                        )
                    ),
                ),
            )
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))

        val candidateModels = listOf(
            DirectDeviceConfig.DEFAULT_GEMINI_MODEL,
            "gemini-2.5-flash",
            "gemini-2.0-flash",
        ).distinct()

        var reply = "Gemini API 호출에 실패했습니다."
        for (modelName in candidateModels) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent"
            val req = Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", apiKey)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            var retryNext = false
            reply = runCatching {
                http.newCall(req).execute().use { res ->
                    val textBody = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        if (res.code == 404) retryNext = true
                        val errMsg = runCatching { JSONObject(textBody).optJSONObject("error")?.optString("message") }.getOrNull()
                        "Gemini 호출 오류 ($modelName · HTTP ${res.code})${if (!errMsg.isNullOrBlank()) ": $errMsg" else ""}"
                    } else {
                        val json = JSONObject(textBody)
                        json.optJSONArray("candidates")
                            ?.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts")
                            ?.optJSONObject(0)
                            ?.optString("text")
                            ?.trim()
                            .orEmpty()
                            .ifBlank { "응답 텍스트가 비어 있습니다." }
                    }
                }
            }.getOrElse { "네트워크 오류: ${it.localizedMessage}" }

            if (!retryNext) break
        }

        _lastGeminiReply.value = reply
        if (ttsReady) {
            tts?.speak(reply, TextToSpeech.QUEUE_FLUSH, null, "glass_ai_reply")
        }
        reply
    }
}
