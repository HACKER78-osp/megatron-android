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

data class ChatEntry(val id: Long, val isUser: Boolean, val text: String, val time: String, val modeLabel: String)
data class MemoryEntry(val id: Long, val title: String, val content: String)
data class ContactEntry(val id: Long, val name: String, val phone: String)
data class PendingConfirmation(val title: String, val details: String, val actionType: String, val target: String, val message: String)

fun setFlashlight(c: Context, on: Boolean): Boolean = runCatching {
    val cam = c.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val id = cam.cameraIdList.firstOrNull() ?: return false
    cam.setTorchMode(id, on)
    true
}.getOrDefault(false)

fun getBatteryPercent(c: Context): Int =
    (c.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

fun setSystemAlarm(c: Context, h: Int, m: Int, label: String) {
    runCatching {
        c.startActivity(Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, h)
            putExtra(AlarmClock.EXTRA_MINUTES, m)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}

fun openSystemSettings(c: Context) {
    runCatching { c.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

fun openWhatsAppConfirmed(c: Context, phone: String, msg: String) {
    runCatching {
        val uri = Uri.parse("https://wa.me/$phone?text=" + Uri.encode(msg))
        c.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

fun nowTimeStr(): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

fun sha256(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

fun normalizePhone(raw: String): String {
    val d = raw.replace(Regex("[^0-9]"), "")
    return if (d.length == 10) "91$d" else d
}

fun checkInternet(c: Context): Boolean {
    val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

fun callGeminiRestApi(apiKey: String, prompt: String, owner: String, langPref: String, memories: List<MemoryEntry>, bat: Int): String = runCatching {
    val memStr = if (memories.isEmpty()) "None" else memories.take(6).joinToString("; ") { "${it.title}: ${it.content}" }
    val sys = "You are MEGATRON, a loyal, commanding futuristic AI assistant for $owner. Language: $langPref (Hindi, Hinglish, English). Battery: $bat%. Memories: $memStr. Be concise."
    val payload = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "$sys\n\nUser: $prompt")))))
    val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey").openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"; connectTimeout = 20000; readTimeout = 30000; doOutput = true
        setRequestProperty("Content-Type", "application/json")
    }
    OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()); it.flush() }
    val code = conn.responseCode
    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
    val body = if (stream != null) BufferedReader(InputStreamReader(stream)).use { it.readText() } else ""
    conn.disconnect()
    if (code !in 200..299) return "Online AI error ($code). Check API key in Settings."
    JSONObject(body).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text").trim()
}.getOrElse { "Online AI unreachable: ${it.message ?: "Network error"}" }

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var bassBoost: BassBoost? = null
    private var speechRecognizer: SpeechRecognizer? = null

    private val voiceStateFlow = mutableStateOf("idle")
    private val wakeWordEnabledState = mutableStateOf(false)
    private val commandCallbackRef = mutableStateOf<((String) -> Unit)?>(null)
    private var awaitingPostWakeCommand = false
    private var currentVoicePitch = 0.55f
    private var currentVoiceRate = 0.88f
    private var currentLangPref = "auto"

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        ttsReady = true
        tts?.setPitch(currentVoicePitch)
        tts?.setSpeechRate(currentVoiceRate)
        runCatching { bassBoost = BassBoost(0, 0).apply { setStrength(800.toShort()); enabled = true } }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) { runOnUiThread { voiceStateFlow.value = "speaking" } }
            override fun onDone(id: String?) { runOnUiThread { voiceStateFlow.value = if (wakeWordEnabledState.value) "standby" else "idle" } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { runOnUiThread { voiceStateFlow.value = if (wakeWordEnabledState.value) "standby" else "idle" } }
        })
    }

    private fun speakText(text: String, forceHindi: Boolean = false) {
        if (!ttsReady || text.isBlank()) return
        val hasDev = text.any { it in '\u0900'..'\u097F' }
        val isHinglish = Regex("\\b(karo|bhejo|mera|meri|kitni|hai|baje|subah|naam|yaad|chalu|band)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
        tts?.language = if (forceHindi || hasDev || isHinglish) Locale("hi", "IN") else Locale("en", "IN")
        tts?.setPitch(currentVoicePitch)
        tts?.setSpeechRate(currentVoiceRate)
        tts?.speak(text.replace("*", "").replace("#", ""), TextToSpeech.QUEUE_FLUSH, Bundle(), "m_${System.currentTimeMillis()}")
    }

    private fun stopSpeaking() {
        tts?.stop()
        voiceStateFlow.value = if (wakeWordEnabledState.value) "standby" else "idle"
    }

    private fun toggleWakeService(enable: Boolean) {
        runCatching {
            val cls = Class.forName("com.megatron.assistant.service.WakeWordForegroundService")
            val i = Intent(this, cls)
            if (enable) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
            } else stopService(i)
        }
    }

    private fun startVoiceRecognition(standbyMode: Boolean) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO)); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        runOnUiThread {
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(p: Bundle?) { voiceStateFlow.value = if (standbyMode && !awaitingPostWakeCommand) "standby" else "listening" }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(r: Float) {}
                    override fun onBufferReceived(b: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(p: Bundle?) {}
                    override fun onEvent(t: Int, p: Bundle?) {}
                    override fun onError(e: Int) { if (wakeWordEnabledState.value && standbyMode) startVoiceRecognition(true) else voiceStateFlow.value = "idle" }
                    override fun onResults(results: Bundle?) {
                        val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                        if (spoken.isNotEmpty()) {
                            if (Regex("\\b(stop|chup|ruko)\\b", RegexOption.IGNORE_CASE).matches(spoken)) {
                                stopSpeaking()
                            } else if (!standbyMode || awaitingPostWakeCommand) {
                                awaitingPostWakeCommand = false
                                val cleaned = spoken.replace(Regex("^(hey\\s+)?megatron[\\s,]*", RegexOption.IGNORE_CASE), "").trim()
                                commandCallbackRef.value?.invoke(cleaned.ifEmpty { spoken })
                            } else if (Regex("\\b(megatron|mega\\s*tron)\\b|मेगाट्रॉन", RegexOption.IGNORE_CASE).containsMatchIn(spoken)) {
                                stopSpeaking()
                                val after = spoken.replace(Regex(".*?(?:\\b(?:megatron|mega\\s*tron)\\b|मेगाट्रॉन)[\\s,]*", RegexOption.IGNORE_CASE), "").trim()
                                if (after.length > 1) commandCallbackRef.value?.invoke(after) else { awaitingPostWakeCommand = true; speakText("Yes, Owner.") }
                            }
                        }
                        if (wakeWordEnabledState.value) startVoiceRecognition(true) else voiceStateFlow.value = "idle"
                    }
                })
            }
            speechRecognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (currentLangPref == "hi") "hi-IN" else "en-IN")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            })
        }
    }

    private fun stopVoiceRecognition() {
        runOnUiThread { runCatching { speechRecognizer?.cancel() }; voiceStateFlow.value = "idle" }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        permissionLauncher.launch(perms.toTypedArray())
        val prefs = getSharedPreferences("megatron_vault", Context.MODE_PRIVATE)

        setContent {
            var tab by remember { mutableStateOf(0) }
            var showSettings by remember { mutableStateOf(false) }
            var ownerName by remember { mutableStateOf(prefs.getString("owner_name", "Owner") ?: "Owner") }
            var langPref by remember { mutableStateOf(prefs.getString("lang_pref", "auto") ?: "auto") }
            var apiKey by remember { mutableStateOf(prefs.getString("gemini_key", "") ?: "") }
            var pinHash by remember { mutableStateOf(prefs.getString("pin_hash", null)) }
            var voicePitch by remember { mutableStateOf(prefs.getFloat("voice_pitch", 0.55f)) }
            var voiceRate by remember { mutableStateOf(prefs.getFloat("voice_rate", 0.88f)) }
            var voiceOut by remember { mutableStateOf(prefs.getBoolean("voice_out", true)) }
            currentVoicePitch = voicePitch; currentVoiceRate = voiceRate; currentLangPref = langPref

            var torchOn by remember { mutableStateOf(false) }
            var batteryPct by remember { mutableStateOf(getBatteryPercent(this@MainActivity)) }
            var isOnline by remember { mutableStateOf(checkInternet(this@MainActivity)) }
            var inputText by remember { mutableStateOf("") }
            var slotIntent by remember { mutableStateOf<String?>(null) }
            var slotRecipient by remember { mutableStateOf<String?>(null) }
            var slotPhone by remember { mutableStateOf<String?>(null) }
            var pendingConfirm by remember { mutableStateOf<PendingConfirmation?>(null) }

            val memories = remember {
                mutableStateListOf<MemoryEntry>().apply {
                    runCatching {
                        val a = JSONArray(prefs.getString("memories_json", "[]") ?: "[]")
                        for (i in 0 until a.length()) a.getJSONObject(i).let { add(MemoryEntry(it.getLong("id"), it.getString("title"), it.getString("content"))) }
                    }
                }
            }
            val contacts = remember {
                mutableStateListOf<ContactEntry>().apply {
                    runCatching {
                        val a = JSONArray(prefs.getString("contacts_json", "[]") ?: "[]")
                        for (i in 0 until a.length()) a.getJSONObject(i).let { add(ContactEntry(it.getLong("id"), it.getString("name"), it.getString("phone"))) }
                    }
                }
            }
            fun saveMemories() {
                val a = JSONArray(); memories.forEach { a.put(JSONObject().put("id", it.id).put("title", it.title).put("content", it.content)) }
                prefs.edit().putString("memories_json", a.toString()).apply()
            }
            fun saveContacts() {
                val a = JSONArray(); contacts.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("phone", it.phone)) }
                prefs.edit().putString("contacts_json", a.toString()).apply()
            }

            val messages = remember {
                mutableStateListOf(ChatEntry(1L, false, "MEGATRON Native Core online, $ownerName. Say \"MEGATRON\" or type a command in Hindi, Hinglish, or English.", nowTimeStr(), if (isOnline && apiKey.isNotBlank()) "Online" else "Offline"))
            }
            fun replyMsg(text: String, mode: String) {
                messages.add(ChatEntry(System.currentTimeMillis(), false, text, nowTimeStr(), mode))
                if (voiceOut) speakText(text, langPref == "hi")
            }

            fun handleDirective(raw: String) {
                val cmd = raw.trim(); if (cmd.isEmpty()) return
                isOnline = checkInternet(this@MainActivity); batteryPct = getBatteryPercent(this@MainActivity)
                messages.add(ChatEntry(System.currentTimeMillis(), true, cmd, nowTimeStr(), if (isOnline) "Online" else "Offline"))
                val lower = cmd.lowercase()

                if (slotIntent != null && Regex("^(cancel|stop|band karo|mat bhejo|nahi)$").matches(lower)) {
                    slotIntent = null; slotRecipient = null; slotPhone = null
                    replyMsg("Directive aborted, $ownerName.", "Offline"); return
                }
                if (slotIntent != null) {
                    if (slotRecipient == null) {
                        val m = contacts.find { it.name.equals(cmd, true) || it.name.lowercase().contains(lower) }
                        val d = cmd.replace(Regex("[^0-9+]"), "")
                        if (m != null) { slotRecipient = m.name; slotPhone = m.phone }
                        else if (d.length >= 7) { slotRecipient = cmd; slotPhone = d }
                        else { slotRecipient = cmd; replyMsg("Share phone number for $cmd, $ownerName.", "Offline"); return }
                        if (slotIntent == "call") {
                            pendingConfirm = PendingConfirmation("Confirm Call", "Call $slotRecipient ($slotPhone)?", "call", slotPhone ?: "", "")
                            replyMsg("Ready to call $slotRecipient. Confirm on screen.", "Offline")
                            slotIntent = null; slotRecipient = null; slotPhone = null; return
                        }
                        replyMsg("Recipient $slotRecipient locked. What message should I prepare?", "Offline"); return
                    }
                    if (slotPhone == null) {
                        val d = cmd.replace(Regex("[^0-9+]"), "")
                        if (d.length >= 7) {
                            slotPhone = d
                            if (slotIntent == "call") {
                                pendingConfirm = PendingConfirmation("Confirm Call", "Call $slotRecipient ($d)?", "call", d, "")
                                replyMsg("Ready to call $slotRecipient. Confirm on screen.", "Offline")
                                slotIntent = null; slotRecipient = null; slotPhone = null; return
                            }
                            replyMsg("Number saved. Tell me the message.", "Offline"); return
                        }
                    }
                    val t = slotIntent ?: "whatsapp"; val r = slotRecipient ?: "Recipient"; val p = slotPhone ?: ""
                    slotIntent = null; slotRecipient = null; slotPhone = null
                    pendingConfirm = PendingConfirmation(if (t == "whatsapp") "Confirm WhatsApp" else "Confirm SMS", "To: $r ($p)\nMessage: \"$cmd\"", t, p, cmd)
                    replyMsg("Prepared message for $r. Please confirm on screen.", "Offline"); return
                }

                if (lower.contains("flashlight") || lower.contains("torch") || lower.contains("flash light")) {
                    torchOn = !(lower.contains("off") || lower.contains("band"))
                    val ok = setFlashlight(this@MainActivity, torchOn)
                    if (!ok) torchOn = false
                    replyMsg(if (ok) (if (torchOn) "Flashlight activated, $ownerName." else "Flashlight deactivated.") else "Torch hardware unavailable.", "Hardware"); return
                }
                if (lower.contains("battery") || lower.contains("charge")) { replyMsg("Battery level is $batteryPct%, $ownerName.", "Hardware"); return }
                if (lower.contains("open settings") || lower.contains("settings kholo")) { openSystemSettings(this@MainActivity); replyMsg("Opening Android Settings.", "System"); return }
                if (lower.contains("alarm") || lower.contains("uthana") || lower.contains("wake me")) {
                    val m = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|baje)?", RegexOption.IGNORE_CASE).find(cmd)
                    if (m != null) {
                        var h = m.groupValues[1].toIntOrNull() ?: 6; val min = m.groupValues[2].toIntOrNull() ?: 0; val mer = m.groupValues[3].lowercase()
                        if ((mer == "pm" || lower.contains("shaam") || lower.contains("raat")) && h < 12) h += 12
                        if ((mer == "am" || lower.contains("subah")) && h == 12) h = 0
                        setSystemAlarm(this@MainActivity, h, min, "MEGATRON Wake")
                        replyMsg("Alarm set for ${String.format(Locale.US, "%02d:%02d", h, min)}.", "System")
                    } else replyMsg("Specify time, e.g., \"Kal subah 6 baje uthana\".", "Offline")
                    return
                }
                if (lower.contains("whatsapp") || lower.contains("sms") || lower.contains("message") || lower.contains("call") || lower.contains("phone karo")) {
                    val type = when { lower.contains("whatsapp") -> "whatsapp"; lower.contains("call") || lower.contains("phone karo") -> "call"; else -> "sms" }
                    val m = contacts.find { lower.contains(it.name.lowercase()) }
                    if (m == null) { slotIntent = type; replyMsg("Who should I contact, $ownerName?", "Offline") }
                    else if (type == "call") { pendingConfirm = PendingConfirmation("Confirm Call", "Call ${m.name} (${m.phone})?", "call", m.phone, ""); replyMsg("Ready to call ${m.name}. Confirm.", "Offline") }
                    else { slotIntent = type; slotRecipient = m.name; slotPhone = m.phone; replyMsg("Target ${m.name} locked. What message?", "Offline") }
                    return
                }
                if (lower.startsWith("remember ") || lower.contains("yaad rakh")) {
                    val note = cmd.replace(Regex("^(remember that|remember|yaad rakhna|yaad rakho)\\s*", RegexOption.IGNORE_CASE), "").trim()
                    if (note.isNotEmpty()) { memories.add(0, MemoryEntry(System.currentTimeMillis(), "Owner Note", note)); saveMemories(); replyMsg("Saved: \"$note\".", "Memory"); return }
                }
                if (lower.contains("show notes") || lower.contains("memory dikhao") || lower.contains("my notes")) {
                    replyMsg(if (memories.isEmpty()) "Memory vault is empty." else memories.take(5).joinToString("\n") { "• ${it.title}: ${it.content}" }, "Memory"); return
                }
                if (isOnline && apiKey.isNotBlank()) {
                    voiceStateFlow.value = "processing"
                    val snap = memories.toList(); val key = apiKey.trim()
                    Thread {
                        val ans = callGeminiRestApi(key, cmd, ownerName, langPref, snap, batteryPct)
                        runOnUiThread { voiceStateFlow.value = if (wakeWordEnabledState.value) "standby" else "idle"; replyMsg(ans, "Gemini Online") }
                    }.start()
                } else {
                    val t = SimpleDateFormat("hh:mm a, dd MMM", Locale.getDefault()).format(Date())
                    replyMsg(when {
                        lower.contains("time") || lower.contains("samay") || lower.contains("baje") -> "Current time is $t, $ownerName."
                        lower.contains("hello") || lower.contains("hi") || lower.contains("namaste") -> "Namaste $ownerName. MEGATRON Core ready hai."
                        else -> "Offline Core active hai, $ownerName. General AI ke liye Settings me free Gemini API key add karein."
                    }, "Offline")
                }
            }

            commandCallbackRef.value = { handleDirective(it) }
            val voiceState by voiceStateFlow
            val wakeEnabled by wakeWordEnabledState

            Scaffold(
                containerColor = Color(0xFF07080A),
                topBar = {
                    Row(Modifier.fillMaxWidth().background(Color(0xFF0B0D11)).border(0.5.dp, Color(0xFF1F242E)).padding(16.dp, 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("MEGATRON", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 1.5.sp)
                            Text("${if (isOnline && apiKey.isNotBlank()) "Online" else "Offline"} · Bat $batteryPct%", color = Color(0xFF94A3B8), fontSize = 11.sp)
                        }
                        OutlinedButton(onClick = { showSettings = true }, border = BorderStroke(1.dp, Color(0xFF272B36)), contentPadding = PaddingValues(12.dp, 6.dp)) {
                            Text("Settings", color = Color(0xFFE2E8F0), fontSize = 12.sp)
                        }
                    }
                },
                bottomBar = {
                    NavigationBar(containerColor = Color(0xFF0B0D11), contentColor = Color.White) {
                        listOf("Core", "Controls", "Memory").forEachIndexed { idx, lbl ->
                            NavigationBarItem(
                                selected = tab == idx, onClick = { tab = idx },
                                icon = { Box(Modifier.size(8.dp).clip(CircleShape).background(if (tab == idx) Color(0xFFEF4444) else Color(0xFF475569))) },
                                label = { Text(lbl, color = if (tab == idx) Color(0xFFEF4444) else Color(0xFF94A3B8), fontWeight = if (tab == idx) FontWeight.Bold else FontWeight.Medium) }
                            )
                        }
                    }
                }
            ) { pad ->
                Box(Modifier.fillMaxSize().padding(pad)) {
                    when (tab) {
                        0 -> CoreTabView(voiceState, wakeEnabled, messages, inputText, { inputText = it }, { val t = inputText; inputText = ""; handleDirective(t) }, { stopSpeaking(); startVoiceRecognition(false) }, { stopSpeaking() }) {
                            val next = !wakeEnabled; wakeWordEnabledState.value = next; toggleWakeService(next)
                            if (next) startVoiceRecognition(true) else stopVoiceRecognition()
                        }
                        1 -> ControlsTabView(batteryPct, isOnline, torchOn, { batteryPct = getBatteryPercent(this@MainActivity); isOnline = checkInternet(this@MainActivity) }, {
                            torchOn = !torchOn; if (!setFlashlight(this@MainActivity, torchOn)) torchOn = false
                            if (voiceOut) speakText(if (torchOn) "Flashlight active." else "Flashlight off.")
                        }, { openSystemSettings(this@MainActivity) }, { h, m -> setSystemAlarm(this@MainActivity, h, m, "MEGATRON Alarm") }, { speakText("I am MEGATRON, $ownerName. All systems ready.") })
                        2 -> MemoryTabView(memories, contacts, { t, c -> memories.add(0, MemoryEntry(System.currentTimeMillis(), t, c)); saveMemories() }, { id -> memories.removeAll { it.id == id }; saveMemories() }, { n, p -> contacts.add(0, ContactEntry(System.currentTimeMillis(), n, p)); saveContacts() }, { id -> contacts.removeAll { it.id == id }; saveContacts() })
                    }
                }
            }

            if (showSettings) SettingsDialogView(ownerName, langPref, apiKey, pinHash != null, voicePitch, voiceRate, voiceOut, { o, l, k, p, r, v, np ->
                ownerName = o.ifBlank { "Owner" }; langPref = l; apiKey = k; voicePitch = p; voiceRate = r; voiceOut = v
                val ed = prefs.edit().putString("owner_name", ownerName).putString("lang_pref", langPref).putString("gemini_key", apiKey).putFloat("voice_pitch", voicePitch).putFloat("voice_rate", voiceRate).putBoolean("voice_out", voiceOut)
                if (np == "CLEAR") { pinHash = null; ed.remove("pin_hash") } else if (!np.isNullOrBlank()) { val h = sha256(np); pinHash = h; ed.putString("pin_hash", h) }
                ed.apply(); showSettings = false
            }, { showSettings = false })

            pendingConfirm?.let { c ->
                ConfirmActionDialog(c, pinHash, {
                    when (c.actionType) {
                        "whatsapp" -> openWhatsAppConfirmed(this@MainActivity, normalizePhone(c.target), c.message)
                        "sms" -> startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("sms:${c.target}?body=" + Uri.encode(c.message))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        "call" -> startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${c.target}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    pendingConfirm = null
                }, { pendingConfirm = null })
            }
        }
    }

    override fun onDestroy() {
        runCatching { speechRecognizer?.destroy() }; bassBoost?.release(); tts?.shutdown(); super.onDestroy()
    }
}

