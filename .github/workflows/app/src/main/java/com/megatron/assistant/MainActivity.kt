package com.megatron.assistant

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.megatron.assistant.device.PhoneAutomationController
import com.megatron.assistant.service.WakeWordForegroundService
import com.megatron.assistant.voice.MegatronVoiceEngine

class MainActivity : ComponentActivity() {
    private lateinit var voiceEngine: MegatronVoiceEngine
    private lateinit var controller: PhoneAutomationController

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        voiceEngine = MegatronVoiceEngine(this)
        controller = PhoneAutomationController(this)

        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())

        setContent {
            var torchOn by remember { mutableStateOf(false) }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF07080A))
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("MEGATRON CORE", color = Color(0xFFEF4444), style = MaterialTheme.typography.headlineMedium)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Battery: ${controller.getBatteryPercent()}%",
                        color = Color(0xFFE6E8EC)
                    )
                    Spacer(Modifier.height(20.dp))
                    Button(
                        onClick = {
                            torchOn = !torchOn
                            controller.setFlashlight(torchOn)
                            voiceEngine.speak(
                                if (torchOn) "Flashlight activated, Owner." else "Flashlight deactivated.",
                                isHindi = false
                            )
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))
                    ) {
                        Text(if (torchOn) "Turn Off Flashlight" else "Turn On Flashlight")
                    }
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(onClick = {
                        val svc = Intent(this@MainActivity, WakeWordForegroundService::class.java)
                        startForegroundService(svc)
                    }) {
                        Text("Start Always-On Wake Service", color = Color.White)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        voiceEngine.shutdown()
        super.onDestroy()
    }
}
