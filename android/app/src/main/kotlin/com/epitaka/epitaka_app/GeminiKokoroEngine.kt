package com.epitaka.epitaka_app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import android.util.Log
import com.k2fsa.sherpa.onnx.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStreamReader
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

class GeminiKokoroEngine(private val context: Context) {
    private var kokoroTts: OfflineTts? = null
    private val cancelled = AtomicBoolean(false)
    private var activeTrack: AudioTrack? = null
    private var activeConn: HttpsURLConnection? = null
    private val cooldownMap = ConcurrentHashMap<String, Long>()
    
    interface Callback {
        fun onStarted()
        fun onDone()
        fun onError(msg: String)
    }

    fun stop() {
        cancelled.set(true)
        try { activeConn?.disconnect() } catch (e: Exception) {}
        try { 
            activeTrack?.let { 
                it.pause()
                it.flush()
                it.stop()
                it.release() 
            } 
        } catch (e: Exception) {}
        activeConn = null
        activeTrack = null
    }

    
    
    
    
    fun initKokoroIfNeeded(): Boolean {
        if (kokoroTts != null) return true
        try {
            val modelDir = java.io.File(context.filesDir, "kokoro")
            if (!java.io.File(modelDir, "model.int8.onnx").exists() || !java.io.File(modelDir, "espeak-ng-data/phontab").exists()) {
                android.util.Log.i("TTS", "Copying Kokoro models to phone storage (First time only)...")
                copyAssets("kokoro", modelDir.absolutePath)
            }
            val config = com.k2fsa.sherpa.onnx.OfflineTtsConfig(
                model = com.k2fsa.sherpa.onnx.OfflineTtsModelConfig(
                    kokoro = com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig(
                        model = "${modelDir.absolutePath}/model.int8.onnx",
                        voices = "${modelDir.absolutePath}/voices.bin",
                        tokens = "${modelDir.absolutePath}/tokens.txt",
                        lexicon = "${modelDir.absolutePath}/lexicon.us.txt",
                        dataDir = "${modelDir.absolutePath}/espeak-ng-data",
                        lengthScale = 1.0f
                    ),
                    numThreads = 2,
                    debug = false,
                    provider = "cpu"
                )
            )
            // MUST pass assetManager = null to read from absolute file paths!
            kokoroTts = com.k2fsa.sherpa.onnx.OfflineTts(assetManager = null, config = config)
            return true
        } catch (e: Exception) {
            android.util.Log.e("TTS", "Kokoro Init failed: ${e.message}")
            return false
        }
    }

    private fun copyAssets(path: String, outPath: String) {
        val assets = context.assets
        var isDir = false
        try {
            val files = assets.list(path)
            isDir = !files.isNullOrEmpty()
        } catch (e: Exception) {
            isDir = false
        }
        
        if (!isDir) {
            try {
                assets.open(path).use { ins ->
                    java.io.File(outPath).outputStream().use { outs -> ins.copyTo(outs) }
                }
            } catch (e: Exception) {
                android.util.Log.e("TTS", "Asset copy fail: $path")
            }
        } else {
            java.io.File(outPath).mkdirs()
            val files = assets.list(path) ?: emptyArray()
            for (file in files) {
                copyAssets("$path/$file", "$outPath/$file")
            }
        }
    }

    fun speakOffline(text: String, speed: Float, cb: Callback) {
        stop()
        cancelled.set(false)
        thread {
            try {
                if (!initKokoroIfNeeded()) { cb.onError("Kokoro Model not ready"); return@thread }
                // sid 30 = bm_george (Deep Male)
                val audio = kokoroTts!!.generate(text, sid = 30, speed = speed)
                if (audio == null || audio.samples.isEmpty()) {
                    cb.onError("Kokoro generated empty audio!")
                    return@thread
                }
                val pcm = floatArrayToPcm16(audio.samples)
                if (cancelled.get()) return@thread
                playPcm(pcm, audio.sampleRate, cb)
            } catch (e: Exception) {
                cb.onError("Kokoro Err: ${e.message}")
            }
        }
    }