@Composable
fun CoreTabView(voiceState: String, wakeEnabled: Boolean, messages: List<ChatEntry>, inputText: String, onInputChange: (String) -> Unit, onSend: () -> Unit, onTapMic: () -> Unit, onStopSpeak: () -> Unit, onToggleWake: () -> Unit) {
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) { if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1) }
    val inf = rememberInfiniteTransition(label = "core")
    val phase by inf.animateFloat(0f, (2 * PI).toFloat(), infiniteRepeatable(tween(2400, easing = LinearEasing)), label = "w")
    val rot by inf.animateFloat(0f, 360f, infiniteRepeatable(tween(18000, easing = LinearEasing)), label = "o")

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(14.dp, 10.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xFF0D0F13)).border(1.dp, Color(0xFF1F242E), RoundedCornerShape(18.dp)).padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(when (voiceState) { "listening" -> "Listening"; "speaking" -> "Speaking"; "processing" -> "Analyzing..."; "standby" -> "Wake Active"; else -> "Core Standby" }, color = if (voiceState == "listening" || voiceState == "speaking") Color(0xFFEF4444) else Color(0xFFCBD5E1), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                OutlinedButton(onClick = onToggleWake, contentPadding = PaddingValues(12.dp, 4.dp), border = BorderStroke(1.dp, if (wakeEnabled) Color(0xFFEF4444) else Color(0xFF334155))) {
                    Text(if (wakeEnabled) "Wake On" else "Wake Off", color = if (wakeEnabled) Color(0xFFFCA5A5) else Color(0xFF94A3B8), fontSize = 11.sp)
                }
            }
            Box(Modifier.size(160.dp).clickable { if (voiceState == "speaking") onStopSpeak() else onTapMic() }, contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val cx = size.width / 2f; val cy = size.height / 2f; val r = size.minDimension * 0.30f
                    drawArc(if (voiceState == "listening" || voiceState == "speaking") Color(0xFFEF4444) else Color(0xFF334155), rot, 240f, false, style = Stroke(3f))
                    for (i in 0 until 36) {
                        val a = (i / 36f) * (2f * PI.toFloat())
                        val amp = when (voiceState) { "speaking" -> 12f + 16f * abs(sin(phase * 2.5f + i * 0.5f)); "listening" -> 10f + 14f * abs(sin(phase * 1.8f + i * 0.4f)); "processing" -> 8f + 8f * abs(cos(phase * 3f - i * 0.3f)); else -> 4f + 3f * abs(sin(phase + i * 0.25f)) }
                        drawLine(if (voiceState == "listening" || voiceState == "speaking") Color(0xFFEF4444) else Color(0xFF64748B), Offset(cx + cos(a) * (r + 10f), cy + sin(a) * (r + 10f)), Offset(cx + cos(a) * (r + 10f + amp), cy + sin(a) * (r + 10f + amp)), 4f, StrokeCap.Round)
                    }
                    drawCircle(Brush.radialGradient(listOf(Color(0xFFEF4444), Color(0xFF7F1D1D), Color(0xFF111318)), Offset(cx, cy), r), r)
                }
                Text("CORE", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onTapMic, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))) { Text(if (voiceState == "listening") "Listening..." else "Speak Command", color = Color.White, fontSize = 12.sp) }
                if (voiceState == "speaking") OutlinedButton(onClick = onStopSpeak, border = BorderStroke(1.dp, Color(0xFFEF4444))) { Text("Stop", color = Color(0xFFFCA5A5), fontSize = 12.sp) }
            }
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(messages, key = { it.id }) { m ->
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (m.isUser) Alignment.End else Alignment.Start) {
                    Column(Modifier.widthIn(max = 310.dp).clip(RoundedCornerShape(14.dp)).background(if (m.isUser) Color(0xFF281215) else Color(0xFF14171D)).border(1.dp, if (m.isUser) Color(0xFF7F1D1D) else Color(0xFF232834), RoundedCornerShape(14.dp)).padding(12.dp)) {
                        Text("${if (m.isUser) "Owner" else "MEGATRON"} · ${m.modeLabel} · ${m.time}", color = Color(0xFF94A3B8), fontSize = 10.sp)
                        Spacer(Modifier.height(4.dp))
                        Text(m.text, color = Color(0xFFE2E8F0), fontSize = 13.sp, lineHeight = 19.sp)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().background(Color(0xFF0B0D11)).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = inputText, onValueChange = onInputChange, placeholder = { Text("Hindi, Hinglish, or English...", color = Color(0xFF64748B), fontSize = 13.sp) }, textStyle = TextStyle(color = Color.White, fontSize = 14.sp), singleLine = true, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Button(onClick = onSend, modifier = Modifier.height(52.dp), shape = RoundedCornerShape(12.dp), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))) { Text("Send", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

@Composable
fun ControlsTabView(batteryPct: Int, isOnline: Boolean, torchOn: Boolean, onRefresh: () -> Unit, onToggleTorch: () -> Unit, onOpenSettings: () -> Unit, onQuickAlarm: (Int, Int) -> Unit, onTestVoice: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Device & Automation", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatBox("Battery", "$batteryPct%", Modifier.weight(1f)); StatBox("Network", if (isOnline) "Online" else "Offline", Modifier.weight(1f))
        }
        Button(onClick = onToggleTorch, modifier = Modifier.fillMaxWidth().height(48.dp), colors = ButtonDefaults.buttonColors(containerColor = if (torchOn) Color(0xFFDC2626) else Color(0xFF1A1E26))) {
            Text(if (torchOn) "Flashlight: ON (Tap to Off)" else "Flashlight: OFF (Tap to On)", color = Color.White)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { onQuickAlarm(6, 0) }, modifier = Modifier.weight(1f)) { Text("Alarm 06:00", color = Color.White) }
            OutlinedButton(onClick = onOpenSettings, modifier = Modifier.weight(1f)) { Text("Android Settings", color = Color.White) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = onTestVoice, modifier = Modifier.weight(1f)) { Text("Test Voice", color = Color.White) }
            OutlinedButton(onClick = onRefresh, modifier = Modifier.weight(1f)) { Text("Refresh Status", color = Color.White) }
        }
    }
}

