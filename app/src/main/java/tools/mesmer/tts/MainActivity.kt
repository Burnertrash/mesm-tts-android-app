package tools.mesmer.tts

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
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

        val btnSettings = Button(this).apply {
            text = "Open Android TTS System Settings"
            setOnClickListener {
                startActivity(Intent("com.android.settings.TTS_SETTINGS"))
            }
        }

        layout.addView(title)
        layout.addView(radioGroup)
        layout.addView(btnSettings)
        setContentView(layout)
    }
}
