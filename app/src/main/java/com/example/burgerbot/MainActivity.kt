package com.example.burgerbot

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, BotForegroundService::class.java).apply {
                action = BotForegroundService.ACTION_START
                putExtra(BotForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(BotForegroundService.EXTRA_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Toast.makeText(this, "دوگمەی سەر شاشە چالاک کرا ✅", Toast.LENGTH_SHORT).show()
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "ڕێگەپێدانی بینینی شاشە ڕەتکرایەوە!", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 84, 48, 48)
        }

        val title = TextView(this).apply {
            text = "BurgerBot v2.0"
            textSize = 24f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 24)
        }

        statusText = TextView(this).apply {
            text = "ئامادەسازی مۆڵەتەکان..."
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 48)
        }

        val accessibilityBtn = Button(this).apply {
            text = "١. چالاککردنی Accessibility"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val overlayBtn = Button(this).apply {
            text = "٢. ڕێگەپێدانی سەر شاشە (Overlay)"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } else {
                    Toast.makeText(this@MainActivity, "Overlay پێشتر چالاک کراوە ✅", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val startBotBtn = Button(this).apply {
            text = "٣. دەستپێکردنی بۆت + بینینی شاشە"
            setOnClickListener {
                if (BotAccessibilityService.instance == null) {
                    Toast.makeText(this@MainActivity, "سەرەتا هەنگاوی ١ (Accessibility) چالاک بکە!", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "سەرەتا هەنگاوی ٢ (Overlay) چالاک بکە!", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }

        val stopBotBtn = Button(this).apply {
            text = "ڕاگرتنی بۆت"
            setOnClickListener {
                val stopIntent = Intent(this@MainActivity, BotForegroundService::class.java).apply {
                    action = BotForegroundService.ACTION_STOP
                }
                startService(stopIntent)
                Toast.makeText(this@MainActivity, "بۆت ڕاگیرا.", Toast.LENGTH_SHORT).show()
            }
        }

        layout.addView(title)
        layout.addView(statusText)
        layout.addView(accessibilityBtn)
        layout.addView(overlayBtn)
        layout.addView(startBotBtn)
        layout.addView(stopBotBtn)
        setContentView(layout)
    }

    override fun onResume() {
        super.onResume()
        val accOk = BotAccessibilityService.instance != null
        val ovOk = Settings.canDrawOverlays(this)
        statusText.text = buildString {
            append("Accessibility: ")
            append(if (accOk) "✅ چالاکە\\n" else "❌ ناچالاکە\\n")
            append("Overlay (سەر شاشە): ")
            append(if (ovOk) "✅ چالاکە\\n" else "❌ ناچالاکە\\n")
            append("\\nدوای چالاککردنی هەردووکیان، هەنگاوی ٣ دابگرە و بچۆ ناو یارییەکە.")
        }
    }
}