@Composable
fun StatBox(label: String, value: String, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(14.dp)).background(Color(0xFF0D0F13)).border(1.dp, Color(0xFF1F242E), RoundedCornerShape(14.dp)).padding(14.dp)) {
        Text(label, color = Color(0xFF94A3B8), fontSize = 11.sp); Spacer(Modifier.height(4.dp))
        Text(value, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
    }
}

@Composable
fun MemoryTabView(memories: List<MemoryEntry>, contacts: List<ContactEntry>, onAddMemory: (String, String) -> Unit, onDeleteMemory: (Long) -> Unit, onAddContact: (String, String) -> Unit, onDeleteContact: (Long) -> Unit) {
    var noteTitle by remember { mutableStateOf("") }; var noteBody by remember { mutableStateOf("") }
    var cName by remember { mutableStateOf("") }; var cPhone by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Memory Vault", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        OutlinedTextField(value = noteTitle, onValueChange = { noteTitle = it }, placeholder = { Text("Note title", color = Color(0xFF64748B)) }, textStyle = TextStyle(color = Color.White, fontSize = 14.sp), modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = noteBody, onValueChange = { noteBody = it }, placeholder = { Text("Detail to remember...", color = Color(0xFF64748B)) }, textStyle = TextStyle(color = Color.White, fontSize = 14.sp), modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Button(onClick = { if (noteBody.isNotBlank()) { onAddMemory(noteTitle.ifBlank { "Note" }, noteBody); noteTitle = ""; noteBody = "" } }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))) { Text("Save", color = Color.White, fontSize = 12.sp) }
        }
        memories.forEach { m ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF14171D)).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text(m.title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp); Text(m.content, color = Color(0xFFCBD5E1), fontSize = 12.sp) }
                TextButton(onClick = { onDeleteMemory(m.id) }) { Text("Delete", color = Color(0xFFEF4444), fontSize = 12.sp) }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF1F242E)))
        Text("Approved Contacts", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = cName, onValueChange = { cName = it }, placeholder = { Text("Name", color = Color(0xFF64748B)) }, textStyle = TextStyle(color = Color.White, fontSize = 13.sp), modifier = Modifier.weight(1f))
            OutlinedTextField(value = cPhone, onValueChange = { cPhone = it }, placeholder = { Text("+91...", color = Color(0xFF64748B)) }, textStyle = TextStyle(color = Color.White, fontSize = 13.sp), modifier = Modifier.weight(1f))
            Button(onClick = { if (cName.isNotBlank() && cPhone.isNotBlank()) { onAddContact(cName.trim(), cPhone.trim()); cName = ""; cPhone = "" } }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))) { Text("Add", color = Color.White, fontSize = 12.sp) }
        }
        contacts.forEach { c ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF14171D)).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text(c.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp); Text(c.phone, color = Color(0xFF94A3B8), fontSize = 12.sp, fontFamily = FontFamily.Monospace) }
                TextButton(onClick = { onDeleteContact(c.id) }) { Text("Delete", color = Color(0xFFEF4444), fontSize = 12.sp) }
            }
        }
    }
}

