package com.epitaka.epitaka_app

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.*

class GenAiTtsHandler(
    private val context: Context,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler {

    private val channel = MethodChannel(messenger, "epitaka/genai_tts")
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val engine = GeminiKokoroEngine(context)
    private val prefs: SharedPreferences = context.getSharedPreferences("epitaka_gemini_prefs", Context.MODE_PRIVATE)

    init {
        channel.setMethodCallHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "isAvailable" -> {
                // Return available immediately (Model downloaded via AAR/Assets)
                result.success("available")
            }
            "download" -> {
                // Initialize Kokoro to copy assets
                scope.launch(Dispatchers.IO) {
                    engine.initKokoroIfNeeded()
                    launch(Dispatchers.Main) {
                        channel.invokeMethod("onVoiceReady", null)
                        result.success("available")
                    }
                }
            }
            "speak" -> {
                val text = call.argument<String>("text")
                val language = call.argument<String>("language") ?: "en-US"
                if (text.isNullOrBlank()) {
                    result.error("BAD_ARGS", "text required", null)
                    return
                }
                speak(text, language)
                result.success("started")
            }
            "stop" -> {
                engine.stop()
                result.success(true)
            }
            "release" -> {
                engine.stop()
                result.success(true)
            }
            else -> result.notImplemented()
        }
    }

    private fun speak(text: String, languageTag: String) {
        val isEnglish = languageTag.startsWith("en")
        
        val cb = object : GeminiKokoroEngine.Callback {
            override fun onStarted() {
                scope.launch(Dispatchers.Main) { channel.invokeMethod("onStart", null) }
            }
            override fun onDone() {
                scope.launch(Dispatchers.Main) { channel.invokeMethod("onDone", null) }
            }
            override fun onError(msg: String) {
                scope.launch(Dispatchers.Main) { channel.invokeMethod("onError", msg) }
            }
        }

        if (isEnglish) {
            engine.speakOffline(text, 1.0f, cb)
        } else {
            val keysRaw = prefs.getString("api_keys", "") ?: ""
            val keys = keysRaw.split(Regex("[,;\\s\\n\\r]+")).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val dramaMode = prefs.getBoolean("drama_mode", true)
            // Note: E-Pitaka provides speechRate natively via platform channel, but we can default to 0.7f here
            engine.speakCloud(text, keys, languageTag.startsWith("si") || languageTag.startsWith("pi"), dramaMode, 0.7f, cb)
        }
    }

    fun release() {
        engine.stop()
        channel.setMethodCallHandler(null)
        scope.cancel()
    }
}
