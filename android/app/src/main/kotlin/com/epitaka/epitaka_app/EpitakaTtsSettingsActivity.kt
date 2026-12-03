package com.epitaka.epitaka_app

import android.content.Context
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AppCompatActivity

class EpitakaTtsSettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("epitaka_gemini_prefs", Context.MODE_PRIVATE)
        
        val sv = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
        }
        
        val title = TextView(this).apply { 
            text = "Gemini 3.8 & Kokoro TTS Settings"
            textSize = 18f
            setPadding(0, 0, 0, 20)
        }
        layout.addView(title)

        // API Keys Input
        val keyInput = EditText(this).apply {
            hint = "Gemini API Keys (comma separated)"
            setText(prefs.getString("api_keys", ""))
        }
        layout.addView(TextView(this).apply { text = "API Keys:" })
        layout.addView(keyInput)

        // Drama Mode Toggle
        val dramaToggle = Switch(this).apply {
            text = "Drama Mode (Multi-Voice)"
            isChecked = prefs.getBoolean("drama_mode", true)
        }
        layout.addView(dramaToggle)

        // Save Button
        val saveBtn = Button(this).apply {
            text = "Save Settings"
            setOnClickListener {
                prefs.edit()
                    .putString("api_keys", keyInput.text.toString())
                    .putBoolean("drama_mode", dramaToggle.isChecked)
                    .apply()
                Toast.makeText(this@EpitakaTtsSettingsActivity, "Settings Saved!", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
        layout.addView(saveBtn)
        
        sv.addView(layout)
        setContentView(sv)
    }
}
