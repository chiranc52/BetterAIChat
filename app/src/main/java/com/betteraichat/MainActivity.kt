package com.betteraichat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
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
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            startWakeWordService()
        }
    }

    private fun checkAndStartWakeWord() {
        val neededPermissions = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            neededPermissions.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            neededPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (neededPermissions.isEmpty()) {
            startWakeWordService()
        } else {
            permissionLauncher.launch(neededPermissions.toTypedArray())
        }
    }

    private fun startWakeWordService() {
        val serviceIntent = Intent(this, WakeWordService::class.java)
        runCatching {
            ContextCompat.startForegroundService(this, serviceIntent)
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
        checkAndStartWakeWord()
        handleShareIntent(intent)
        setContent {
            BetterAIChatTheme {
                AppNavHost()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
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
