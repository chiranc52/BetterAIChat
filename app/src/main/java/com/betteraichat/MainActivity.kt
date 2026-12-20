package com.betteraichat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.betteraichat.tools.ShizukuManager
import com.betteraichat.tools.WakeWordService
import com.betteraichat.ui.navigation.AppNavHost
import com.betteraichat.ui.theme.BetterAIChatTheme
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // WakeWordService ஆஃப் பண்ணியாச்சு, வெறும் மைக் பர்மிஷன் மட்டும் போதும்.
    }

    private fun ensureMicPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun stopWakeWordService() {
        val serviceIntent = Intent(this, WakeWordService::class.java)
        runCatching {
            stopService(serviceIntent)
        }
    }

    private fun currentLocale(): java.util.Locale? {
        val lang = (application as BetterAIChatApp).container.settings.getLanguage()
        return when (lang) {
            com.betteraichat.core.storage.AppLanguage.EN -> java.util.Locale("en")
            else -> java.util.Locale("en") // Default always English (No Chinese)
        }
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        val loc = java.util.Locale("en")
        val base = if (android.os.Build.VERSION.SDK_INT < 33) {
            val config = android.content.res.Configuration(newBase.resources.configuration)
            config.setLocale(loc)
            newBase.createConfigurationContext(config)
        } else newBase
        super.attachBaseContext(base)
    }

    private fun applyLanguage() {
        val locale = currentLocale() ?: return
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            runCatching {
                val lm = getSystemService(android.app.LocaleManager::class.java)
                lm.applicationLocales = android.os.LocaleList(locale)
            }
        }
    }

    private val shizukuListener =
        rikka.shizuku.Shizuku.OnRequestPermissionResultListener { requestCode, result ->
            if (requestCode == ShizukuManager.REQUEST_CODE) {
                (application as BetterAIChatApp).container.shizukuManager.onPermissionResult(
                    result == android.content.pm.PackageManager.PERMISSION_GRANTED
                )
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyLanguage()
        enableEdgeToEdge()
        Shizuku.addRequestPermissionResultListener(shizukuListener)

        // பேக்ரவுண்ட் WakeWordService-ஐ நிரந்தரமா நிறுத்திருவோம் (0% battery drain)
        stopWakeWordService()
        ensureMicPermission()

        // Side button double-press / App icon வழியா ஓபன் பண்ணும்போது auto-listen ஆக:
        val container = (application as BetterAIChatApp).container
        if (intent?.action == Intent.ACTION_MAIN) {
            container.shareNavTick.value = container.shareNavTick.value + 1
        }

        handleShareIntent(intent)
        setContent {
            BetterAIChatTheme {
                AppNavHost()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        stopWakeWordService()
        handleShareIntent(intent)
        if (intent.action == Intent.ACTION_MAIN) {
            val container = (application as BetterAIChatApp).container
            container.shareNavTick.value = container.shareNavTick.value + 1
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val container = (application as BetterAIChatApp).container

        if (intent.getBooleanExtra("WAKE_WORD_TRIGGERED", false)) {
            intent.removeExtra("WAKE_WORD_TRIGGERED")
            container.shareNavTick.value = container.shareNavTick.value + 1
            return
        }

        if (intent.action == Intent.ACTION_VIEW && intent.data?.scheme == "betteraichat") {
            val text = intent.data?.getQueryParameter("text")?.trim()?.take(8000)
            if (!text.isNullOrBlank()) {
                container.pendingShareText = text
                container.shareNavTick.value = container.shareNavTick.value + 1
            }
            intent.action = Intent.ACTION_MAIN
            return
        }
        if (intent.action != Intent.ACTION_SEND) return
        when (intent.type) {
            "text/plain" -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
                if (!text.isNullOrBlank()) container.pendingShareText = text
            }
            else -> {
                if (intent.type?.startsWith("image/") == true) {
                    val uri = if (android.os.Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(Intent.EXTRA_STREAM)
                    }
                    if (uri != null) container.pendingShareImage = uri
                }
            }
        }
        container.shareNavTick.value = container.shareNavTick.value + 1
        intent.action = Intent.ACTION_MAIN
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuListener)
        super.onDestroy()
    }
}
