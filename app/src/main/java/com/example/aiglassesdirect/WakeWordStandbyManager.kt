package com.example.aiglassesdirect

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

data class WakeWordHit(
    val matchedWake: String,
    val transcript: String,
)

/**
 * Quiet Background Wake-Word Standby Manager:
 * Keeps Android SpeechRecognizer listening silently in the background (zero Gemini API cost)
 * until the user says a configured wake word ("하이 호", "하이 찬", "Hey Glasses", "Hey Cyan", etc.),
 * then immediately releases the mic and notifies WebView to connect active voice mode.
 */
class WakeWordStandbyManager(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    @Volatile
    private var desiredActive = false
    @Volatile
    private var isListeningNow = false
    @Volatile
    private var wakeWords: List<String> = parseDefaultWakeWords()

    private val _standbyActive = MutableStateFlow(false)
    val standbyActive: StateFlow<Boolean> = _standbyActive.asStateFlow()

    private val _wakeWordHits = MutableSharedFlow<WakeWordHit>(extraBufferCapacity = 8)
    val wakeWordHits: SharedFlow<WakeWordHit> = _wakeWordHits.asSharedFlow()

    private var restartRunnable: Runnable? = null
    private var partialDebounceRunnable: Runnable? = null
    private var pendingPartialHit: WakeWordHit? = null
    private var lastTriggerAtMs: Long = 0L

    private val phoneticAliases: Map<String, List<String>> = mapOf(
        "hey glasses" to listOf("hey glasses", "heyglasses", "glasses", "헤이 글래시스", "헤이글래시스", "헤이 글라스", "헤이글라스"),
        "hey cyan" to listOf("hey cyan", "heycyan", "cyan", "헤이 시안", "헤이시안", "헤이 사이언", "헤이사이언"),
        "hi ho" to listOf("hi ho", "hiho", "high ho", "heigh ho", "hey ho", "하이 호", "하이호", "하호", "하이오", "하이후", "아이호"),
        "하이 호" to listOf("하이 호", "하이호", "하호", "하이오", "하이후", "아이호", "hi ho", "hiho", "high ho", "hey ho"),
        "hi chan" to listOf("hi chan", "hichan", "hi chen", "hey chan", "하이 찬", "하이찬", "하찬", "하이천", "아이찬", "하이 챈", "하이챈"),
        "하이 찬" to listOf("하이 찬", "하이찬", "하찬", "하이천", "아이찬", "하이 챈", "하이챈", "hi chan", "hichan", "hi chen", "hey chan"),
    )

    private fun parseDefaultWakeWords(): List<String> {
        val parsed = DirectDeviceConfig.WAKE_WORDS_CSV
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return if (parsed.isNotEmpty()) parsed else listOf("하이 호", "하이 찬", "Hey Glasses", "Hey Cyan")
    }

    fun updateWakeWordsFromJson(jsonStr: String?) {
        if (jsonStr.isNullOrBlank()) return
        val next = runCatching {
            val arr = JSONArray(jsonStr)
            buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }.getOrNull()
        if (!next.isNullOrEmpty()) {
            wakeWords = next
        }
    }

    fun startStandby(wakeWordsJson: String? = null) {
        updateWakeWordsFromJson(wakeWordsJson)
        mainHandler.post {
            val hasMic = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic || !SpeechRecognizer.isRecognitionAvailable(context)) {
                desiredActive = false
                _standbyActive.value = false
                return@post
            }
            desiredActive = true
            _standbyActive.value = true
            if (!isListeningNow) {
                startListeningInternal()
            }
        }
    }

    fun stopStandby() {
        mainHandler.post {
            desiredActive = false
            _standbyActive.value = false
            cancelTimers()
            destroyRecognizerInternal()
        }
    }

    fun destroy() {
        stopStandby()
    }

    private fun cancelTimers() {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        restartRunnable = null
        partialDebounceRunnable?.let { mainHandler.removeCallbacks(it) }
        partialDebounceRunnable = null
        pendingPartialHit = null
    }

    private fun destroyRecognizerInternal() {
        isListeningNow = false
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun scheduleRestart(delayMs: Long) {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        if (!desiredActive) return
        val r = Runnable {
            if (desiredActive && !isListeningNow) {
                startListeningInternal()
            }
        }
        restartRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun fireWakeHit(hit: WakeWordHit) {
        val now = System.currentTimeMillis()
        if (now - lastTriggerAtMs < 1_800L) return
        lastTriggerAtMs = now
        // Immediately pause standby & free mic so active WebView voice mode can start cleanly
        desiredActive = false
        _standbyActive.value = false
        cancelTimers()
        destroyRecognizerInternal()
        _wakeWordHits.tryEmit(hit)
    }

    private fun matchWakeWord(transcript: String): String? {
        val rawLower = transcript.lowercase().trim()
        if (rawLower.isEmpty()) return null
        val compactHeard = rawLower.filter { it.isLetterOrDigit() }
        val targets = wakeWords.ifEmpty { listOf("하이 호", "하이 찬", "Hey Glasses", "Hey Cyan") }
        for (phrase in targets) {
            val lower = phrase.lowercase().trim()
            val candidates = phoneticAliases[lower] ?: listOf(lower)
            for (cand in candidates) {
                val compactCand = cand.filter { it.isLetterOrDigit() }
                if (rawLower.contains(cand) || (compactCand.length >= 2 && compactHeard.contains(compactCand))) {
                    return phrase
                }
            }
        }
        return null
    }

    private fun startListeningInternal() {
        if (!desiredActive) return
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            desiredActive = false
            _standbyActive.value = false
            return
        }

        destroyRecognizerInternal()

        val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (sr == null) {
            scheduleRestart(2_000L)
            return
        }
        recognizer = sr
        sr.setRecognitionListener(
            object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListeningNow = true
                    _standbyActive.value = desiredActive
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    isListeningNow = false
                }

                override fun onError(error: Int) {
                    isListeningNow = false
                    pendingPartialHit?.let { hit ->
                        if (desiredActive) {
                            fireWakeHit(hit)
                            return
                        }
                    }
                    if (!desiredActive) return
                    when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            desiredActive = false
                            _standbyActive.value = false
                        }
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> scheduleRestart(450L)
                        else -> scheduleRestart(1_600L)
                    }
                }

                override fun onResults(results: Bundle?) {
                    isListeningNow = false
                    if (!desiredActive) return
                    val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    for (t in texts) {
                        val matched = matchWakeWord(t)
                        if (matched != null) {
                            fireWakeHit(WakeWordHit(matched, t.trim()))
                            return
                        }
                    }
                    pendingPartialHit?.let { hit ->
                        fireWakeHit(hit)
                        return
                    }
                    scheduleRestart(450L)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!desiredActive) return
                    val texts = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    for (t in texts) {
                        val matched = matchWakeWord(t)
                        if (matched != null) {
                            val hit = WakeWordHit(matched, t.trim())
                            pendingPartialHit = hit
                            partialDebounceRunnable?.let { mainHandler.removeCallbacks(it) }
                            val r = Runnable {
                                if (desiredActive) {
                                    pendingPartialHit?.let { fireWakeHit(it) }
                                }
                            }
                            partialDebounceRunnable = r
                            // Wait 700ms so trailing commands ("하이호 사진 찍어줘") can finish in one phrase
                            mainHandler.postDelayed(r, 700L)
                            return
                        }
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            },
        )

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }
        runCatching {
            isListeningNow = true
            sr.startListening(intent)
        }.onFailure {
            isListeningNow = false
            scheduleRestart(1_800L)
        }
    }
}
