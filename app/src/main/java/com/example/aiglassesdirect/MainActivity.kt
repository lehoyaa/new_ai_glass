package com.example.aiglassesdirect

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class MainActivity : ComponentActivity() {
    private var glassService by mutableStateOf<GeminiGlassService?>(null)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            glassService = (service as? GeminiGlassService.LocalBinder)?.getService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            glassService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Bind service safely without calling startForegroundService() before runtime permissions are granted
        // (prevents Android 14/15 targetSdk 35 SecurityException crash on launch)
        runCatching {
            val svcIntent = Intent(this, GeminiGlassService::class.java)
            bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)
        }

        setContent {
            MaterialTheme {
                MainScreen(service = glassService)
            }
        }
    }

    override fun onDestroy() {
        runCatching { unbindService(connection) }
        super.onDestroy()
    }
}
