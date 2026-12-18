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
import android.os.HandlerThread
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

    @Volatile
    private var isBotActive = false
    private var lastTapTime = 0L
    private var tapCount = 0
    private var bestMaxDiff = 9999

    private val mainHandler = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    // ڕێکخستنی گونجاوتر بۆ گۆشت و پەنیر لەسەر ستاکەکە
    private val tapCooldownMs = 300L
    private val movingScanYPercent = 0.545f
    private val baseScanYPercent = 0.585f
    private val edgeTolerancePx = 52
    private val colorDiffThreshold = 90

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

        captureThread = HandlerThread("BurgerBotCaptureThread").apply { start() }
        captureHandler = Handler(captureThread!!.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val notification = buildNotification("BurgerBot چالاکە - چاوەڕوانی =")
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
            captureHandler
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
        }, captureHandler)
    }

    private fun avgColor(bitmap: Bitmap, x: Int, y: Int): Triple<Int, Int, Int> {
        val safeX = x.coerceIn(0, bitmap.width - 1)
        val safeY = y.coerceIn(0, bitmap.height - 1)
        val p = bitmap.getPixel(safeX, safeY)
        return Triple(Color.red(p), Color.green(p), Color.blue(p))
    }

    private fun findEdgesAtY(bitmap: Bitmap, y: Int): Pair<Int, Int>? {
        val startX = (screenWidth * 0.14f).toInt()
        val endX = (screenWidth * 0.86f).toInt()
        val step = 4

        val bgOffsets = listOf(0.04f, 0.08f, 0.92f, 0.96f)
        var rSum = 0
        var gSum = 0
        var bSum = 0
        for (pct in bgOffsets) {
            val (r, g, b) = avgColor(bitmap, (screenWidth * pct).toInt(), y)
            rSum += r
            gSum += g
            bSum += b
        }
        val bgR = rSum / bgOffsets.size
        val bgG = gSum / bgOffsets.size
        val bgB = bSum / bgOffsets.size

        var currentStart = -1
        var currentLen = 0
        var bestStart = -1
        var bestEnd = -1
        var bestLen = 0

        for (x in startX until endX step step) {
            val (r, g, b) = avgColor(bitmap, x, y)
            val diff = abs(r - bgR) + abs(g - bgG) + abs(b - bgB)
            if (diff > colorDiffThreshold) {
                if (currentStart == -1) currentStart = x
                currentLen++
            } else {
                if (currentLen > bestLen) {
                    bestLen = currentLen
                    bestStart = currentStart
                    bestEnd = x - step
                }
                currentStart = -1
                currentLen = 0
            }
        }
        if (currentLen > bestLen) {
            bestLen = currentLen
            bestStart = currentStart
            bestEnd = endX - step
        }

        if (bestStart == -1 || bestEnd <= bestStart || bestLen < 6) return null
        val width = bestEnd - bestStart
        if (width < screenWidth * 0.14f || width > screenWidth * 0.78f) return null
        return Pair(bestStart, bestEnd)
    }

    private fun findEdgesBand(bitmap: Bitmap, centerY: Int): Pair<Int, Int>? {
        val offsets = listOf(-18, -9, 0, 9, 18)
        var leftSum = 0
        var rightSum = 0
        var hits = 0
        for (dy in offsets) {
            val edges = findEdgesAtY(bitmap, (centerY + dy).coerceIn(10, bitmap.height - 10))
            if (edges != null) {
                leftSum += edges.first
                rightSum += edges.second
                hits++
            }
        }
        if (hits == 0) return null
        return Pair(leftSum / hits, rightSum / hits)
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

        val movingY = (screenHeight * movingScanYPercent).toInt().coerceIn(10, screenHeight - 10)
        val baseY = (screenHeight * baseScanYPercent).toInt().coerceIn(10, screenHeight - 10)

        val movingEdges = findEdgesBand(bitmap, movingY)
        val baseEdges = findEdgesBand(bitmap, baseY)

        bitmap.recycle()

        if (movingEdges == null || baseEdges == null) {
            mainHandler.post { statusLabel?.text = "T:$tapCount m:$bestMaxDiff noEdge" }
            return
        }

        val (mLeft, mRight) = movingEdges
        val (bLeft, bRight) = baseEdges

        val leftDiff = abs(mLeft - bLeft)
        val rightDiff = abs(mRight - bRight)
        val maxDiff = maxOf(leftDiff, rightDiff)
        if (maxDiff < bestMaxDiff) bestMaxDiff = maxDiff

        val service = BotAccessibilityService.instance
        if (service == null) {
            mainHandler.post { statusLabel?.text = "Acc=OFF" }
            return
        }

        if (leftDiff <= edgeTolerancePx && rightDiff <= edgeTolerancePx) {
            lastTapTime = now
            tapCount++
            val tapX = ((bLeft + bRight) / 2f)
            val tapY = screenHeight * 0.75f
            mainHandler.post {
                service.tapAt(tapX, tapY)
                statusLabel?.text = "T:$tapCount L:$leftDiff R:$rightDiff"
            }
        } else {
            mainHandler.post {
                statusLabel?.text = "T:$tapCount m:$bestMaxDiff L:$leftDiff R:$rightDiff"
            }
        }
    }

    private fun showFloatingControls() {
        if (floatingView != null) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(18, 12, 18, 12)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC1E1E2E"))
                cornerRadius = 32f
            }
        }

        toggleBtn = Button(this).apply {
            text = "START"
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2E7D32"))
            setPadding(14, 4, 14, 4)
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
                    statusLabel?.text = "چاودێری..."
                } else {
                    text = "START"
                    setBackgroundColor(Color.parseColor("#2E7D32"))
                    statusLabel?.text = "وەستاوە"
                }
            }
        }

        val resetBtn = Button(this).apply {
            text = "RST"
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1565C0"))
            setPadding(12, 4, 12, 4)
            setOnClickListener {
                tapCount = 0
                bestMaxDiff = 9999
                statusLabel?.text = "T:0 m:-"
            }
        }

        statusLabel = TextView(this).apply {
            text = "ئامادە"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(14, 0, 14, 0)
        }

        val closeBtn = Button(this).apply {
            text = "✕"
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#424242"))
            setPadding(12, 4, 12, 4)
            setOnClickListener {
                stopSelf()
            }
        }

        container.addView(toggleBtn)
        container.addView(resetBtn)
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
        captureThread?.quitSafely()
        floatingView?.let { windowManager?.removeView(it) }
        floatingView = null
        super.onDestroy()
    }
}
