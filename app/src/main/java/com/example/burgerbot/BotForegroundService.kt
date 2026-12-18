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

    private data class Span(val left: Int, val right: Int, val y: Int) {
        val width: Int get() = right - left
        val centerX: Int get() = (left + right) / 2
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

    private var prevWatchBitmap: Bitmap? = null
    private var watchArmedAtMs = 0L
    private var pendingLearnBitmap: Bitmap? = null
    private var pendingLearnAtMs = 0L

    private var learnedSpan: Span? = null
    private var currentStackY: Int = -1
    private var avgLayerHeightPx: Int = 28

    private var lastAutoTapTime = 0L
    private var autoTapCount = 0
    private var lastPrevCenterDiff = 9999
    private var consecutiveHits = 0

    private val mainHandler = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private val autoCooldownMs = 260L
    private val colorDiffThreshold = 98
    private val centerTolerancePx = 14
    private val edgeTolerancePx = 24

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

    private fun detectSpanAtY(bitmap: Bitmap, y: Int): Span? {
        val safeY = y.coerceIn(12, bitmap.height - 12)
        val startX = (screenWidth * 0.14f).toInt()
        val endX = (screenWidth * 0.86f).toInt()
        val step = 3

        val bgOffsets = listOf(0.04f, 0.08f, 0.92f, 0.96f)
        var rSum = 0; var gSum = 0; var bSum = 0
        for (pct in bgOffsets) {
            val (r, g, b) = avgColor(bitmap, (screenWidth * pct).toInt(), safeY)
            rSum += r; gSum += g; bSum += b
        }
        val bgR = rSum / bgOffsets.size
        val bgG = gSum / bgOffsets.size
        val bgB = bSum / bgOffsets.size

        var curStart = -1; var curLen = 0
        var bestStart = -1; var bestEnd = -1; var bestLen = 0

        for (x in startX until endX step step) {
            val (r, g, b) = avgColor(bitmap, x, safeY)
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

        if (bestStart == -1 || bestEnd <= bestStart || bestLen < 8) return null
        val span = Span(bestStart, bestEnd, safeY)
        val minW = (screenWidth * 0.18f).toInt()
        val maxW = (screenWidth * 0.72f).toInt()
        if (span.width !in minW..maxW) return null
        return span
    }

    private fun findStackTopSpan(bitmap: Bitmap, anchorY: Int): Span? {
        val startY = (anchorY + 20).coerceIn((screenHeight * 0.45f).toInt(), (screenHeight * 0.65f).toInt())
        val endY = (anchorY - 140).coerceIn((screenHeight * 0.28f).toInt(), startY)
        var topSpan: Span? = null
        var y = startY
        while (y >= endY) {
            val span = detectSpanAtY(bitmap, y)
            if (span != null) {
                topSpan = span
            } else if (topSpan != null) {
                break
            }
            y -= 4
        }
        return topSpan
    }

    private fun findMovingSpanAbove(bitmap: Bitmap, stackTopY: Int): Span? {
        val offsets = listOf(-32, -24, -42, -18, -54)
        for (dy in offsets) {
            val y = (stackTopY + dy).coerceIn((screenHeight * 0.25f).toInt(), (screenHeight * 0.60f).toInt())
            val span = detectSpanAtY(bitmap, y)
            if (span != null) return span
        }
        return null
    }

    private fun frameDiffScore(a: Bitmap, b: Bitmap): Int {
        val yStart = (screenHeight * 0.44f).toInt()
        val yEnd = (screenHeight * 0.66f).toInt()
        val xStart = (screenWidth * 0.18f).toInt()
        val xEnd = (screenWidth * 0.82f).toInt()
        var diffSum = 0
        var samples = 0
        for (y in yStart until yEnd step 16) {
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

    private fun imageToBitmap(image: android.media.Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * screenWidth
        val bitmapWidth = screenWidth + rowPadding / pixelStride
        val raw = Bitmap.createBitmap(bitmapWidth, screenHeight, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(buffer)
        if (bitmapWidth == screenWidth) return raw
        val cropped = Bitmap.createBitmap(raw, 0, 0, screenWidth, screenHeight)
        raw.recycle()
        return cropped
    }

    private fun processFrame(image: android.media.Image) {
        val bitmap = imageToBitmap(image)
        try {
            val now = System.currentTimeMillis()

            if (isWatchingYou && !isLearned) {
                if (now - watchArmedAtMs < 650L) {
                    prevWatchBitmap?.recycle()
                    prevWatchBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    return
                }

                val prev = prevWatchBitmap
                if (prev != null) {
                    val diff = frameDiffScore(prev, bitmap)
                    if (diff > 72 && pendingLearnBitmap == null) {
                        pendingLearnBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                        pendingLearnAtMs = now
                    }
                }

                val pending = pendingLearnBitmap
                if (pending != null && now - pendingLearnAtMs >= 220L) {
                    val anchorY = (screenHeight * 0.58f).toInt()
                    val stackSpan = findStackTopSpan(pending, anchorY)
                    pending.recycle()
                    pendingLearnBitmap = null

                    if (stackSpan != null) {
                        learnedSpan = stackSpan
                        currentStackY = stackSpan.y
                        isLearned = true
                        isWatchingYou = false
                        consecutiveHits = 0
                        lastPrevCenterDiff = 9999
                        prevWatchBitmap?.recycle()
                        prevWatchBitmap = null
                        mainHandler.post {
                            startYouBtn?.text = "Start You"
                            statusLabel?.text = "فێربوو! Auto بگرە"
                            Toast.makeText(
                                this@BotForegroundService,
                                "لێدانی یەکەم تۆمار کرا، Auto دابگرە",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        return
                    }
                }

                prevWatchBitmap?.recycle()
                prevWatchBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                return
            }

            if (!isAutoPlaying || !isLearned) return
            if (now - lastAutoTapTime < autoCooldownMs) return

            val service = BotAccessibilityService.instance
            if (service == null) {
                mainHandler.post { statusLabel?.text = "Acc=OFF" }
                return
            }

            val anchorY = if (currentStackY > 0) currentStackY else (screenHeight * 0.58f).toInt()
            val detectedStack = findStackTopSpan(bitmap, anchorY)
            val stackSpan = if (detectedStack != null && detectedStack.y in (anchorY - 56)..(anchorY + 12)) {
                if (detectedStack.y < currentStackY) {
                    val deltaH = (currentStackY - detectedStack.y).coerceIn(12, 52)
                    avgLayerHeightPx = (avgLayerHeightPx * 2 + deltaH) / 3
                }
                currentStackY = detectedStack.y
                learnedSpan = detectedStack
                detectedStack
            } else {
                learnedSpan ?: return
            }

            val movingSpan = findMovingSpanAbove(bitmap, stackSpan.y)
            if (movingSpan == null) {
                consecutiveHits = 0
                mainHandler.post { statusLabel?.text = "A:$autoTapCount wait" }
                return
            }

            val centerDiff = abs(movingSpan.centerX - stackSpan.centerX)
            val leftDiff = abs(movingSpan.left - stackSpan.left)
            val rightDiff = abs(movingSpan.right - stackSpan.right)

            val isAligned = centerDiff <= centerTolerancePx &&
                leftDiff <= edgeTolerancePx &&
                rightDiff <= edgeTolerancePx

            val approachingZero = centerDiff <= lastPrevCenterDiff || centerDiff <= 6
            lastPrevCenterDiff = centerDiff

            if (isAligned && approachingZero) {
                consecutiveHits++
                if (consecutiveHits >= 1) {
                    consecutiveHits = 0
                    lastAutoTapTime = now
                    autoTapCount++
                    val tapX = stackSpan.centerX.toFloat()
                    val tapY = screenHeight * 0.78f
                    mainHandler.post {
                        service.tapAt(tapX, tapY)
                        statusLabel?.text = "A:$autoTapCount L:$leftDiff R:$rightDiff"
                    }
                }
            } else {
                consecutiveHits = 0
                mainHandler.post {
                    statusLabel?.text = "A:$autoTapCount c:$centerDiff"
                }
            }
        } finally {
            bitmap.recycle()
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
                learnedSpan = null
                currentStackY = -1
                consecutiveHits = 0
                lastPrevCenterDiff = 9999
                pendingLearnBitmap?.recycle()
                pendingLearnBitmap = null
                prevWatchBitmap?.recycle()
                prevWatchBitmap = null
                watchArmedAtMs = System.currentTimeMillis()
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
                consecutiveHits = 0
                lastPrevCenterDiff = 9999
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
            y = 120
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
        pendingLearnBitmap?.recycle()
        pendingLearnBitmap = null
        prevWatchBitmap?.recycle()
        prevWatchBitmap = null
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        captureThread?.quitSafely()
        floatingView?.let { windowManager?.removeView(it) }
        floatingView = null
        super.onDestroy()
    }
}
