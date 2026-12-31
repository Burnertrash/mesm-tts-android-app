package tools.mesmer.tts

import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.util.Base64
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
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

    private var webView: WebView? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var activeCallback: SynthesisCallback? = null
    @Volatile private var synthesisLatch: CountDownLatch? = null
    @Volatile private var audioQueue: LinkedBlockingQueue<ByteArray>? = null
    @Volatile private var stopRequested: Boolean = false
    private val pageLoadedLatch = CountDownLatch(1)
    private var sampleRate = 24000
    private var appliedCoreMode: String = ""
    private var captureBuffer: ByteArrayOutputStream? = null

    companion object {
        private val END_OF_STREAM = ByteArray(0)
        @Volatile var lastStatus: String = "Service waiting for first request..."
        @Volatile var lastBenchmark: String = "No benchmark run yet"
        @Volatile var isAppForeground: Boolean = false

        private val wavLock = Any()
        @Volatile private var lastStereoPcm: ByteArray? = null
        @Volatile private var lastSampleRate: Int = 24000

        fun saveLastWavToDownloads(context: Context): Result<String> {
            val pcmData: ByteArray
            val rate: Int
            synchronized(wavLock) {
                pcmData = lastStereoPcm ?: return Result.failure(
                    IllegalStateException("No audio cached yet. Press Speak first.")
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
                putInt(16)
                putShort(1) // PCM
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

    private fun applyCoreMode(mode: String) {
        if (mode == appliedCoreMode) return
        appliedCoreMode = mode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val policy = if (mode == "little") {
                WebView.RENDERER_PRIORITY_WAIVED
            } else {
                WebView.RENDERER_PRIORITY_IMPORTANT
            }
            webView?.setRendererPriorityPolicy(policy, false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        lastStatus = "Starting offline WebView..."
        val prefs = getSharedPreferences("mesm_prefs", MODE_PRIVATE)
        val defaultModel = prefs.getString("model", "v3") ?: "v3"
        val prewarm = prefs.getBoolean("prewarm", true)
        val coreMode = prefs.getString("core_mode", "big") ?: "big"

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        mainHandler.post {
            webView = WebView(applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true

                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                        if (cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            lastStatus = "JS Error: ${cm.message()} (line ${cm.lineNumber()})"
                        }
                        return true
                    }
                }

                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? {
                        val url = request.url
                        val resp = assetLoader.shouldInterceptRequest(url)
                        if (resp == null) {
                            lastStatus = "Blocked/Missing URL: $url"
                            return null
                        }
                        val path = url.path ?: ""
                        val mime = when {
                            path.endsWith(".mjs") || path.endsWith(".js") -> "text/javascript"
                            path.endsWith(".wasm") -> "application/wasm"
                            path.endsWith(".json") -> "application/json"
                            else -> resp.mimeType ?: "application/octet-stream"
                        }
                        resp.mimeType = mime
                        resp.responseHeaders = (resp.responseHeaders ?: emptyMap()) + mapOf(
                            "Access-Control-Allow-Origin" to "*",
                            "Content-Type" to mime
                        )
                        return resp
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (prewarm) {
                            evaluateJavascript("if (window.initEngine) window.initEngine('$defaultModel')", null)
                        }
                    }
                }
                addJavascriptInterface(BridgeInterface(), "AndroidBridge")
                loadUrl("https://" + "appassets.androidplatform.net" + "/assets/tts_bridge.html")
            }
            applyCoreMode(coreMode)
        }
    }

    override fun onDestroy() {
        mainHandler.post { webView?.destroy() }
        super.onDestroy()
    }

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        return if (lang.equals("eng", ignoreCase = true) || lang.equals("en", ignoreCase = true)) {
            TextToSpeech.LANG_COUNTRY_AVAILABLE
        } else {
            TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

    override fun onGetLanguage(): Array<String> = arrayOf("eng", "USA", "")

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int {
        return onIsLanguageAvailable(lang, country, variant)
    }

    override fun onStop() {
        stopRequested = true
        mainHandler.post {
            webView?.evaluateJavascript("if (window.cancelSynthesis) window.cancelSynthesis()", null)
        }
        audioQueue?.clear()
        audioQueue?.offer(END_OF_STREAM)
        activeCallback = null
        synthesisLatch?.countDown()
    }

    override fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {
        if (request == null || callback == null) return
        val text = request.charSequenceText?.toString()?.trim() ?: ""
        if (text.isEmpty()) {
            callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 2)
            callback.done()
            return
        }

        if (!pageLoadedLatch.await(15, TimeUnit.SECONDS)) {
            lastStatus = "Timeout: tts_bridge.html did not finish loading"
            callback.error()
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
        callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 2) // 2 = STEREO
        synthesisLatch = CountDownLatch(1)

        val escapedText = JSONObject.quote(text)
        mainHandler.post {
            applyCoreMode(coreMode)
            webView?.evaluateJavascript(
                "window.synthesize($escapedText, $finalSpeed, $finalPitch, '$model', $benchEnabled, $useNormalizer, '$chunkMode', $fxMix, $fxSlap, $fxMetallic, $fxDecay, $fxAir)",
                null
            )
        }

        while (!stopRequested) {
            val chunk = queue.poll(90, TimeUnit.SECONDS) ?: break
            if (chunk === END_OF_STREAM) break
            var offset = 0
            val maxBytes = callback.maxBufferSize.coerceAtLeast(4096)
            while (offset < chunk.size && !stopRequested) {
                val count = minOf(maxBytes, chunk.size - offset)
                callback.audioAvailable(chunk, offset, count)
                offset += count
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
        activeCallback = null
        audioQueue = null
        captureBuffer = null
    }

    inner class BridgeInterface {
        @JavascriptInterface
        fun onPageLoaded() {
            lastStatus = "Bridge loaded, initializing model..."
            pageLoadedLatch.countDown()
        }

        @JavascriptInterface
        fun onReady(rate: Int, loadMs: Int) {
            sampleRate = rate
            lastStatus = "Ready (${rate}Hz Stereo, prewarmed in ${loadMs}ms)"
        }

        @JavascriptInterface
        fun onLog(msg: String) {
            lastStatus = msg
        }

        @JavascriptInterface
        fun onAudioChunk(base64Pcm: String) {
            if (stopRequested) return
            val bytes = Base64.decode(base64Pcm, Base64.DEFAULT)
            captureBuffer?.write(bytes)
            audioQueue?.offer(bytes)
        }

        @JavascriptInterface
        fun onBenchmark(
            synthX: String,
            e2eX: String,
            fxMs: Int,
            firstAudioMs: Int,
            audioSec: String
        ) {
            lastBenchmark = "Synth: ${synthX}x | E2E: ${e2eX}x (FX+Bridge: ${fxMs}ms | 1st: ${firstAudioMs}ms | Audio: ${audioSec}s)"
        }

        @JavascriptInterface
        fun onDone() {
            lastStatus = "Generated (playing audio...)"
            audioQueue?.offer(END_OF_STREAM)
            synthesisLatch?.countDown()
        }

        @JavascriptInterface
        fun onError(err: String) {
            lastStatus = "Error: $err"
            stopRequested = true
            audioQueue?.offer(END_OF_STREAM)
            activeCallback?.error()
            synthesisLatch?.countDown()
        }
    }
}
