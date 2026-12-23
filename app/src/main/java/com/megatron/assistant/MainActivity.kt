package com.megatron.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.audiofx.BassBoost
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

data class ChatEntry(
    val id: Long,
    val isUser: Boolean,
    val text: String,
    val time: String,
    val modeLabel: String
)

data class MemoryEntry(
    val id: Long,
    val title: String,
    val content: String
)

data class ContactEntry(
    val id: Long,
    val name: String,
    val phone: String
)

data class PendingConfirmation(
    val title: String,
    val details: String,
    val actionType: String,
    val target: String,
    val message: String
)

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var bassBoost: BassBoost? = null
    private var speechRecognizer: SpeechRecognizer? = null

    private val voiceStateFlow = mutableStateOf("idle") // idle, standby, listening, processing, speaking
    private val wakeWordEnabledState = mutableStateOf(false)
    private val commandCallbackRef = mutableStateOf<((String) -> Unit)?>(null)
    private var awaitingPostWakeCommand = false
    private var currentVoicePitch = 0.55f
    private var currentVoiceRate = 0.88f
    private var currentLangPref = "auto"

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.setPitch(currentVoicePitch)
            tts?.setSpeechRate(currentVoiceRate)
            runCatching {
                bassBoost = BassBoost(0, 0).apply {
                    setStrength(800.toShort())
                    enabled = true
                }
            }
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    runOnUiThread { voiceStateFlow.value = "speaking" }
                }
                override fun onDone(utteranceId: String?) {
                    runOnUiThread {
                        voiceStateFlow.value = if (wakeWordEnabledState.value) "standby" else "idle"
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    runOnUiThread {
                        voiceStateFlow.value = if (wakeWordEnabledState.value) "standby" else "idle"
                    }
                }
            })
        }
    }

    private fun speakText(text: String, forceHindi: Boolean = false) {
        if (!ttsReady || text.isBlank()) return
        val hasDevanagari = text.any { it in '\u0900'..'\u097F' }
        val isHinglish = Regex("\\b(karo|bhejo|mera|meri|kitni|hai|baje|subah|naam|yaad|chalu|band)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
        tts?.language = if (forceHindi || hasDevanagari || isHinglish) Locale("hi", "IN") else Locale("en", "IN")
        tts?.setPitch(currentVoicePitch)
        tts?.setSpeechRate(currentVoiceRate)
        val params = Bundle()
        tts?.speak(text.replace("*", "").replace("#", ""), TextToSpeech.QUEUE_FLUSH, params, "megatron_utt_${System.currentTimeMillis()}")
    }

    private fun stopSpeaking() {
        tts?.stop()
        voiceStateFlow.value = if (wakeWordEnabledState.value) "standby" else "idle"
    }

    private fun toggleWakeForegroundService(enable: Boolean) {
        runCatching {
            val svcClass = Class.forName("com.megatron.assistant.service.WakeWordForegroundService")
            val svcIntent = Intent(this, svcClass)
            if (enable) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svcIntent)
                } else {
                    startService(svcIntent)
                }
            } else {
                stopService(svcIntent)
            }
        }
    }

    private fun startVoiceRecognition(standbyMode: Boolean) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return

        runOnUiThread {
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        voiceStateFlow.value = if (standbyMode && !awaitingPostWakeCommand) "standby" else "listening"
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {
                        if (wakeWordEnabledState.value && standbyMode) {
                            startVoiceRecognition(true)
                        } else {
                            voiceStateFlow.value = "idle"
                        }
                    }
                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val spoken = matches?.firstOrNull()?.trim().orEmpty()
                        if (spoken.isNotEmpty()) {
                            if (Regex("\\b(stop|chup|ruko)\\b", RegexOption.IGNORE_CASE).matches(spoken)) {
                                stopSpeaking()
                            } else if (!standbyMode || awaitingPostWakeCommand) {
                                awaitingPostWakeCommand = false
                                val cleaned = spoken.replace(Regex("^(hey\\s+)?megatron[\\s,]*", RegexOption.IGNORE_CASE), "").trim()
                                commandCallbackRef.value?.invoke(cleaned.ifEmpty { spoken })
                            } else {
                                val wakeRegex = Regex("\\b(megatron|mega\\s*tron)\\b|मेगाट्रॉन", RegexOption.IGNORE_CASE)
                                if (wakeRegex.containsMatchIn(spoken)) {
                                    stopSpeaking()
                                    val afterWake = spoken.replace(Regex(".*?(?:\\b(?:megatron|mega\\s*tron)\\b|मेगाट्रॉन)[\\s,]*", RegexOption.IGNORE_CASE), "").trim()
                                    if (afterWake.length > 1) {
                                        commandCallbackRef.value?.invoke(afterWake)
                                    } else {
                                        awaitingPostWakeCommand = true
                                        speakText("Yes, Owner.")
                                    }
                                }
                            }
                        }
                        if (wakeWordEnabledState.value) {
                            startVoiceRecognition(true)
                        } else {
                            voiceStateFlow.value = "idle"
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (currentLangPref == "hi") "hi-IN" else "en-IN")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            speechRecognizer?.startListening(intent)
        }
    }

    private fun stopVoiceRecognition() {
        runOnUiThread {
            runCatching { speechRecognizer?.cancel() }
            voiceStateFlow.value = "idle"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)

        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())

        val prefs = getSharedPreferences("megatron_vault", Context.MODE_PRIVATE)

        setContent {
            var selectedTab by remember { mutableStateOf(0) } // 0: Core, 1: Controls, 2: Memory
            var showSettings by remember { mutableStateOf(false) }

            var ownerName by remember { mutableStateOf(prefs.getString("owner_name", "Owner") ?: "Owner") }
            var langPref by remember { mutableStateOf(prefs.getString("lang_pref", "auto") ?: "auto") }
            var apiKey by remember { mutableStateOf(prefs.getString("gemini_key", "") ?: "") }
            var pinHash by remember { mutableStateOf(prefs.getString("pin_hash", null)) }
            var voicePitch by remember { mutableStateOf(prefs.getFloat("voice_pitch", 0.55f)) }
            var voiceRate by remember { mutableStateOf(prefs.getFloat("voice_rate", 0.88f)) }
            var voiceOutputEnabled by remember { mutableStateOf(prefs.getBoolean("voice_out", true)) }

            currentVoicePitch = voicePitch
            currentVoiceRate = voiceRate
            currentLangPref = langPref

            var torchOn by remember { mutableStateOf(false) }
            var batteryPct by remember { mutableStateOf(getBatteryPercent(this@MainActivity)) }
            var isOnline by remember { mutableStateOf(checkInternet(this@MainActivity)) }

            var inputText by remember { mutableStateOf("") }
            var pendingSlotIntent by remember { mutableStateOf<String?>(null) }
            var pendingSlotRecipient by remember { mutableStateOf<String?>(null) }
            var pendingSlotPhone by remember { mutableStateOf<String?>(null) }
            var pendingConfirm by remember { mutableStateOf<PendingConfirmation?>(null) }

            val memories = remember {
                mutableStateListOf<MemoryEntry>().apply {
                    val raw = prefs.getString("memories_json", "[]") ?: "[]"
                    runCatching {
                        val arr = JSONArray(raw)
                        for (i in 0 until arr.length()) {
                            val obj = arr.getJSONObject(i)
                            add(MemoryEntry(obj.getLong("id"), obj.getString("title"), obj.getString("content")))
                        }
                    }
                }
            }

            val contacts = remember {
                mutableStateListOf<ContactEntry>().apply {
                    val raw = prefs.getString("contacts_json", "[]") ?: "[]"
                    runCatching {
                        val arr = JSONArray(raw)
                        for (i in 0 until arr.length()) {
                            val obj = arr.getJSONObject(i)
                            add(ContactEntry(obj.getLong("id"), obj.getString("name"), obj.getString("phone")))
                        }
                    }
                }
            }

            fun persistMemories() {
                val arr = JSONArray()
                memories.forEach { m ->
                    arr.put(JSONObject().put("id", m.id).put("title", m.title).put("content", m.content))
                }
                prefs.edit().putString("memories_json", arr.toString()).apply()
            }

            fun persistContacts() {
                val arr = JSONArray()
                contacts.forEach { c ->
                    arr.put(JSONObject().put("id", c.id).put("name", c.name).put("phone", c.phone))
                }
                prefs.edit().putString("contacts_json", arr.toString()).apply()
            }

            val messages = remember {
                mutableStateListOf(
                    ChatEntry(
                        id = 1L,
                        isUser = false,
                        text = "MEGATRON Native Core online, $ownerName. Say \"MEGATRON\" or type a command in Hindi, Hinglish, or English.",
                        time = nowTimeStr(),
                        modeLabel = if (isOnline && apiKey.isNotBlank()) "Online" else "Offline"
                    )
                )
            }

            fun addAssistantMessage(text: String, modeLabel: String) {
                messages.add(ChatEntry(System.currentTimeMillis(), false, text, nowTimeStr(), modeLabel))
                if (voiceOutputEnabled) {
                    speakText(text, langPref == "hi")
                }
            }

            fun handleDirective(rawCommand: String) {
                val cmd = rawCommand.trim()
                if (cmd.isEmpty()) return
                isOnline = checkInternet(this@MainActivity)
                batteryPct = getBatteryPercent(this@MainActivity)

                messages.add(ChatEntry(System.currentTimeMillis(), true, cmd, nowTimeStr(), if (isOnline) "Online" else "Offline"))
                val lower = cmd.lowercase()

                // 0. Cancel multi-step flow
                if (pendingSlotIntent != null && Regex("^(cancel|stop|band karo|mat bhejo|nahi)$").matches(lower)) {
                    pendingSlotIntent = null
                    pendingSlotRecipient = null
                    pendingSlotPhone = null
                    addAssistantMessage("Directive aborted, $ownerName.", "Offline")
                    return
                }

                // 1. Continue multi-step WhatsApp / SMS / Call
                if (pendingSlotIntent != null) {
                    if (pendingSlotRecipient == null) {
                        val matched = contacts.find { it.name.equals(cmd, true) || it.name.lowercase().contains(lower) }
                        val digits = cmd.replace(Regex("[^0-9+]"), "")
                        if (matched != null) {
                            pendingSlotRecipient = matched.name
                            pendingSlotPhone = matched.phone
                        } else if (digits.length >= 7) {
                            pendingSlotRecipient = cmd
                            pendingSlotPhone = digits
                        } else {
                            pendingSlotRecipient = cmd
                            addAssistantMessage("Please share the phone number for $cmd, $ownerName.", "Offline")
                            return
                        }

                        if (pendingSlotIntent == "call") {
                            val targetName = pendingSlotRecipient ?: "Recipient"
                            val targetPhone = pendingSlotPhone ?: ""
                            pendingConfirm = PendingConfirmation("Confirm Call", "Call $targetName ($targetPhone)?", "call", targetPhone, "")
                            addAssistantMessage("Ready to call $targetName. Confirm on screen.", "Offline")
                            pendingSlotIntent = null
                            pendingSlotRecipient = null
                            pendingSlotPhone = null
                            return
                        } else {
                            addAssistantMessage("Recipient set to $pendingSlotRecipient. What message should I prepare?", "Offline")
                            return
                        }
                    }

                    if (pendingSlotPhone == null) {
                        val digits = cmd.replace(Regex("[^0-9+]"), "")
                        if (digits.length >= 7) {
                            pendingSlotPhone = digits
                            if (pendingSlotIntent == "call") {
                                val targetName = pendingSlotRecipient ?: digits
                                pendingConfirm = PendingConfirmation("Confirm Call", "Call $targetName ($digits)?", "call", digits, "")
                                addAssistantMessage("Ready to call $targetName. Confirm on screen.", "Offline")
                                pendingSlotIntent = null
                                pendingSlotRecipient = null
                                pendingSlotPhone = null
                                return
                            }
                            addAssistantMessage("Number saved. Now tell me the message.", "Offline")
                            return
                        }
                    }

                    val intentType = pendingSlotIntent ?: "whatsapp"
                    val targetName = pendingSlotRecipient ?: "Recipient"
                    val targetPhone = pendingSlotPhone ?: ""
                    pendingSlotIntent = null
                    pendingSlotRecipient = null
                    pendingSlotPhone = null

                    pendingConfirm = PendingConfirmation(
                        title = if (intentType == "whatsapp") "Confirm WhatsApp Message" else "Confirm SMS",
                        details = "To: $targetName ($targetPhone)\nMessage: \"$cmd\"",
                        actionType = intentType,
                        target = targetPhone,
                        message = cmd
                    )
                    addAssistantMessage("Prepared message for $targetName: \"$cmd\". Please confirm.", "Offline")
                    return
                }

                // 2. Flashlight
                if (low
