package com.example.myapplication

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var projectionManager: MediaProjectionManager
    private var isRunning = false
    private val REQUEST_CODE = 100

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 80, 48, 48)
        }

        val ipInput = EditText(this).apply {
            hint = "ESP8266 IP (e.g. 192.168.1.42)"
            setText(AmbientService.ESP_IP)
        }

        val brightnessBar = SeekBar(this).apply { max = 255; progress = 200 }
        val brightnessLabel = TextView(this).apply { text = "Brightness: 200" }

        brightnessBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, user: Boolean) {
                brightnessLabel.text = "Brightness: $p"
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        val toggleBtn = Button(this).apply { text = "Start Ambient Light" }
        val statusText = TextView(this).apply { text = "Stopped" }

        toggleBtn.setOnClickListener {
            if (!isRunning) {
                AmbientService.ESP_IP = ipInput.text.toString().trim()
                projectionManager =
                    getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                @Suppress("DEPRECATION")
                startActivityForResult(projectionManager.createScreenCaptureIntent(), REQUEST_CODE)
            } else {
                stopService(Intent(this@MainActivity, AmbientService::class.java))
                isRunning = false
                toggleBtn.text = "Start Ambient Light"
                statusText.text = "Stopped"
            }
        }

        layout.addView(TextView(this).apply { text = "ESP8266 IP Address" })
        layout.addView(ipInput)
        layout.addView(brightnessLabel)
        layout.addView(brightnessBar)
        layout.addView(toggleBtn)
        layout.addView(statusText)
        setContentView(layout)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE && resultCode == Activity.RESULT_OK && data != null) {
            val intent = Intent(this, AmbientService::class.java).apply {
                putExtra(AmbientService.EXTRA_RESULT_CODE, resultCode)
                putExtra(AmbientService.EXTRA_DATA, data)
            }
            startForegroundService(intent)
            isRunning = true
            // update UI
            findViewById<Button>(android.R.id.button1)?.text = "Stop Ambient Light"
        }
    }
}
