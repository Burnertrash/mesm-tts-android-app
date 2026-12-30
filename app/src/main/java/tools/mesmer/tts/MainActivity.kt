package tools.mesmer.tts

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var tts: TextToSpeech? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var benchmarkView: TextView

    private val statusPoller = object : Runnable {
        override fun run() {
            statusView.text = "Status: ${MesmTtsService.lastStatus}"
            benchmarkView.text = MesmTtsService.lastBenchmark
            uiHandler.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("mesm_prefs", MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(layout)

        val title = TextView(this).apply {
            text = "Mesm Offline TTS (Heart v3 / v4 / v5.9)"
            textSize = 20f
        }
        layout.addView(title)

        statusView = TextView(this).apply {
            text = "Status: ${MesmTtsService.lastStatus}"
            setPadding(0, pad / 2, 0, pad / 4)
        }
        layout.addView(statusView)

        benchmarkView = TextView(this).apply {
            text = MesmTtsService.lastBenchmark
            setPadding(0, 0, 0, pad)
        }
        layout.addView(benchmarkView)

        // --- Model Selector ---
        layout.addView(TextView(this).apply { text = "Voice Model:" })
        val modelGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val rbV59Hq = RadioButton(this).apply { text = "Heart v5.9 HQ (1.1 MB — Best Long Text)"; id = 1003 }
        val rbV59Turbo = RadioButton(this).apply { text = "Heart v5.9 Turbo (661 KB — Fastest)"; id = 1004 }
        val rbV3 = RadioButton(this).apply { text = "Heart v3 (930 KB — Highest Short UTMOS)"; id = 1001 }
        val rbV4 = RadioButton(this).apply { text = "Heart v4 (578 KB — Legacy Fast)"; id = 1002 }

        modelGroup.addView(rbV59Hq)
        modelGroup.addView(rbV59Turbo)
        modelGroup.addView(rbV3)
        modelGroup.addView(rbV4)

        when (prefs.getString("model", "v59_hq") ?: "v59_hq") {
            "v59_turbo" -> rbV59Turbo.isChecked = true
            "v3" -> rbV3.isChecked = true
            "v4" -> rbV4.isChecked = true
            else -> rbV59Hq.isChecked = true
        }

        modelGroup.setOnCheckedChangeListener { _, checkedId ->
            val m = when (checkedId) {
                1004 -> "v59_turbo"
                1001 -> "v3"
                1002 -> "v4"
                else -> "v59_hq"
            }
            prefs.edit().putString("model", m).apply()
        }
        layout.addView(modelGroup)

        // --- CPU Core Scheduling Selector ---
        layout.addView(TextView(this).apply {
            text = "\nCPU Core Priority (1 Relaxed SIMD Thread):"
        })
        val coreGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val rbBig = RadioButton(this).apply {
            text = "Performance (Big Core — Fast Reading)"
            id = 2001
        }
        val rbLittle = RadioButton(this).apply {
            text = "LLM Eco (Little Core Cluster — Saves Big Cores)"
            id = 2002
        }
        coreGroup.addView(rbBig)
        coreGroup.addView(rbLittle)
        if ((prefs.getString("core_mode", "big") ?: "big") == "little") {
            rbLittle.isChecked = true
        } else {
            rbBig.isChecked = true
        }
        coreGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = if (checkedId == 2002) "little" else "big"
            prefs.edit().putString("core_mode", mode).apply()
        }
        layout.addView(coreGroup)

        // --- Speed Slider ---
        var speedScale = prefs.getFloat("speed_scale", 1.0f)
        val speedLabel = TextView(this).apply {
            text = String.format(Locale.US, "\nSpeed Multiplier: %.2fx", speedScale)
        }
        val speedSeek = SeekBar(this).apply {
            max = 150
            progress = ((speedScale - 0.5f) * 100).toInt().coerceIn(0, 150)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    speedScale = 0.5f + (p / 100.0f)
                    speedLabel.text = String.format(Locale.US, "\nSpeed Multiplier: %.2fx", speedScale)
                    prefs.edit().putFloat("speed_scale", speedScale).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        layout.addView(speedLabel)
        layout.addView(speedSeek)

        // --- Pitch Slider ---
        var pitchScale = prefs.getFloat("pitch_scale", 1.0f)
        val pitchLabel = TextView(this).apply {
            text = String.format(Locale.US, "Pitch Multiplier: %.2fx", pitchScale)
        }
        val pitchSeek = SeekBar(this).apply {
            max = 100
            progress = ((pitchScale - 0.6f) * 100).toInt().coerceIn(0, 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    pitchScale = 0.6f + (p / 100.0f)
                    pitchLabel.text = String.format(Locale.US, "Pitch Multiplier: %.2fx", pitchScale)
                    prefs.edit().putFloat("pitch_scale", pitchScale).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        layout.addView(pitchLabel)
        layout.addView(pitchSeek)

        // --- Feature Switches ---
        val normalizeSwitch = Switch(this).apply {
            text = "Use custom text normalizer ($, %, Dr.)"
            isChecked = prefs.getBoolean("use_normalizer", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("use_normalizer", checked).apply()
            }
        }
        layout.addView(normalizeSwitch)

        val prewarmSwitch = Switch(this).apply {
            text = "Prewarm model on service start"
            isChecked = prefs.getBoolean("prewarm", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("prewarm", checked).apply()
            }
        }
        layout.addView(prewarmSwitch)

        val benchSwitch = Switch(this).apply {
            text = "Measure benchmark in foreground"
            isChecked = prefs.getBoolean("bench_enabled", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("bench_enabled", checked).apply()
            }
        }
        layout.addView(benchSwitch)

        // --- Reset to Defaults Button ---
        val btnReset = Button(this).apply {
            text = "Reset to Defaults"
            setOnClickListener {
                rbV59Hq.isChecked = true
                rbBig.isChecked = true
                speedSeek.progress = 50   // 1.00x
                pitchSeek.progress = 40   // 1.00x
                normalizeSwitch.isChecked = true
                prewarmSwitch.isChecked = true
                benchSwitch.isChecked = true
                prefs.edit()
                    .putString("model", "v59_hq")
                    .putString("core_mode", "big")
                    .putFloat("speed_scale", 1.0f)
                    .putFloat("pitch_scale", 1.0f)
                    .putBoolean("use_normalizer", true)
                    .putBoolean("prewarm", true)
                    .putBoolean("bench_enabled", true)
                    .apply()
            }
        }
        layout.addView(btnReset)

        // --- Sample Input & Test Buttons ---
        val sampleText = "Dr. Smith paid \$42.50 for 3 items. That is 100% offline speech synthesis!"
        val inputBox = EditText(this).apply {
            setText(sampleText)
        }
        layout.addView(inputBox)

        val btnSpeak = Button(this).apply {
            text = "Test Speak (1x)"
            setOnClickListener {
                speakTest(inputBox.text.toString())
            }
        }
        layout.addView(btnSpeak)

        val btnSpeak5x = Button(this).apply {
            text = "Benchmark Speak (5x Paragraph)"
            setOnClickListener {
                val base = inputBox.text.toString().trim()
                val longText = List(5) { base }.joinToString(" ")
                speakTest(longText)
            }
        }
        layout.addView(btnSpeak5x)

        val btnStop = Button(this).apply {
            text = "Stop"
            setOnClickListener { tts?.stop() }
        }
        layout.addView(btnStop)

        val btnSysSettings = Button(this).apply {
            text = "Open Android TTS Settings"
            setOnClickListener {
                startActivity(Intent("com.android.settings.TTS_SETTINGS"))
            }
        }
        layout.addView(btnSysSettings)

        setContentView(root)

        tts = TextToSpeech(this, { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
            }
        }, packageName)
    }

    private fun speakTest(text: String) {
        val params = Bundle()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "mesm_test_${System.currentTimeMillis()}")
    }

    override fun onResume() {
        super.onResume()
        MesmTtsService.isAppForeground = true
        uiHandler.post(statusPoller)
    }

    override fun onPause() {
        MesmTtsService.isAppForeground = false
        uiHandler.removeCallbacks(statusPoller)
        super.onPause()
    }

    override fun onDestroy() {
        tts?.shutdown()
        super.onDestroy()
    }
}
