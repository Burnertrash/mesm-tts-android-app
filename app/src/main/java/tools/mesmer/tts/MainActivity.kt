package tools.mesmer.tts

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private var testTts: TextToSpeech? = null
    private lateinit var statusText: TextView
    private val handler = Handler(Looper.getMainLooper())

    private val statusUpdater = object : Runnable {
        override fun run() {
            statusText.text = "Engine Status:\n${MesmTtsService.lastStatus}"
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("mesm_prefs", MODE_PRIVATE)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }

        val title = TextView(this).apply {
            text = "Select Heart Model:"
            textSize = 18f
        }

        val radioGroup = RadioGroup(this).apply {
            val rbV3 = RadioButton(this@MainActivity).apply {
                text = "Heart v3 (Default, ~1,000x speed)"
                id = 1
            }
            val rbV4 = RadioButton(this@MainActivity).apply {
                text = "Heart v4 (Smallest & Fastest, ~1,326x speed)"
                id = 2
            }
            addView(rbV3)
            addView(rbV4)
            check(if (prefs.getString("model", "v3") == "v4") 2 else 1)

            setOnCheckedChangeListener { _, checkedId ->
                val chosen = if (checkedId == 2) "v4" else "v3"
                prefs.edit().putString("model", chosen).apply()
            }
        }

        val btnTest = Button(this).apply {
            text = "Test Voice Now"
            setOnClickListener {
                testTts?.stop()
                testTts?.shutdown()
                MesmTtsService.lastStatus = "Connecting to MesmTtsService..."
                testTts = TextToSpeech(this@MainActivity, { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        testTts?.language = Locale.US
                        testTts?.speak(
                            "Hello! Heart version three is now running on your Android device.",
                            TextToSpeech.QUEUE_FLUSH,
                            null,
                            "test_utterance"
                        )
                    } else {
                        MesmTtsService.lastStatus = "TTS Init failed with code: $status"
                    }
                }, "tools.mesmer.tts")
            }
        }

        val btnSettings = Button(this).apply {
            text = "Open Android TTS System Settings"
            setOnClickListener {
                startActivity(Intent("com.android.settings.TTS_SETTINGS"))
            }
        }

        statusText = TextView(this).apply {
            text = "Engine Status: Idle"
            setPadding(0, 32, 0, 0)
        }

        layout.addView(title)
        layout.addView(radioGroup)
        layout.addView(btnTest)
        layout.addView(btnSettings)
        layout.addView(statusText)
        setContentView(layout)
    }

    override fun onResume() {
        super.onResume()
        handler.post(statusUpdater)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(statusUpdater)
    }

    override fun onDestroy() {
        testTts?.shutdown()
        super.onDestroy()
    }
}
