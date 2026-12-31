package tools.mesmer.tts

import android.media.AudioFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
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

    companion object {
        private val END_OF_STREAM = ByteArray(0)
        @Volatile var lastStatus: String = "Service waiting for first request..."
        @Volatile var lastBenchmark: String = "No benchmark run yet"
        @Volatile var isAppForeground: Boolean = false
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
         // In onSynthesizeText() when text.isEmpty():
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

        val fxMix = prefs.getFloat("fx_mix", 0.35f)
        val fxRoom = prefs.getFloat("fx_room", 0.25f)
        val fxDecay = prefs.getFloat("fx_decay", 0.35f)
        val fxTone = prefs.getFloat("fx_tone", 0.75f)

        val finalSpeed = ((request.speechRate / 100.0f) * speedScale).coerceIn(0.5f, 2.5f)
        val finalPitch = ((request.pitch / 100.0f) * pitchScale).coerceIn(0.6f, 1.6f)

        stopRequested = false
        val queue = LinkedBlockingQueue<ByteArray>()
        audioQueue = queue
        activeCallback = callback
        callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 2) // 2 = STEREO
        synthesisLatch = CountDownLatch(1)

        val escapedText = JSONObject.quote(text)
        mainHandler.post {
            applyCoreMode(coreMode)
            webView?.evaluateJavascript(
                "window.synthesize($escapedText, $finalSpeed, $finalPitch, '$model', $benchEnabled, $useNormalizer, '$chunkMode', $fxMix, $fxRoom, $fxDecay, $fxTone)",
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
        }
        activeCallback = null
        audioQueue = null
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
            lastStatus = "Ready (${rate}Hz, prewarmed in ${loadMs}ms)"
        }

        @JavascriptInterface
        fun onLog(msg: String) {
            lastStatus = msg
        }

        @JavascriptInterface
        fun onAudioChunk(base64Pcm: String) {
            if (stopRequested) return
            val bytes = Base64.decode(base64Pcm, Base64.DEFAULT)
            audioQueue?.offer(bytes)
        }

        @JavascriptInterface
        fun onBenchmark(realtimeX: String, firstAudioMs: Int, workMs: Int, audioSec: String) {
            val workSec = String.format(Locale.US, "%.2f", workMs / 1000.0)
            lastBenchmark = "Speed: ${realtimeX}x realtime | First sound: ${firstAudioMs}ms | Work time: ${workSec}s (${workMs}ms) | Audio: ${audioSec}s"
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
