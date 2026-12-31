package tools.mesmer.tts

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var tts: TextToSpeech? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var benchmarkView: TextView

    private val modelKeys = listOf("v3", "v4", "v2g_v3", "v59_hq", "v59_turbo")
    private val modelLabels = listOf(
        "Heart v3 (Default • 930 KB)",
        "Heart v4 (Fast v3 • 578 KB)",
        "Heart v2g+ (Max Quality • 1.9 MB)",
        "Heart v5.9 HQ (Long Text • 1.1 MB)",
        "Heart v5.9 Turbo (Fastest • 661 KB)"
    )

    private val chunkKeys = listOf("adaptive", "single", "sentence")
    private val chunkLabels = listOf(
        "Adaptive (Fast 1st + Batch)",
        "Single Pass (No Split)",
        "Sentence-by-Sentence"
    )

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
        val pad = (12 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        // --- PINNED TOP BAR: Status, Benchmark, Input & Action Buttons ---
        statusView = TextView(this).apply {
            text = "Status: ${MesmTtsService.lastStatus}"
            textSize = 13f
        }
        root.addView(statusView)

        benchmarkView = TextView(this).apply {
            text = MesmTtsService.lastBenchmark
            textSize = 13f
            setPadding(0, 2, 0, pad / 2)
        }
        root.addView(benchmarkView)

        val sampleText = "Believe it or not, there's not really any voice effects on it. It's just reverb."
        val inputBox = EditText(this).apply {
            setText(sampleText)
            maxLines = 3
            textSize = 14f
        }
        root.addView(inputBox)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, pad / 2)
        }
        val btnSpeak = Button(this).apply {
            text = "Speak (1x)"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { speakTest(inputBox.text.toString()) }
        }
        val btnSpeak5x = Button(this).apply {
            text = "Bench (5x)"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val base = inputBox.text.toString().trim()
                speakTest(List(5) { base }.joinToString(" "))
            }
        }
        val btnStop = Button(this).apply {
            text = "Stop"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f)
            setOnClickListener { tts?.stop() }
        }
        val btnSaveWav = Button(this).apply {
            text = "Save WAV"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                MesmTtsService.saveLastWavToDownloads(this@MainActivity)
                    .onSuccess { path ->
                        Toast.makeText(this@MainActivity, "Saved: $path", Toast.LENGTH_LONG).show()
                    }
                    .onFailure { err ->
                        Toast.makeText(this@MainActivity, err.message ?: "Save failed", Toast.LENGTH_SHORT).show()
                    }
            }
        }
        btnRow.addView(btnSpeak)
        btnRow.addView(btnSpeak5x)
        btnRow.addView(btnStop)
        btnRow.addView(btnSaveWav)
        root.addView(btnRow)

        // --- SCROLLABLE SETTINGS BELOW ---
        val scroll = ScrollView(this)
        val settingsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(settingsLayout)
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // 1. Model Dropdown
        settingsLayout.addView(TextView(this).apply { text = "Voice Model:" })
        val modelSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, modelLabels)
            val savedModel = prefs.getString("model", "v3") ?: "v3"
            setSelection(modelKeys.indexOf(savedModel).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    prefs.edit().putString("model", modelKeys[pos]).apply()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        settingsLayout.addView(modelSpinner)

        // 2. Chunking Dropdown
        settingsLayout.addView(TextView(this).apply {
            text = "Chunking Strategy:"
            setPadding(0, pad / 2, 0, 0)
        })
        val chunkSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, chunkLabels)
            val savedChunk = prefs.getString("chunk_mode", "adaptive") ?: "adaptive"
            setSelection(chunkKeys.indexOf(savedChunk).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    prefs.edit().putString("chunk_mode", chunkKeys[pos]).apply()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        settingsLayout.addView(chunkSpinner)

        // 3. CPU Core Scheduling (Side-by-side)
        settingsLayout.addView(TextView(this).apply {
            text = "CPU Core Priority:"
            setPadding(0, pad / 2, 0, 0)
        })
        val coreGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbBig = RadioButton(this).apply {
            text = "Big Core (Fast)"
            id = 2001
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val rbLittle = RadioButton(this).apply {
            text = "Little Core (Eco)"
            id = 2002
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        coreGroup.addView(rbBig)
        coreGroup.addView(rbLittle)
        if ((prefs.getString("core_mode", "big") ?: "big") == "little") rbLittle.isChecked = true else rbBig.isChecked = true
        coreGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.edit().putString("core_mode", if (checkedId == 2002) "little" else "big").apply()
        }
        settingsLayout.addView(coreGroup)

        // 4. Speed & Pitch Sliders
        var speedScale = prefs.getFloat("speed_scale", 1.0f)
        val speedLabel = TextView(this).apply {
            text = String.format(Locale.US, "Speed Multiplier: %.2fx", speedScale)
            setPadding(0, pad / 2, 0, 0)
        }
        val speedSeek = SeekBar(this).apply {
            max = 150
            progress = ((speedScale - 0.5f) * 100).toInt().coerceIn(0, 150)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    speedScale = 0.5f + (p / 100.0f)
                    speedLabel.text = String.format(Locale.US, "Speed Multiplier: %.2fx", speedScale)
                    prefs.edit().putFloat("speed_scale", speedScale).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        settingsLayout.addView(speedLabel)
        settingsLayout.addView(speedSeek)

        var pitchScale = prefs.getFloat("pitch_scale", 1.0f)
        val pitchLabel = TextView(this).apply {
            text = String.format(Locale.US, "Pitch Multiplier: %.2fx", pitchScale)
            setPadding(0, pad / 3, 0, 0)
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
        settingsLayout.addView(pitchLabel)
        settingsLayout.addView(pitchSeek)

        // --- Hybrid Stereo Voice FX Controls (5 Sliders) ---
        fun addFxSlider(title: String, prefKey: String, defaultVal: Float): Pair<SeekBar, TextView> {
            var current = prefs.getFloat(prefKey, defaultVal)
            val label = TextView(this).apply {
                text = String.format(Locale.US, "%s: %d%%", title, (current * 100).toInt())
                setPadding(0, pad / 3, 0, 0)
            }
            val seek = SeekBar(this).apply {
                max = 100
                progress = (current * 100).toInt().coerceIn(0, 100)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        current = p / 100.0f
                        label.text = String.format(Locale.US, "%s: %d%%", title, p)
                        prefs.edit().putFloat(prefKey, current).apply()
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            settingsLayout.addView(label)
            settingsLayout.addView(seek)
            return Pair(seek, label)
        }

        val (mixSeek, _) = addFxSlider("Stereo FX Mix (0% = Dry)", "fx_mix", 0.45f)
        val (slapSeek, _) = addFxSlider("Double Voice (Stereo Slapback)", "fx_slap", 0.50f)
        val (metallicSeek, _) = addFxSlider("Metallic Sheen (Resonator)", "fx_metallic", 0.55f)
        val (decaySeek, _) = addFxSlider("Decay Tail Length", "fx_decay", 0.35f)
        val (airSeek, _) = addFxSlider("High-Freq Air (Shimmer)", "fx_air", 0.80f)

        // 5. Switches
        val normalizeSwitch = Switch(this).apply {
            text = "Custom text normalizer ($, %, Dr.)"
            isChecked = prefs.getBoolean("use_normalizer", true)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("use_normalizer", checked).apply() }
        }
        settingsLayout.addView(normalizeSwitch)

        val prewarmSwitch = Switch(this).apply {
            text = "Prewarm model on service start"
            isChecked = prefs.getBoolean("prewarm", true)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("prewarm", checked).apply() }
        }
        settingsLayout.addView(prewarmSwitch)

        val benchSwitch = Switch(this).apply {
            text = "Measure benchmark in foreground"
            isChecked = prefs.getBoolean("bench_enabled", true)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("bench_enabled", checked).apply() }
        }
        settingsLayout.addView(benchSwitch)

        // 6. Bottom Utility Row (MOTHERv3 FX + Reset + TTS Settings side-by-side)
        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, pad / 2, 0, 0)
        }

        val btnMotherPreset = Button(this).apply {
            text = "MOTHERv3 FX"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                mixSeek.progress = 48
                slapSeek.progress = 52
                metallicSeek.progress = 58
                decaySeek.progress = 38
                airSeek.progress = 85
                prefs.edit()
                    .putFloat("fx_mix", 0.48f)
                    .putFloat("fx_slap", 0.52f)
                    .putFloat("fx_metallic", 0.58f)
                    .putFloat("fx_decay", 0.38f)
                    .putFloat("fx_air", 0.85f)
                    .apply()
            }
        }

        val btnReset = Button(this).apply {
            text = "Reset Defaults"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                modelSpinner.setSelection(0) // v3
                chunkSpinner.setSelection(0) // adaptive
                rbBig.isChecked = true
                speedSeek.progress = 50
                pitchSeek.progress = 40
                normalizeSwitch.isChecked = true
                prewarmSwitch.isChecked = true
                benchSwitch.isChecked = true
                mixSeek.progress = 0
                slapSeek.progress = 50
                metallicSeek.progress = 55
                decaySeek.progress = 35
                airSeek.progress = 80
                prefs.edit()
                    .putString("model", "v3")
                    .putString("chunk_mode", "adaptive")
                    .putString("core_mode", "big")
                    .putFloat("speed_scale", 1.0f)
                    .putFloat("pitch_scale", 1.0f)
                    .putBoolean("use_normalizer", true)
                    .putBoolean("prewarm", true)
                    .putBoolean("bench_enabled", true)
                    .putFloat("fx_mix", 0.0f)
                    .putFloat("fx_slap", 0.50f)
                    .putFloat("fx_metallic", 0.55f)
                    .putFloat("fx_decay", 0.35f)
                    .putFloat("fx_air", 0.80f)
                    .apply()
            }
        }

        val btnSysSettings = Button(this).apply {
            text = "TTS Settings"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
        }

        utilRow.addView(btnMotherPreset)
        utilRow.addView(btnReset)
        utilRow.addView(btnSysSettings)
        settingsLayout.addView(utilRow)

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
