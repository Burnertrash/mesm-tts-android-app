package tools.mesmer.tts

import android.media.AudioFormat
import android.os.Handler
import android.os.Looper
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.util.Base64
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MesmTtsService : TextToSpeechService() {

    private var webView: WebView? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeCallback: SynthesisCallback? = null
    private var synthesisLatch: CountDownLatch? = null
    private val pageLoadedLatch = CountDownLatch(1)
    private var sampleRate = 24000

    companion object {
        var lastStatus: String = "Service not started yet"
    }

    override fun onCreate() {
        super.onCreate()
        lastStatus = "Starting WebView..."
        mainHandler.post {
            webView = WebView(applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = true
                @Suppress("DEPRECATION")
                settings.allowUniversalAccessFromFileURLs = true
                settings.mediaPlaybackRequiresUserGesture = false

                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                        val msg = "JS [${cm.messageLevel()}]: ${cm.message()}"
                        Log.d("MesmTTS", msg)
                        if (cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            lastStatus = msg
                        }
                        return true
                    }
                }
                webViewClient = WebViewClient()
                addJavascriptInterface(BridgeInterface(), "AndroidBridge")
                loadUrl("file:///android_asset/tts_bridge.html")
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

        // Wait up to 15 seconds for tts_bridge.html & paradee.mjs to load on first boot
        if (!pageLoadedLatch.await(15, TimeUnit.SECONDS)) {
            lastStatus = "Timeout waiting for tts_bridge.html to load"
            callback.error()
            return
        }

        val prefs = getSharedPreferences("mesm_prefs", MODE_PRIVATE)
        val model = prefs.getString("model", "v3") ?: "v3"
        val speed = (request.speechRate / 100.0f).coerceIn(0.5f, 2.5f)

        activeCallback = callback
        callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1)
        synthesisLatch = CountDownLatch(1)

        val escapedText = JSONObject.quote(text)
        mainHandler.post {
            webView?.evaluateJavascript("window.synthesize($escapedText, $speed, '$model')", null)
        }

        synthesisLatch?.await(60, TimeUnit.SECONDS)
        activeCallback = null
    }

    inner class BridgeInterface {
        @JavascriptInterface
        fun onPageLoaded() {
            lastStatus = "Bridge HTML loaded, ready to synthesize"
            pageLoadedLatch.countDown()
        }

        @JavascriptInterface
        fun onReady(rate: Int) {
            sampleRate = rate
        }

        @JavascriptInterface
        fun onLog(msg: String) {
            lastStatus = msg
            Log.d("MesmTTS", msg)
        }

        @JavascriptInterface
        fun onAudioChunk(base64Pcm: String) {
            val cb = activeCallback ?: return
            val bytes = Base64.decode(base64Pcm, Base64.DEFAULT)
            var offset = 0
            val maxBytes = cb.maxBufferSize
            while (offset < bytes.size) {
                val count = minOf(maxBytes, bytes.size - offset)
                cb.audioAvailable(bytes, offset, count)
                offset += count
            }
        }

        @JavascriptInterface
        fun onDone() {
            activeCallback?.done()
            synthesisLatch?.countDown()
        }

        @JavascriptInterface
        fun onError(err: String) {
            lastStatus = "ERROR: $err"
            Log.e("MesmTTS", err)
            activeCallback?.error()
            synthesisLatch?.countDown()
        }
    }
}