    private fun floatArrayToPcm16(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            var s = (samples[i] * 32767).toInt()
            s = s.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    fun speakCloud(text: String, keys: List<String>, isPali: Boolean, dramaMode: Boolean, speed: Float, cb: Callback) {
        stop()
        cancelled.set(false)
        thread {
            if (keys.isEmpty()) { cb.onError("No API Keys"); return@thread }
            val models = listOf("gemini-3.8-flash-lite-tts", "gemini-3.8-flash-tts")
            val now = System.currentTimeMillis()
            val pairs = mutableListOf<Pair<String, String>>()
            for (k in keys) for (m in models) {
                val until = cooldownMap["$k|$m"] ?: 0L
                if (now >= until) pairs.add(Pair(k, m))
            }
            if (pairs.isEmpty()) pairs.add(Pair(keys[0], models[0]))

            var lastErr = "Synthesis failed"
            for (pair in pairs) {
                if (cancelled.get()) return@thread
                val (key, model) = pair
                try {
                    val code = streamGemini(text, key, model, isPali, dramaMode, speed, cb)
                    if (code == 200) { if (!cancelled.get()) cb.onDone(); return@thread }
                    lastErr = "$model HTTP $code"
                    val cd = if (code == 429) 120_000L else 600_000L
                    cooldownMap["$key|$model"] = System.currentTimeMillis() + cd
                    if (code !in listOf(429, 401, 403) && code < 500) break
                } catch (e: Exception) {
                    if (cancelled.get()) return@thread
                    lastErr = e.message ?: "Net Err"
                }
            }
            if (!cancelled.get()) cb.onError(lastErr)
        }
    }

    private fun streamGemini(text: String, apiKey: String, model: String, isPali: Boolean, dramaMode: Boolean, speed: Float, cb: Callback): Int {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/interactions")
        val conn = url.openConnection() as HttpsURLConnection
        activeConn = conn
        conn.requestMethod = "POST"
        conn.connectTimeout = 10000
        conn.readTimeout = 60000
        conn.doOutput = true
        conn.setRequestProperty("x-goog-api-key", apiKey)
        conn.setRequestProperty("Content-Type", "application/json")
        
        val spHint = if (speed <= 0.78f) "noticeably slower measured pace, natural volume" else "clear steady pace"
        val bStyle = "calm, deeply dignified Buddhist Dhamma tone, $spHint"
        
        val contentArr = JSONArray()
        val speechCfgObj: Any
        
        // Simplified Drama Mode logic for inline E-Pitaka
        val isGatha = text.contains("...") || text.split("\n").size > 2 // Basic gatha detection
        if (dramaMode && !isGatha && text.length > 50 && !isPali) {
            // Very simple fallback classifier for E-Pitaka
            contentArr.put(JSONObject().put("type", "text").put("text", text).put("annotations", JSONArray().put(JSONObject().put("type", "speech_metadata").put("speaker", "Buddha").put("style", bStyle))))
            speechCfgObj = JSONObject().put("speakers", JSONArray().put(JSONObject().put("speaker", "Buddha").put("voice", "Charon")).put(JSONObject().put("speaker", "Other").put("voice", "Sadaltager")))
        } else {
            contentArr.put(JSONObject().put("type", "text").put("text", text).put("annotations", JSONArray().put(JSONObject().put("type", "speech_metadata").put("style", bStyle))))
            speechCfgObj = JSONArray().put(JSONObject().put("voice", "Charon"))
        }

        val body = JSONObject()
            .put("model", model)
            .put("input", JSONArray().put(JSONObject().put("type", "user_input").put("content", contentArr)))
            .put("response_format", JSONObject().put("type", "audio").put("mime_type", "audio/l16").put("sample_rate", 24000))
            .put("generation_config", JSONObject().put("speech_config", speechCfgObj))
            .put("stream", true)

        conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
        val status = conn.responseCode
        if (status != 200) {
            conn.disconnect()
            return status
        }

        val queue = LinkedBlockingQueue<ByteArray>()
        val END = ByteArray(0)
        val dlThread = thread {
            try {
                InputStreamReader(conn.inputStream, StandardCharsets.UTF_8).buffered().use { br ->
                    var line: String? = null
                    while (!cancelled.get() && br.readLine().also { line = it } != null) {
                        if (!line!!.startsWith("data:")) continue
                        val raw = line!!.substring(5).trim()
                        if (raw.isEmpty() || raw == "[DONE]") continue
                        val j = JSONObject(raw)
                        val delta = j.optJSONObject("delta") ?: continue
                        if (delta.optString("type") != "audio") continue
                        val b64 = delta.optString("data", "")
                        if (b64.isNotEmpty()) {
                            val dec = Base64.decode(b64, Base64.DEFAULT)
                            if (dec.isNotEmpty()) queue.offer(dec)
                        }
                    }
                }
            } catch (e: Exception) {} finally {
                conn.disconnect()
                queue.offer(END)
            }
        }

        playStreamQueue(queue, 24000, cb)
        return 200
    }

    private fun playPcm(pcm: ByteArray, rate: Int, cb: Callback) {
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(minBuf, rate * 4)).setTransferMode(AudioTrack.MODE_STREAM).build()
        activeTrack = track
        track.play()
        cb.onStarted()
        
        var off = 0
        val step = 16384
        while (!cancelled.get() && off < pcm.size) {
            val len = minOf(step, pcm.size - off)
            track.write(pcm, off, len)
            off += len
        }
        drainTrack(track, pcm.size.toLong())
    }

    private fun playStreamQueue(queue: LinkedBlockingQueue<ByteArray>, rate: Int, cb: Callback) {
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(minBuf, rate * 4)).setTransferMode(AudioTrack.MODE_STREAM).build()
        activeTrack = track
        
        var started = false
        var totalBytes = 0L
        while (!cancelled.get()) {
            val pcm = queue.take()
            if (pcm === ByteArray(0)) break
            if (!started) { started = true; track.play(); cb.onStarted() }
            track.write(pcm, 0, pcm.size)
            totalBytes += pcm.size
        }
        if (started && !cancelled.get()) drainTrack(track, totalBytes)
        else { try { track.stop(); track.release() } catch (e: Exception) {} }
    }

    private fun drainTrack(track: AudioTrack, totalBytes: Long) {
        val tf = totalBytes / 2
        var lp = -1
        var lm = System.currentTimeMillis()
        while (!cancelled.get()) {
            val pos = track.playbackHeadPosition
            if (pos >= tf) break
            if (pos != lp) { lp = pos; lm = System.currentTimeMillis() }
            else if (System.currentTimeMillis() - lm > 700) break
            try { Thread.sleep(40) } catch (e: Exception) { break }
        }
        try { track.stop(); track.release() } catch (e: Exception) {}
    }
}
