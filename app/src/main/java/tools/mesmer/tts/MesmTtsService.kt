package com.mesm.tts

import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.MediaStore
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MesmTtsService : TextToSpeechService() {

    companion object {
        private const val TAG = "MesmTtsService"
        private const val VOICE_NAME = "mesm-heart-en-us"

        @Volatile var isAppForeground: Boolean = false
        @Volatile var lastStatusText: String = "Status: Idle"
        @Volatile var lastBenchText: String = "Benchmark: Ready (press Test Voice)"
        @Volatile var statusListener: ((String, String) -> Unit)? = null

        // Cache of the most recent stereo PCM stream for "Save Last WAV"
        private val wavLock = Any()
        @Volatile private var lastStereoPcm: ByteArray? = null
        @Volatile private var lastSampleRate: Int = 24000

        private fun updateStatus(status: String? = null, bench: String? = null) {
            if (status != null) lastStatusText = status
            if (bench != null) lastBenchText = bench
            statusListener?.invoke(lastStatusText, lastBenchText)
        }

        fun saveLastWavToDownloads(context: Context): Result<String> {
            val pcmData: ByteArray
            val rate: Int
            synchronized(wavLock) {
                pcmData = lastStereoPcm ?: return Result.failure(
                    IllegalStateException("No audio cached yet. Press Test Voice first.")
                )
                rate = lastSampleRate
            }

            if (pcmData.isEmpty()) {
                return Result.failure(IllegalStateException("Cached audio is empty."))
            }

            val wavBytes = buildStereoWav(pcmData, rate)
            val fileName = "mesm_stereo_${System.currentTimeMillis()}.wav"

            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val resolver = context.contentResolver
                    val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return Result.failure(IllegalStateException("Failed to create MediaStore entry"))

                    resolver.openOutputStream(uri)?.use { out ->
                        out.write(wavBytes)
                    }

                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    Result.success("Downloads/$fileName")
                } else {
                    @Suppress("DEPRECATION")
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    dir.mkdirs()
                    val outFile = File(dir, fileName)
                    FileOutputStream(outFile).use { it.write(wavBytes) }
                    Result.success(outFile.absolutePath)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

        private fun buildStereoWav(pcmData: ByteArray, sampleRate: Int): ByteArray {
            val numChannels = 2
            val bitsPerSample = 16
            val byteRate = sampleRate * numChannels * (bitsPerSample / 8)
            val blockAlign = numChannels * (bitsPerSample / 8)
            val dataSize = pcmData.size
            val chunkSize = 36 + dataSize

            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(chunkSize)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16) // PCM subchunk size
                putShort(1) // AudioFormat = 1 (PCM)
                putShort(numChannels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign.toShort())
                putShort(bitsPerSample.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataSize)
            }.array()

            return ByteArray(44 + dataSize).apply {
                System.arraycopy(header, 0, this, 0, 44)
                System.arraycopy(pcmData, 0, this, 44, dataSize)
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var sampleRate = 24000
    private val readyLatch = CountDownLatch(1)

    @Volatile private var activeCallback: SynthesisCallback? = null
    @Volatile private var audioQueue: LinkedBlockingQueue<ByteArray>? = null
    @Volatile private var synthesisLatch: CountDownLatch? = null
    @Volatile private var stopRequested = false

    private var lastAppliedCoreMode = ""
    private var captureBuffer: ByteArrayOutputStream? = null

    override fun onCreate() {
        super.onCreate()
        updateStatus(status = "Status: Initializing WebView & WASM...")
        mainHandler.post { initWebView() }
    }

    private fun initWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        val wv = WebView(applicationContext).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    return assetLoader.shouldInterceptRequest(request.url)
                }
            }
            addJavascriptInterface(Bridge(), "AndroidBridge")
            loadUrl("https://androidplatform.net")
        }
        webView = wv
    }

    private fun applyCoreMode(mode: String) {
        if (mode == lastAppliedCoreMode) return
        lastAppliedCoreMode = mode
        try {
            val tid = Process.myTid()
            when (mode) {
                "big" -> Process.setThreadPriority(tid, Process.THREAD_PRIORITY_URGENT_AUDIO)
                "little" -> Process.setThreadPriority(tid, Process.THREAD_PRIORITY_BACKGROUND)
                else -> Process.setThreadPriority(tid, Process.THREAD_PRIORITY_DEFAULT)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Core/priority hint skipped: ${e.message}")
        }
    }

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        if (lang == null) return TextToSpeech.LANG_NOT_SUPPORTED
        val l = lang.lowercase(Locale.US)
        if (l == "eng" || l == "en") {
            val c = country?.uppercase(Locale.US) ?: ""
            return if (c == "USA" || c == "US" || c.isEmpty()) {
                TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
            } else {
                TextToSpeech.LANG_AVAILABLE
            }
        }
        return TextToSpeech.LANG_NOT_SUPPORTED
    }

    override fun onGetLanguage(): Array<String> = arrayOf("eng", "USA", "")

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int {
        return onIsLanguageAvailable(lang, country, variant)
    }

    override fun onGetVoices(): List<Voice> {
        return listOf(
            Voice(
                VOICE_NAME,
                Locale.US,
                Voice.QUALITY_HIGH,
                Voice.LATENCY_LOW,
                false,
                emptySet()
            )
        )
    }

    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String {
        return VOICE_NAME
    }

    override fun onIsValidVoiceName(voiceName: String?): Int {
        return if (voiceName == VOICE_NAME) TextToSpeech.SUCCESS else TextToSpeech.ERROR
    }

    override fun onLoadVoice(voiceName: String?): Int {
        return if (voiceName == VOICE_NAME) TextToSpeech.SUCCESS else TextToSpeech.ERROR
    }

    override fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {
        if (request == null || callback == null) return

        if (!readyLatch.await(15, TimeUnit.SECONDS)) {
            Log.e(TAG, "Engine readiness timeout")
            callback.error()
            return
        }

        val text = request.charSequenceText?.toString()?.trim() ?: ""
        if (text.isEmpty()) {
            callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 2)
            callback.done()
            return
        }

        val prefs = getSharedPreferences("mesm_prefs", MODE_PRIVATE)
        val model = prefs.getString("model", "v3") ?: "v3"
        val chunkMode = prefs.getString("chunk_mode", "adaptive") ?: "adaptive"
        val coreMode = prefs.getString("core_mode", "big") ?: "big"
        val speedScale = prefs.getFloat("speed_scale", 1.0f)
        val pitchScale = prefs.getFloat("pitch_scale", 1.0f)
        val useNormalizer = prefs.getBoolean("use_normalizer", true)
        val benchEnabled = prefs.getBoolean("bench_enabled", true) && isAppForeground

        val fxMix = prefs.getFloat("fx_mix", 0.45f)
        val fxSlap = prefs.getFloat("fx_slap", 0.50f)
        val fxMetallic = prefs.getFloat("fx_metallic", 0.55f)
        val fxDecay = prefs.getFloat("fx_decay", 0.35f)
        val fxAir = prefs.getFloat("fx_air", 0.80f)

        val finalSpeed = ((request.speechRate / 100.0f) * speedScale).coerceIn(0.5f, 2.5f)
        val finalPitch = ((request.pitch / 100.0f) * pitchScale).coerceIn(0.6f, 1.6f)

        stopRequested = false
        val queue = LinkedBlockingQueue<ByteArray>()
        audioQueue = queue
        activeCallback = callback
        captureBuffer = ByteArrayOutputStream()

        // 2 = Stereo (interleaved L/R 16-bit PCM)
        callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 2)
        synthesisLatch = CountDownLatch(1)

        val escapedText = JSONObject.quote(text)
        mainHandler.post {
            applyCoreMode(coreMode)
            webView?.evaluateJavascript(
                "window.synthesize($escapedText, $finalSpeed, $finalPitch, '$model', $benchEnabled, $useNormalizer, '$chunkMode', $fxMix, $fxSlap, $fxMetallic, $fxDecay, $fxAir)",
                null
            )
        }

        try {
            val maxChunkSize = callback.maxBufferSize
            while (!stopRequested) {
                val chunk = queue.poll(50, TimeUnit.MILLISECONDS)
                if (chunk != null) {
                    if (chunk.isEmpty()) break // Sentinel for end of stream
                    var offset = 0
                    while (offset < chunk.size && !stopRequested) {
                        val len = minOf(maxChunkSize, chunk.size - offset)
                        callback.audioAvailable(chunk, offset, len)
                        offset += len
                    }
                } else if (synthesisLatch?.count == 0L && queue.isEmpty()) {
                    break
                }
            }

            if (!stopRequested) {
                callback.done()
                captureBuffer?.toByteArray()?.let { captured ->
                    if (captured.isNotEmpty()) {
                        synchronized(wavLock) {
                            lastStereoPcm = captured
                            lastSampleRate = sampleRate
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Audio streaming error", e)
            callback.error()
        } finally {
            activeCallback = null
            audioQueue = null
            captureBuffer = null
        }
    }

    override fun onStop() {
        stopRequested = true
        audioQueue?.offer(ByteArray(0))
        synthesisLatch?.countDown()
    }

    override fun onDestroy() {
        onStop()
        mainHandler.post {
            webView?.destroy()
            webView = null
        }
        super.onDestroy()
    }

    inner class Bridge {
        @JavascriptInterface
        fun onReady(rate: Int) {
            sampleRate = if (rate > 0) rate else 24000
            readyLatch.countDown()
            updateStatus(status = "Status: Engine Ready (${sampleRate}Hz Stereo)")
        }

        @JavascriptInterface
        fun onAudioChunk(base64Pcm: String) {
            if (stopRequested) return
            try {
                val pcmBytes = Base64.decode(base64Pcm, Base64.DEFAULT)
                captureBuffer?.write(pcmBytes)
                audioQueue?.offer(pcmBytes)
            } catch (e: Exception) {
                Log.e(TAG, "Base64 decode error", e)
            }
        }

        @JavascriptInterface
        fun onDone() {
            audioQueue?.offer(ByteArray(0))
            synthesisLatch?.countDown()
        }

        @JavascriptInterface
        fun onBenchmark(
            synthX: String,
            e2eX: String,
            fxMs: Int,
            firstMs: Int,
            audioSec: String
        ) {
            val summary = "Synth: ${synthX}x | E2E: ${e2eX}x (FX+Bridge: ${fxMs}ms | 1st: ${firstMs}ms | Audio: ${audioSec}s)"
            updateStatus(bench = summary)
        }

        @JavascriptInterface
        fun onError(msg: String) {
            Log.e(TAG, msg)
            updateStatus(status = "Status: $msg")
            audioQueue?.offer(ByteArray(0))
            synthesisLatch?.countDown()
        }
    }
}
