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
    private var startYouBtn: Button? = null
    private var autoBtn: Button? = null

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var screenDensity = 420

    @Volatile
    private var isWatchingYou = false
    @Volatile
    private var isAutoPlaying = false
    @Volatile
    private var isLearned = false

    private var lastBitmap: Bitmap? = null
    private var prevBitmap: Bitmap? = null

    private var learnedLeft = -1
    private var learnedRight = -1
    private var learnedY = -1
    private var learnedWidth = -1
    private var stackStepPx = 0

    private var lastTapTime = 0L
    private var lastAutoTapTime = 0L
    private var autoTapCount = 0

    private val mainHandler = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private val autoCooldownMs = 340L
    private val colorDiffThreshold = 95
    private val matchTolerancePx = 28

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
                val notification = buildNotification("BurgerBot - Start You پاشان Auto")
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
                processFrame(image)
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

    private fun detectSpanAtY(bitmap: Bitmap, y: Int): Pair<Int, Int>? {
        val startX = (screenWidth * 0.16f).toInt()
        val endX = (screenWidth * 0.84f).toInt()
        val step = 4

        val bgOffsets = listOf(0.04f, 0.08f, 0.92f, 0.96f)
        var rSum = 0; var gSum = 0; var bSum = 0
        for (pct in bgOffsets) {
            val (r, g, b) = avgColor(bitmap, (screenWidth * pct).toInt(), y)
            rSum += r; gSum += g; bSum += b
        }
        val bgR = rSum / bgOffsets.size
        val bgG = gSum / bgOffsets.size
        val bgB = bSum / bgOffsets.size

        var curStart = -1; var curLen = 0
        var bestStart = -1; var bestEnd = -1; var bestLen = 0

        for (x in startX until endX step step) {
            val (r, g, b) = avgColor(bitmap, x, y)
            val diff = abs(r - bgR) + abs(g - bgG) + abs(b - bgB)
            if (diff > colorDiffThreshold) {
                if (curStart == -1) curStart = x
                curLen++
            } else {
                if (curLen > bestLen) {
                    bestLen = curLen
                    bestStart = curStart
                    bestEnd = x - step
                }
                curStart = -1; curLen = 0
            }
        }
        if (curLen > bestLen) {
            bestLen = curLen
            bestStart = curStart
            bestEnd = endX - step
        }

        if (bestStart == -1 || bestEnd <= bestStart || bestLen < 6) return null
        return Pair(bestStart, bestEnd)
    }

    private fun frameDiffScore(a: Bitmap, b: Bitmap): Int {
        val yStart = (screenHeight * 0.45f).toInt()
        val yEnd = (screenHeight * 0.68f).toInt()
        val xStart = (screenWidth * 0.15f).toInt()
        val xEnd = (screenWidth * 0.85f).toInt()
        var diffSum = 0
        var samples = 0
        for (y in yStart until yEnd step 14) {
            for (x in xStart until xEnd step 24) {
                val pa = a.getPixel(x, y)
                val pb = b.getPixel(x, y)
                diffSum += abs(Color.red(pa) - Color.red(pb)) +
                    abs(Color.green(pa) - Color.green(pb)) +
                    abs(Color.blue(pa) - Color.blue(pb))
                samples++
            }
        }
        return if (samples == 0) 0 else diffSum / samples
    }

    private fun learnFromBitmap(bitmap: Bitmap) {
        val candidateYs = listOf(0.58f, 0.56f, 0.54f, 0.52f, 0.60f)
        for (pct in candidateYs) {
            val y = (screenHeight * pct).toInt().coerceIn(20, screenHeight - 20)
            val span = detectSpanAtY(bitmap, y)
            if (span != null) {
                val (l, r) = span
                val width = r - l
                if (width in (screenWidth * 0.22f).toInt()..(screenWidth * 0.68f).toInt()) {
                    learnedLeft = l
                    learnedRight = r
                    learnedY = y
                    learnedWidth = width
                    stackStepPx = 0
                    isLearned = true
                    isWatchingYou = false
                    mainHandler.post {
                        startYouBtn?.text = "Start You"
                        statusLabel?.text = "فێربوو! Auto بگرە"
                        Toast.makeText(
                            this@BotForegroundService,
                            "لێدانی یەکەم تۆمار کرا. ئێستا Auto دابگرە",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return
                }
            }
        }
    }

    private fun processFrame(image: android.media.Image) {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * screenWidth
        val bitmapWidth = screenWidth + rowPadding / pixelStride

        val bitmap = Bitmap.createBitmap(bitmapWidth, screenHeight, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(buffer)

        // دۆخی فێربوون لە لێدانی دەستیی یەکەمی بەکارهێنەر
        if (isWatchingYou && !isLearned) {
            val prev = prevBitmap
            if (prev != null) {
                val diff = frameDiffScore(prev, bitmap)
                // گۆڕانکاری گەورەی کتوپڕ نیشانەی دابەزینی پارچەی یەکەمە بە دەستی تۆ
                if (diff > 55) {
                    learnFromBitmap(prev)
                }
            }
            prevBitmap?.recycle()
            prevBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false)
            lastBitmap?.recycle()
            lastBitmap = bitmap
            return
        }

        if (!isAutoPlaying || !isLearned) {
            lastBitmap?.recycle()
            lastBitmap = bitmap
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastAutoTapTime < autoCooldownMs) {
            bitmap.recycle()
            return
        }

        // پشکنینی پارچە جوڵاوەکە لە کەمێک سەرتر لە ستاکەکە (بە کەمکردنەوەی پله‌ی بەرزبوونەوە بۆ ئەوەی لە دوای 2 دانە نەوەستێت)
        val scanY = (learnedY - 30 - stackStepPx).coerceIn((screenHeight * 0.42f).toInt(), (screenHeight * 0.64f).toInt())
        val span = detectSpanAtY(bitmap, scanY)
        bitmap.recycle()

        if (span == null) {
            mainHandler.post { statusLabel?.text = "A:$autoTapCount wait" }
            return
        }

        val (mLeft, mRight) = span
        val leftDiff = abs(mLeft - learnedLeft)
        val rightDiff = abs(mRight - learnedRight)

        val service = BotAccessibilityService.instance
        if (service == null) {
            mainHandler.post { statusLabel?.text = "Acc=OFF" }
            return
        }

        if (leftDiff <= matchTolerancePx && rightDiff <= matchTolerancePx) {
            lastAutoTapTime = now
            lastTapTime = now
            autoTapCount++
            stackStepPx = (stackStepPx + 6).coerceAtMost(84)
            val tapX = ((learnedLeft + learnedRight) / 2f)
            val tapY = screenHeight * 0.75f
            mainHandler.post {
                service.tapAt(tapX, tapY)
                statusLabel?.text = "A:$autoTapCount TAP"
            }
        } else {
            mainHandler.post {
                statusLabel?.text = "A:$autoTapCount L:$leftDiff R:$rightDiff"
            }
        }
    }

    private fun showFloatingControls() {
        if (floatingView != null) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 10, 16, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC1E1E2E"))
                cornerRadius = 32f
            }
        }

        startYouBtn = Button(this).apply {
            text = "Start You"
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1565C0"))
            setPadding(14, 4, 14, 4)
            setOnClickListener {
                isAutoPlaying = false
                autoBtn?.text = "Auto"
                autoBtn?.setBackgroundColor(Color.parseColor("#2E7D32"))
                isLearned = false
                stackStepPx = 0
                isWatchingYou = true
                text = "Watching..."
                statusLabel?.text = "١ دانە خۆت = بکە"
            }
        }

        autoBtn = Button(this).apply {
            text = "Auto"
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2E7D32"))
            setPadding(14, 4, 14, 4)
            setOnClickListener {
                if (BotAccessibilityService.instance == null) {
                    Toast.makeText(
                        this@BotForegroundService,
                        "سەرەتا Accessibility چالاک بکە!",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                if (!isLearned) {
                    Toast.makeText(
                        this@BotForegroundService,
                        "سەرەتا Start You و ١ دانە خۆت = بکە",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                isAutoPlaying = !isAutoPlaying
                if (isAutoPlaying) {
                    autoTapCount = 0
                    text = "Stop"
                    setBackgroundColor(Color.parseColor("#C62828"))
                    statusLabel?.text = "Auto ON"
                } else {
                    text = "Auto"
                    setBackgroundColor(Color.parseColor("#2E7D32"))
                    statusLabel?.text = "Paused"
                }
            }
        }

        val closeBtn = Button(this).apply {
            text = "Close"
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#424242"))
            setPadding(14, 4, 14, 4)
            setOnClickListener { stopSelf() }
        }

        statusLabel = TextView(this).apply {
            text = "ئامادە"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(12, 0, 8, 0)
        }

        container.addView(startYouBtn)
        container.addView(autoBtn)
        container.addView(closeBtn)
        container.addView(statusLabel)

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
            private var initialX = 0; private var initialY = 0
            private var initialTouchX = 0f; private var initialTouchY = 0f

            override fun onTouch(v: View?, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x; initialY = params.y
                        initialTouchX = event.rawX; initialTouchY = event.rawY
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
        isAutoPlaying = false
        isWatchingYou = false
        isRunning = false
        prevBitmap?.recycle()
        prevBitmap = null
        lastBitmap?.recycle()
        lastBitmap = null
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        captureThread?.quitSafely()
        floatingView?.let { windowManager?.removeView(it) }
        floatingView = null
        super.onDestroy()
    }
}