@Composable
fun SettingsDialogView(ownerName: String, langPref: String, apiKey: String, hasPin: Boolean, voicePitch: Float, voiceRate: Float, voiceOut: Boolean, onSave: (String, String, String, Float, Float, Boolean, String?) -> Unit, onDismiss: () -> Unit) {
    var owner by remember { mutableStateOf(ownerName) }; var lang by remember { mutableStateOf(langPref) }
    var key by remember { mutableStateOf(apiKey) }; var pitch by remember { mutableStateOf(voicePitch) }
    var rate by remember { mutableStateOf(voiceRate) }; var vOut by remember { mutableStateOf(voiceOut) }; var pinInput by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Color(0xFF0D0F13),
        title = { Text("MEGATRON Settings", color = Color.White, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(value = owner, onValueChange = { owner = it }, label = { Text("Owner Title", color = Color(0xFF94A3B8)) }, textStyle = TextStyle(color = Color.White, fontSize = 14.sp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("auto" to "Auto", "en" to "English", "hi" to "Hindi").forEach { (code, lbl) ->
                        OutlinedButton(onClick = { lang = code }, border = BorderStroke(1.dp, if (lang == code) Color(0xFFEF4444) else Color(0xFF334155))) { Text(lbl, color = Color.White, fontSize = 11.sp) }
                    }
                }
                OutlinedTextField(value = key, onValueChange = { key = it }, label = { Text("Free Gemini API Key (Optional)", color = Color(0xFF94A3B8)) }, textStyle = TextStyle(color = Color.White, fontSize = 14.sp), visualTransformation = PasswordVisualTransformation())
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) { Text("Voice Output", color = Color.White, fontSize = 13.sp); Switch(checked = vOut, onCheckedChange = { vOut = it }) }
                Text("Pitch: ${String.format(Locale.US, "%.2f", pitch)}", color = Color(0xFFCBD5E1), fontSize = 12.sp); Slider(pitch, { pitch = it }, valueRange = 0.4f..0.9f)
                Text("Rate: ${String.format(Locale.US, "%.2f", rate)}x", color = Color(0xFFCBD5E1), fontSize = 12.sp); Slider(rate, { rate = it }, valueRange = 0.7f..1.1f)
                OutlinedTextField(value = pinInput, onValueChange = { pinInput = it }, label = { Text(if (hasPin) "Change PIN (or leave blank)" else "Set 4-digit PIN", color = Color(0xFF94A3B8)) }, textStyle = TextStyle(color = Color.White, fontSize = 14.sp), visualTransformation = PasswordVisualTransformation())
            }
        },
        confirmButton = { Button(onClick = { onSave(owner, lang, key, pitch, rate, vOut, pinInput.ifBlank { null }) }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))) { Text("Save", color = Color.White) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Color(0xFF94A3B8)) } }
    )
}

@Composable
fun ConfirmActionDialog(conf: PendingConfirmation, pinHash: String?, onConfirm: () -> Unit, onCancel: () -> Unit) {
    var pinEntry by remember { mutableStateOf("") }; var pinErr by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel, containerColor = Color(0xFF0D0F13),
        title = { Text(conf.title, color = Color.White, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(conf.details, color = Color(0xFFE2E8F0), fontSize = 13.sp)
                if (pinHash != null) OutlinedTextField(value = pinEntry, onValueChange = { pinEntry = it; pinErr = "" }, label = { Text("Enter Owner PIN", color = Color(0xFF94A3B8)) }, textStyle = TextStyle(color = Color.White, fontSize = 14.sp), visualTransformation = PasswordVisualTransformation())
                if (pinErr.isNotEmpty()) Text(pinErr, color = Color(0xFFEF4444), fontSize = 12.sp)
            }
        },
        confirmButton = { Button(onClick = { if (pinHash != null && sha256(pinEntry.trim()) != pinHash) pinErr = "Incorrect PIN" else onConfirm() }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))) { Text("Confirm", color = Color.White) } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel", color = Color(0xFF94A3B8)) } }
    )
}
