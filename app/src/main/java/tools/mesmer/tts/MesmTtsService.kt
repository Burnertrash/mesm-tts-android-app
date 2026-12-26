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
    private var sampleRate = 24000

    override fun onCreate() {
        super.onCreate()
        mainHandler.post {
            webView = WebView(applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                addJavascriptInterface(BridgeInterface(), "AndroidBridge")
                webViewClient = WebViewClient()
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
        fun onReady(rate: Int) {
            sampleRate = rate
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
            activeCallback?.error()
            synthesisLatch?.countDown()
        }
    }
}
