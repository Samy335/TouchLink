package com.touchlink.client

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class StreamActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var rootLayout: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var hudText: TextView
    private lateinit var menuBar: LinearLayout

    private var videoReceiver: VideoStreamReceiver? = null
    private var touchSender: TouchSender? = null
    private var audioReceiver: AudioStreamReceiver? = null

    private lateinit var hostIp: String
    private var videoPort = 27183
    private var touchPort = 27185
    private var audioPort = 27184
    private var stretchMode = false
    private var audioEnabled = true
    private var hudVisible = true
    private var preferredBitrate = 0
    private var preferredWidth = 0
    private var preferredFps = 0
    private var preferredCodecName = ""
    private var preferredCodecTier = -1

    private var videoWidth = 1600
    private var videoHeight = 900

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        hostIp = intent.getStringExtra("host_ip") ?: "127.0.0.1"
        videoPort = intent.getIntExtra("video_port", 27183)
        touchPort = intent.getIntExtra("touch_port", 27185)
        audioPort = intent.getIntExtra("audio_port", 27184)
        stretchMode = intent.getBooleanExtra("stretch", false)
        audioEnabled = intent.getBooleanExtra("audio", true)
        hudVisible = intent.getBooleanExtra("hud", true)
        preferredBitrate = intent.getIntExtra("pref_bitrate", 0)
        preferredWidth = intent.getIntExtra("pref_width", 0)
        preferredFps = intent.getIntExtra("pref_fps", 0)
        preferredCodecName = intent.getStringExtra("pref_codec_name") ?: ""
        preferredCodecTier = intent.getIntExtra("pref_codec_tier", -1)

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@StreamActivity)
            setOnTouchListener { view, event ->
                handleMultitouch(view, event)
                true
            }
        }
        rootLayout.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )

        // Sleek translucent glassmorphic HUD pill (top-right)
        hudText = TextView(this).apply {
            text = "Connecting..."
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#AA0B0E14"))
                setStroke(dp(1), Color.parseColor("#443B82F6"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(10), dp(5), dp(10), dp(5))
            visibility = if (hudVisible) View.VISIBLE else View.GONE
        }
        rootLayout.addView(
            hudText,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(12)
                marginEnd = dp(14)
            }
        )

        // Floating quick-menu toggle & bar (top-left)
        val menuContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val toggleBtn = makePillButton("☰", "#BB151B28", "#663B82F6") {
            menuBar.visibility = if (menuBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        menuContainer.addView(toggleBtn)

        menuBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(dp(6), 0, 0, 0)
        }
        menuBar.addView(makePillButton("◀ Back") { touchSender?.sendKey(KeyEvent.KEYCODE_BACK) })
        menuBar.addView(makePillButton("⌂ Home") { touchSender?.sendKey(KeyEvent.KEYCODE_HOME) })
        menuBar.addView(makePillButton("Fit / Fill") {
            stretchMode = !stretchMode
            updateSurfaceLayout()
        })
        menuBar.addView(makePillButton("Audio") {
            audioEnabled = !audioEnabled
            audioReceiver?.muted = !audioEnabled
            Toast.makeText(this, if (audioEnabled) "Audio ON" else "Audio MUTED", Toast.LENGTH_SHORT).show()
        })
        menuBar.addView(makePillButton("HUD") {
            hudVisible = !hudVisible
            hudText.visibility = if (hudVisible) View.VISIBLE else View.GONE
        })
        menuBar.addView(makePillButton("Disconnect", "#CCDC2626", "#FFEF4444") { finish() })

        menuContainer.addView(menuBar)
        rootLayout.addView(
            menuContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                topMargin = dp(12)
                marginStart = dp(12)
            }
        )

        setContentView(rootLayout)
        enterImmersiveMode()

        rootLayout.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateSurfaceLayout()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { ctrl ->
                ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun getTabletNativeResolution(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            Pair(maxOf(bounds.width(), bounds.height()), minOf(bounds.width(), bounds.height()))
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            Pair(maxOf(dm.widthPixels, dm.heightPixels), minOf(dm.widthPixels, dm.heightPixels))
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        touchSender = TouchSender(hostIp, touchPort).also { it.start() }

        audioReceiver = AudioStreamReceiver(audioPort).also {
            it.muted = !audioEnabled
            it.start()
        }

        val (nativeW, nativeH) = getTabletNativeResolution()

        videoReceiver = VideoStreamReceiver(
            hostIp = hostIp,
            port = videoPort,
            tabletNativeWidth = nativeW,
            tabletNativeHeight = nativeH,
            preferredBitrateMbps = preferredBitrate,
            preferredWidth = preferredWidth,
            preferredFps = preferredFps,
            preferredCodecName = preferredCodecName,
            preferredCodecTier = preferredCodecTier,
            surface = holder.surface,
            onVideoSize = { w, h ->
                runOnUiThread {
                    videoWidth = w
                    videoHeight = h
                    updateSurfaceLayout()
                }
            },
            onStats = { fps, mbps, transport, decMs ->
                runOnUiThread {
                    hudText.text = String.format("%s  •  %dx%d  •  %d FPS  •  %.1fM  •  Dec %.0fms", transport, videoWidth, videoHeight, fps, mbps, decMs)
                }
            },
            onStatus = { status ->
                runOnUiThread { hudText.text = status }
            },
            onDisconnected = { reason ->
                runOnUiThread {
                    Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        ).also { it.start() }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopAll()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAll()
    }

    private fun stopAll() {
        videoReceiver?.stop()
        videoReceiver = null
        touchSender?.stop()
        touchSender = null
        audioReceiver?.stop()
        audioReceiver = null
    }

    private fun updateSurfaceLayout() {
        val containerW = rootLayout.width
        val containerH = rootLayout.height
        if (containerW <= 0 || containerH <= 0 || videoWidth <= 0 || videoHeight <= 0) return

        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (stretchMode) {
            if (lp.width != FrameLayout.LayoutParams.MATCH_PARENT || lp.height != FrameLayout.LayoutParams.MATCH_PARENT) {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                surfaceView.layoutParams = lp
            }
            return
        }

        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
        val viewAspect = containerW.toFloat() / containerH.toFloat()
        val targetW: Int
        val targetH: Int
        if (videoAspect > viewAspect) {
            targetW = containerW
            targetH = (containerW / videoAspect).toInt()
        } else {
            targetH = containerH
            targetW = (containerH * videoAspect).toInt()
        }
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            surfaceView.layoutParams = lp
        }
    }

    private fun handleMultitouch(view: View, event: MotionEvent) {
        val sender = touchSender ?: return
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w <= 0f || h <= 0f) return

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val id = event.getPointerId(idx)
                val nx = (event.getX(idx) / w).coerceIn(0f, 1f)
                val ny = (event.getY(idx) / h).coerceIn(0f, 1f)
                sender.sendTouch(TouchSender.TOUCH_DOWN, id, nx, ny, event.getPressure(idx))
            }
            MotionEvent.ACTION_MOVE -> {
                val count = event.pointerCount
                for (i in 0 until count) {
                    val id = event.getPointerId(i)
                    val nx = (event.getX(i) / w).coerceIn(0f, 1f)
                    val ny = (event.getY(i) / h).coerceIn(0f, 1f)
                    sender.sendTouch(TouchSender.TOUCH_MOVE, id, nx, ny, event.getPressure(i))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                val id = event.getPointerId(idx)
                val nx = (event.getX(idx) / w).coerceIn(0f, 1f)
                val ny = (event.getY(idx) / h).coerceIn(0f, 1f)
                sender.sendTouch(TouchSender.TOUCH_UP, id, nx, ny, 0f)
            }
            MotionEvent.ACTION_CANCEL -> {
                sender.sendTouch(TouchSender.TOUCH_CANCEL, 0, 0f, 0f, 0f)
            }
        }
    }

    private fun makePillButton(
        label: String,
        bgHex: String = "#BB151B28",
        borderHex: String = "#44FFFFFF",
        onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                setStroke(dp(1), Color.parseColor(borderHex))
                cornerRadius = dp(16).toFloat()
            }
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
