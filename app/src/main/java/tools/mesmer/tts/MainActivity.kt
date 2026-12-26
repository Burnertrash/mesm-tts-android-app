package tools.mesmer.tts

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var previewTts: TextToSpeech? = null
    private lateinit var statusText: TextView
    private lateinit var benchText: TextView
    private val handler = Handler(Looper.getMainLooper())

    private val uiUpdater = object : Runnable {
        override fun run() {
            statusText.text = "Status: ${MesmTtsService.lastStatus}"
            benchText.text = MesmTtsService.lastBenchmark
            handler.postDelayed(this, 300)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("mesm_prefs", MODE_PRIVATE)

        val scroll = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 40, 48, 48)
        }

        // 1. Model Selector
        layout.addView(TextView(this).apply {
            text = "Voice Model (100% Offline)"
            textSize = 17f
            setPadding(0, 0, 0, 8)
        })

        val radioGroup = RadioGroup(this).apply {
            addView(RadioButton(this@MainActivity).apply {
                text = "Heart v3 (Balanced, ~1,000x desktop speed)"
                id = 1
            })
            addView(RadioButton(this@MainActivity).apply {
                text = "Heart v4 (Smallest & Fastest, ~1,326x speed)"
                id = 2
            })
            check(if (prefs.getString("model", "v3") == "v4") 2 else 1)
            setOnCheckedChangeListener { _, id ->
                prefs.edit().putString("model", if (id == 2) "v4" else "v3").apply()
            }
        }
        layout.addView(radioGroup)

        // 2. Speed Slider (0.5x to 2.0x)
        var speedScale = prefs.getFloat("speed_scale", 1.0f)
        val speedLabel = TextView(this).apply {
            text = "Speed Multiplier: ${String.format("%.2f", speedScale)}x"
            setPadding(0, 24, 0, 4)
        }
        val speedBar = SeekBar(this).apply {
            max = 150 // 0.50 to 2.00
            progress = ((speedScale - 0.5f) * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    speedScale = 0.5f + (p / 100f)
                    speedLabel.text = "Speed Multiplier: ${String.format("%.2f", speedScale)}x"
                    prefs.edit().putFloat("speed_scale", speedScale).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        layout.addView(speedLabel)
        layout.addView(speedBar)

        // 3. Pitch Slider (0.7x to 1.4x)
        var pitchScale = prefs.getFloat("pitch_scale", 1.0f)
        val pitchLabel = TextView(this).apply {
            text = "Pitch Multiplier: ${String.format("%.2f", pitchScale)}x"
            setPadding(0, 16, 0, 4)
        }
        val pitchBar = SeekBar(this).apply {
            max = 70 // 0.70 to 1.40
            progress = ((pitchScale - 0.7f) * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    pitchScale = 0.7f + (p / 100f)
                    pitchLabel.text = "Pitch Multiplier: ${String.format("%.2f", pitchScale)}x"
                    prefs.edit().putFloat("pitch_scale", pitchScale).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        layout.addView(pitchLabel)
        layout.addView(pitchBar)

        layout.addView(Button(this).apply {
            text = "Reset Speed & Pitch"
            setOnClickListener {
                speedBar.progress = 50
                pitchBar.progress = 30
            }
        })

        // 4. Custom Preview Text Box
        val inputBox = EditText(this).apply {
            hint = "Enter custom text to preview..."
            setText("Dr. Smith paid $42.50 for 3 items. That is 100% offline speech synthesis!")
            minLines = 3
        }
        layout.addView(inputBox)

        // 5. Speak / Sample / Stop Row
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(Button(this).apply {
            text = "Preview Text"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { speakText(inputBox.text.toString()) }
        })
        btnRow.addView(Button(this).apply {
            text = "Sample"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                speakText("The quick brown fox jumps over the lazy dog. Sentence splitting streams audio immediately.")
            }
        })
        btnRow.addView(Button(this).apply {
            text = "Stop"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f)
            setOnClickListener { previewTts?.stop() }
        })
        layout.addView(btnRow)

        // 6. Switches: Prewarm & Foreground Benchmark
        layout.addView(Switch(this).apply {
            text = "Prewarm model on service boot"
            isChecked = prefs.getBoolean("prewarm", true)
            setPadding(0, 20, 0, 8)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("prewarm", checked).apply()
            }
        })

        val benchSwitch = Switch(this).apply {
            text = "Show live benchmark (only while app is open)"
            isChecked = prefs.getBoolean("bench_enabled", true)
            setPadding(0, 8, 0, 16)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("bench_enabled", checked).apply()
                benchText.visibility = if (checked) android.view.View.VISIBLE else android.view.View.GONE
            }
        }
        layout.addView(benchSwitch)

        // 7. Readouts & System TTS Shortcut
        benchText = TextView(this).apply {
            text = MesmTtsService.lastBenchmark
            visibility = if (benchSwitch.isChecked) android.view.View.VISIBLE else android.view.View.GONE
            setPadding(0, 8, 0, 8)
        }
        statusText = TextView(this).apply {
            text = "Status: Ready"
            setPadding(0, 4, 0, 24)
        }
        layout.addView(benchText)
        layout.addView(statusText)

        layout.addView(Button(this).apply {
            text = "Open Android System TTS Settings"
            setOnClickListener { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
        })

        scroll.addView(layout)
        setContentView(scroll)

        initPreviewTts()
    }

    private fun initPreviewTts() {
        previewTts = TextToSpeech(this, { status ->
            if (status == TextToSpeech.SUCCESS) {
                previewTts?.language = Locale.US
            }
        }, "tools.mesmer.tts")
    }

    private fun speakText(text: String) {
        if (previewTts == null) initPreviewTts()
        previewTts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "preview_${System.currentTimeMillis()}")
    }

    override fun onResume() {
        super.onResume()
        MesmTtsService.isAppForeground = true
        handler.post(uiUpdater)
    }

    override fun onPause() {
        super.onPause()
        MesmTtsService.isAppForeground = false
        handler.removeCallbacks(uiUpdater)
    }

    override fun onDestroy() {
        previewTts?.shutdown()
        super.onDestroy()
    }
}
