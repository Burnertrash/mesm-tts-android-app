package tools.mesmer.tts

import android.media.AudioFormat
import android.os.Handler
import android.os.Looper
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MesmTtsService : TextToSpeechService() {

    private var webView: WebView? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var activeCallback: SynthesisCallback? = null
    @Volatile private var synthesisLatch: CountDownLatch? = null
    private val pageLoadedLatch = CountDownLatch(1)
    private var sampleRate = 24000

    companion object {
        @Volatile var lastStatus: String = "Idle"
        @Volatile var lastBenchmark: String = "No benchmark run yet"
        @Volatile var isAppForeground: Boolean = false
    }

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("mesm_prefs", MODE_PRIVATE)
        val defaultModel = prefs.getString("model", "v3") ?: "v3"
        val prewarm = prefs.getBoolean("prewarm", true)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        mainHandler.post {
            webView = WebView(applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? {
                        return assetLoader.shouldInterceptRequest(request.url)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (prewarm) {
                            evaluateJavascript("window.initEngine('$defaultModel')", null)
                        }
                    }
                }
                addJavascriptInterface(BridgeInterface(), "AndroidBridge")
                loadUrl("https://" + "appassets.androidplatform.net" + "/assets/tts_bridge.html")
            }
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
        mainHandler.post {
            webView?.evaluateJavascript("window.cancelSynthesis()", null)
        }
        activeCallback = null
        synthesisLatch?.countDown()
    }

    override fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {
        if (request == null || callback == null) return
        val text = request.charSequenceText?.toString()?.trim() ?: ""
        if (text.isEmpty()) {
            callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1)
            callback.done()
            return
        }

        if (!pageLoadedLatch.await(10, TimeUnit.SECONDS)) {
            callback.error()
            return
        }

        val prefs = getSharedPreferences("mesm_prefs", MODE_PRIVATE)
        val model = prefs.getString("model", "v3") ?: "v3"
        val speedScale = prefs.getFloat("speed_scale", 1.0f)
        val pitchScale = prefs.getFloat("pitch_scale", 1.0f)
        val benchEnabled = prefs.getBoolean("bench_enabled", true) && isAppForeground

        val finalSpeed = ((request.speechRate / 100.0f) * speedScale).coerceIn(0.5f, 2.5f)
        val finalPitch = ((request.pitch / 100.0f) * pitchScale).coerceIn(0.6f, 1.6f)

        activeCallback = callback
        callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1)
        synthesisLatch = CountDownLatch(1)

        val escapedText = JSONObject.quote(text)
        mainHandler.post {
            webView?.evaluateJavascript(
                "window.synthesize($escapedText, $finalSpeed, $finalPitch, '$model', $benchEnabled)",
                null
            )
        }

        synthesisLatch?.await(90, TimeUnit.SECONDS)
        activeCallback = null
    }

    inner class BridgeInterface {
        @JavascriptInterface
        fun onPageLoaded() {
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
            val cb = activeCallback ?: return
            val bytes = Base64.decode(base64Pcm, Base64.DEFAULT)
            var offset = 0
            val maxBytes = cb.maxBufferSize
            while (offset < bytes.size && activeCallback != null) {
                val count = minOf(maxBytes, bytes.size - offset)
                cb.audioAvailable(bytes, offset, count)
                offset += count
            }
        }

        @JavascriptInterface
        fun onBenchmark(realtimeX: String, firstAudioMs: Int, audioSec: String) {
            lastBenchmark = "Speed: ${realtimeX}x realtime | First sound: ${firstAudioMs}ms | Audio: ${audioSec}s"
        }

        @JavascriptInterface
        fun onDone() {
            activeCallback?.done()
            synthesisLatch?.countDown()
        }

        @JavascriptInterface
        fun onError(err: String) {
            lastStatus = "Error: $err"
            activeCallback?.error()
            synthesisLatch?.countDown()
        }
    }
}
