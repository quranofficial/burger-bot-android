package com.example.burgerbot

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

class BotForegroundService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_DATA = "EXTRA_DATA"
        const val CHANNEL_ID = "burger_bot_channel"
        @Volatile
        var isRunning = false
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var windowManager: WindowManager? = null
    private var floatingView: View? = null
    private var statusLabel: TextView? = null
    private var toggleBtn: Button? = null

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var screenDensity = 420

    private var isBotActive = false
    private var lastTapTime = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    // کاتی چاوەڕوانی نێوان دوو لێدان (بە میلی چرکە)
    private val tapCooldownMs = 380L
    // خاڵی جێگیری ناوەڕاستی ستوونەکە (لە شاشەی ستوونیدا)
    private var targetCenterX = 540
    // ڕێژەی بەرزایی شاشە کە پارچەکە تێیدا دەجوڵێت (نزیکەی 52% بۆ 59% لە شاشەی یارییەکە)
    private var scanYPercent = 0.56f
    private val tolerancePx = 22

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi
        targetCenterX = screenWidth / 2
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val notification = buildNotification("BurgerBot چالاکە - ئامادەی یاری")
                startForeground(101, notification)

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_DATA)
                }

                if (resultCode == Activity.RESULT_OK && data != null) {
                    setupMediaProjection(resultCode, data)
                }
                showFloatingControls()
            }
        }
        return START_STICKY
    }

    private fun setupMediaProjection(resultCode: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpm.getMediaProjection(resultCode, data)
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopSelf() }
            }
        }, mainHandler)

        imageReader = ImageReader.newInstance(
            screenWidth,
            screenHeight,
            PixelFormat.RGBA_8888,
            2
        )

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "BurgerBotCapture",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            mainHandler
        )

        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (isBotActive) {
                    analyzeFrame(image)
                }
            } finally {
                image.close()
            }
        }, mainHandler)
    }

    private fun analyzeFrame(image: android.media.Image) {
        val now = System.currentTimeMillis()
        if (now - lastTapTime < tapCooldownMs) return

        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * screenWidth

        val bitmapWidth = screenWidth + rowPadding / pixelStride
        val bitmap = Bitmap.createBitmap(bitmapWidth, screenHeight, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(buffer)

        // ناوچەی پشکنین: هێڵی ئاسۆیی لە نزیک لێواری پارچە جوڵاوەکە
        val yScan = (screenHeight * scanYPercent).toInt().coerceIn(10, screenHeight - 10)
        // خاڵی باکگراوند (دیوارەکەی پشتەوە) بۆ بەراوردکردنی ڕەنگ
        val bgPixel = bitmap.getPixel((screenWidth * 0.08f).toInt(), yScan)
        val bgR = Color.red(bgPixel)
        val bgG = Color.green(bgPixel)
        val bgB = Color.blue(bgPixel)

        var minX = -1
        var maxX = -1

        // گەڕان بەدوای لێواری چەپ و ڕاستی پارچە جوڵاوەکە
        val step = 6
        val startX = (screenWidth * 0.12f).toInt()
        val endX = (screenWidth * 0.88f).toInt()

        for (x in startX until endX step step) {
            val p = bitmap.getPixel(x, yScan)
            val diff = abs(Color.red(p) - bgR) + abs(Color.green(p) - bgG) + abs(Color.blue(p) - bgB)
            // ئەگەر جیاوازی ڕەنگ لە باکگراوند زۆر بوو، واتە پارچەکە لێرەیە
            if (diff > 95) {
                if (minX == -1) minX = x
                maxX = x
            }
        }

        bitmap.recycle()

        if (minX != -1 && maxX - minX > screenWidth * 0.12f) {
            val pieceCenterX = (minX + maxX) / 2
            val distanceToCenter = abs(pieceCenterX - targetCenterX)

            if (distanceToCenter <= tolerancePx) {
                lastTapTime = now
                val tapY = screenHeight * 0.75f
                BotAccessibilityService.instance?.tapAt(targetCenterX.toFloat(), tapY)
                mainHandler.post {
                    statusLabel?.text = "Tap! (Δ=${distanceToCenter}px)"
                }
            }
        }
    }

    private fun showFloatingControls() {
        if (floatingView != null) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(20, 14, 20, 14)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC1E1E2E"))
                cornerRadius = 32f
            }
        }

        toggleBtn = Button(this).apply {
            text = "START"
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2E7D32"))
            setPadding(18, 6, 18, 6)
            setOnClickListener {
                if (BotAccessibilityService.instance == null) {
                    Toast.makeText(
                        this@BotForegroundService,
                        "تکایە سەرەتا Accessibility چالاک بکە!",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                isBotActive = !isBotActive
                if (isBotActive) {
                    text = "STOP"
                    setBackgroundColor(Color.parseColor("#C62828"))
                    statusLabel?.text = "چالاکە..."
                } else {
                    text = "START"
                    setBackgroundColor(Color.parseColor("#2E7D32"))
                    statusLabel?.text = "وەستاوە"
                }
            }
        }

        statusLabel = TextView(this).apply {
            text = "ئامادە"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(16, 0, 16, 0)
        }

        val closeBtn = Button(this).apply {
            text = "✕"
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#424242"))
            setPadding(14, 6, 14, 6)
            setOnClickListener {
                stopSelf()
            }
        }

        container.addView(toggleBtn)
        container.addView(statusLabel)
        container.addView(closeBtn)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 180
        }

        // ڕێگەدان بە جوڵاندنی دوگمەکە لەسەر شاشە
        container.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f

            override fun onTouch(v: View?, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initialX + (event.rawX - initialTouchX).toInt()
                        params.y = initialY + (event.rawY - initialTouchY).toInt()
                        windowManager?.updateViewLayout(container, params)
                        return true
                    }
                }
                return false
            }
        })

        floatingView = container
        windowManager?.addView(floatingView, params)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "BurgerBot Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("BurgerBot")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
    }

    override fun onDestroy() {
        isBotActive = false
        isRunning = false
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        floatingView?.let { windowManager?.removeView(it) }
        floatingView = null
        super.onDestroy()
    }
}
