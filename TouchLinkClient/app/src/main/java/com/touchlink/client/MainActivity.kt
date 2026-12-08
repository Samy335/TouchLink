package com.touchlink.client

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    private data class DiscoveredHost(
        val ip: String,
        val machineName: String,
        val videoPort: Int,
        val touchPort: Int,
        val audioPort: Int,
        val label: String,
        val lastSeenMs: Long
    )

    private lateinit var ipInput: EditText
    private lateinit var useOptimalSwitch: Switch
    private lateinit var stretchSwitch: Switch
    private lateinit var audioSwitch: Switch
    private lateinit var hudSwitch: Switch
    private lateinit var discoveredContainer: LinearLayout
    private lateinit var scanStatusText: TextView

    // Mode selector: Video + Controls vs Controls Only (0ms Wild Rift Pad)
    private lateinit var modeVideoBtn: Button
    private lateinit var modeControlsBtn: Button
    private lateinit var modeHintText: TextView
    private var controlsOnlyMode: Boolean = false

    // Network Diagnostic UI elements
    private lateinit var ratingBadge: TextView
    private lateinit var testProgressBar: ProgressBar
    private lateinit var testStatusText: TextView
    private lateinit var speedValueText: TextView
    private lateinit var pingValueText: TextView
    private lateinit var jitterValueText: TextView
    private lateinit var lossValueText: TextView
    private lateinit var recConfigText: TextView
    private lateinit var recTipText: TextView
    private lateinit var runTestBtn: Button
    private lateinit var applyPlayBtn: Button

    // Video Decoder Benchmark & Selector UI elements
    private lateinit var decoderModeBadge: TextView
    private lateinit var decoderStatusText: TextView
    private lateinit var decoderProgressBar: ProgressBar
    private lateinit var decoderListContainer: LinearLayout
    private lateinit var benchDecodersBtn: Button

    private val discovered = ConcurrentHashMap<String, DiscoveredHost>()
    private val scanning = AtomicBoolean(false)
    private var discoverySocket: DatagramSocket? = null
    private var discoveryThread: Thread? = null

    private val networkTester = NetworkTester()
    private var isTesting = false
    private var lastReport: NetworkTestReport? = null

    private var isBenchmarkingDecoders = false
    private var decoderResults: List<DecoderCandidate> = emptyList()
    private var decoderAutoMode: Boolean = true
    private var selectedCodecName: String = ""
    private var selectedCodecTier: Int = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("touchlink_prefs", Context.MODE_PRIVATE)
        decoderAutoMode = prefs.getBoolean("dec_auto", true)
        selectedCodecName = prefs.getString("dec_name", "") ?: ""
        selectedCodecTier = prefs.getInt("dec_tier", -1)
        controlsOnlyMode = prefs.getBoolean("controls_only", false)

        val (nativeW, nativeH) = getTabletNativeResolution()
        val isWideScreen = resources.configuration.screenWidthDp >= 640

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0E14"))
            isFillViewport = true
        }

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(if (isWideScreen) 24 else 16)
            setPadding(padH, dp(22), padH, dp(24))
        }
        scroll.addView(outer)

        // ===== HEADER BAR =====
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(18))
        }

        val logo = TextView(this).apply {
            text = "TL"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#3B82F6"), Color.parseColor("#06B6D4"))
            ).apply {
                cornerRadius = dp(12).toFloat()
            }
        }
        header.addView(logo, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) })

        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "TouchLink"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = "Ultra-Low-Latency UDP • 10-Finger Multitouch"
            setTextColor(Color.parseColor("#8896AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        header.addView(TextView(this).apply {
            text = "${Build.MODEL} • ${nativeW}×${nativeH}"
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131C2E"))
                setStroke(dp(1), Color.parseColor("#2563EB"))
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(11), dp(6), dp(11), dp(6))
        })
        outer.addView(header)

        // ===== RESPONSIVE TWO-COLUMN CONTAINER =====
        val bodyContainer = LinearLayout(this).apply {
            orientation = if (isWideScreen) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        outer.addView(bodyContainer)

        val leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rightCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        if (isWideScreen) {
            bodyContainer.addView(leftCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(16)
            })
            bodyContainer.addView(rightCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        } else {
            bodyContainer.addView(leftCol, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            bodyContainer.addView(rightCol, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            })
        }

        // ===== LEFT COL CARD 1: MODE SELECTOR (VIDEO vs CONTROLS ONLY) =====
        val modeCard = makeCard()
        leftCol.addView(modeCard)
        modeCard.addView(makeSectionLabel("PLAY MODE", "#06B6D4"))

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(8))
        }
        modeVideoBtn = makeSolidButton("Video + Controls", "#1E2738", "#2E3B52", "#E2E8F0").apply {
            setOnClickListener { setControlsOnlyMode(false) }
        }
        modeControlsBtn = makeSolidButton("Controls Only (Wild Rift)", "#1E2738", "#2E3B52", "#E2E8F0").apply {
            setOnClickListener { setControlsOnlyMode(true) }
        }
        modeRow.addView(modeVideoBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        modeRow.addView(modeControlsBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        modeCard.addView(modeRow)

        modeHintText = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        modeCard.addView(modeHintText)
        updateModeButtonsUi()

        // ===== LEFT COL CARD 2: DISCOVERED PCs =====
        val discCard = makeCard()
        leftCol.addView(discCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })
        discCard.addView(makeSectionLabel("PC HOSTS ON YOUR WI-FI", "#60A5FA"))
        scanStatusText = TextView(this).apply {
            text = "Scanning local Wi-Fi for TouchLink Host..."
            setTextColor(Color.parseColor("#8896AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(10))
        }
        discCard.addView(scanStatusText)
        discoveredContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        discCard.addView(discoveredContainer)

        // ===== LEFT COL CARD 2: DIRECT CONNECT / USB =====
        val directCard = makeCard()
        leftCol.addView(directCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        directCard.addView(makeSectionLabel("DIRECT CONNECT & USB MODE", "#06B6D4"))

        ipInput = EditText(this).apply {
            hint = "PC LAN IP (e.g. 192.168.137.1)"
            setText(prefs.getString("last_ip", ""))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setSingleLine(true)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F141F"))
                setStroke(dp(1), Color.parseColor("#242E42"))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(12), dp(11), dp(12), dp(11))
        }
        directCard.addView(ipInput, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val playBtn = makeGradientButton("Play Now →", "#2563EB", "#0EA5E9").apply {
            setOnClickListener {
                val ip = resolveTargetIp()
                if (ip != null) launchStream(ip, 27183, 27185, 27184)
            }
        }
        runTestBtn = makeSolidButton("Test Network", "#172A45", "#2563EB", "#93C5FD").apply {
            setOnClickListener {
                val ip = resolveTargetIp()
                if (ip != null) startNetworkTest(ip, 27183)
            }
        }
        actionRow.addView(runTestBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        actionRow.addView(playBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        directCard.addView(actionRow)

        val usbBtn = makeSolidButton("USB Mode (Zero-Lag 127.0.0.1)", "#1E2738", "#2E3B52", "#E2E8F0").apply {
            setOnClickListener {
                ipInput.setText("127.0.0.1")
                launchStream("127.0.0.1", 27183, 27185, 27184)
            }
        }
        directCard.addView(usbBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        // ===== LEFT COL CARD 3: HARDWARE DECODER BENCHMARK & SELECTOR =====
        val decCard = makeCard()
        leftCol.addView(decCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        val decHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        decHeader.addView(
            makeSectionLabel("VIDEO DECODER (THIS DEVICE)", "#F59E0B"),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        decoderModeBadge = TextView(this).apply {
            text = if (decoderAutoMode) "AUTO FASTEST" else "MANUAL"
            setTextColor(Color.parseColor(if (decoderAutoMode) "#34D399" else "#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (decoderAutoMode) "#064E3B" else "#1E3A8A"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(9), dp(3), dp(9), dp(3))
        }
        decHeader.addView(decoderModeBadge)
        decCard.addView(decHeader)

        decoderStatusText = TextView(this).apply {
            text = if (selectedCodecName.isNotEmpty()) {
                "Active: $selectedCodecName"
            } else {
                "Benchmarking all H.264 decoders on ${Build.MODEL} to find the fastest..."
            }
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, dp(8))
        }
        decCard.addView(decoderStatusText)

        decoderProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        decCard.addView(decoderProgressBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(10)
        ).apply { bottomMargin = dp(8) })

        benchDecodersBtn = makeSolidButton("Auto-Test All Decoders (Pick Fastest)", "#292011", "#D97706", "#FCD34D").apply {
            setOnClickListener { runDecoderBenchmark(autoPickFastest = true) }
        }
        decCard.addView(benchDecodersBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) })

        decoderListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        decCard.addView(decoderListContainer)

        // ===== RIGHT COL CARD 1: STEAM-LINK-STYLE NETWORK DIAGNOSTIC =====
        val diagCard = makeCard()
        rightCol.addView(diagCard)

        val diagHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        diagHeader.addView(
            makeSectionLabel("NETWORK DIAGNOSTIC (STEAM LINK)", "#10B981"),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        ratingBadge = TextView(this).apply {
            text = "NOT TESTED"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        diagHeader.addView(ratingBadge)
        diagCard.addView(diagHeader)

        testStatusText = TextView(this).apply {
            text = "Tap 'Test Network' to measure stepped UDP speed (5-100 Mbps), ping, jitter & packet loss."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, dp(8))
        }
        diagCard.addView(testStatusText)

        testProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        diagCard.addView(testProgressBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(10)
        ).apply { bottomMargin = dp(10) })

        val metricsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val (speedTile, speedVal) = makeMetricTile("SPEED")
        val (pingTile, pingVal) = makeMetricTile("PING")
        val (jitterTile, jitterVal) = makeMetricTile("JITTER")
        val (lossTile, lossVal) = makeMetricTile("LOSS")
        speedValueText = speedVal
        pingValueText = pingVal
        jitterValueText = jitterVal
        lossValueText = lossVal

        metricsRow.addView(speedTile, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        metricsRow.addView(pingTile, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        metricsRow.addView(jitterTile, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        metricsRow.addView(lossTile, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        diagCard.addView(metricsRow)

        val recBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F141F"))
                setStroke(dp(1), Color.parseColor("#1F2B3F"))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        recConfigText = TextView(this).apply {
            text = "Optimal Config: Auto (not yet profiled)"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        recTipText = TextView(this).apply {
            text = "TouchLink will auto-tune bitrate, resolution & FPS for your link."
            setTextColor(Color.parseColor("#8896AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(3), 0, 0)
        }
        recBox.addView(recConfigText)
        recBox.addView(recTipText)
        diagCard.addView(recBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        applyPlayBtn = makeGradientButton("Apply Best Config & Play →", "#059669", "#10B981").apply {
            visibility = View.GONE
            setOnClickListener {
                val rep = lastReport ?: return@setOnClickListener
                useOptimalSwitch.isChecked = true
                launchStream(rep.hostIp, 27183, 27185, 27184)
            }
        }
        diagCard.addView(applyPlayBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        // ===== RIGHT COL CARD 2: PREFERENCES =====
        val optCard = makeCard()
        rightCol.addView(optCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        optCard.addView(makeSectionLabel("STREAM PREFERENCES", "#A78BFA"))

        useOptimalSwitch = makeToggleRow(optCard, "Use Network Test optimal config", prefs.getBoolean("use_optimal", true))
        stretchSwitch = makeToggleRow(optCard, "Stretch video to fill tablet screen", prefs.getBoolean("stretch", false))
        audioSwitch = makeToggleRow(optCard, "Stream PC game audio to tablet", prefs.getBoolean("audio", true))
        hudSwitch = makeToggleRow(optCard, "Show live FPS / decode HUD", prefs.getBoolean("hud", true))

        // Restore last saved network test report
        val savedBitrate = prefs.getInt("opt_bitrate", 0)
        if (savedBitrate > 0) {
            val savedRep = NetworkTestReport(
                hostIp = prefs.getString("opt_ip", "") ?: "",
                transport = prefs.getString("opt_transport", "UDP (Wi-Fi)") ?: "UDP (Wi-Fi)",
                maxCleanMbps = prefs.getFloat("opt_speed", 0f).toDouble(),
                packetLossPct = prefs.getFloat("opt_loss", 0f).toDouble(),
                avgPingMs = prefs.getFloat("opt_ping", 0f).toDouble(),
                jitterMs = prefs.getFloat("opt_jitter", 0f).toDouble(),
                recBitrateMbps = savedBitrate,
                recWidth = prefs.getInt("opt_width", nativeW),
                recFps = prefs.getInt("opt_fps", 60),
                ratingCode = prefs.getInt("opt_rating", 2)
            )
            lastReport = savedRep
            renderNetworkReport(savedRep)
        }

        // Load saved decoder list or auto-benchmark on first launch on this device!
        val restoredDecoders = loadSavedDecoderResults(prefs)
        if (restoredDecoders.isNotEmpty()) {
            decoderResults = restoredDecoders
            renderDecoderList()
        } else {
            // Populate discovered decoders immediately, then auto-benchmark in background!
            decoderResults = DecoderBenchmark.listDeviceAvcDecoders().map { (name, isHw) ->
                DecoderCandidate(name, isHw, 1, DecoderBenchmark.profileTagFor(1, isHw), avgDecodeMs = -1.0)
            }
            renderDecoderList()
            runDecoderBenchmark(autoPickFastest = true)
        }

        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        startDiscovery()
    }

    override fun onPause() {
        super.onPause()
        stopDiscovery()
        networkTester.cancel()
    }

    private fun runDecoderBenchmark(autoPickFastest: Boolean) {
        if (isBenchmarkingDecoders) return
        isBenchmarkingDecoders = true
        benchDecodersBtn.isEnabled = false
        benchDecodersBtn.text = "Benchmarking Decoders..."
        decoderProgressBar.visibility = View.VISIBLE
        decoderProgressBar.progress = 5

        DecoderBenchmark.runFullBenchmark(
            onProgress = { pct, msg ->
                runOnUiThread {
                    decoderProgressBar.progress = pct
                    decoderStatusText.text = msg
                }
            },
            onComplete = { results ->
                runOnUiThread {
                    isBenchmarkingDecoders = false
                    benchDecodersBtn.isEnabled = true
                    benchDecodersBtn.text = "Auto-Test All Decoders (Pick Fastest)"
                    decoderProgressBar.visibility = View.GONE

                    if (results.isNotEmpty()) {
                        decoderResults = results
                        saveDecoderResults(results)

                        val fastest = results.firstOrNull { it.supported }
                        if (fastest != null && (autoPickFastest || decoderAutoMode)) {
                            decoderAutoMode = true
                            selectedCodecName = fastest.codecName
                            selectedCodecTier = fastest.lowLatencyProfile
                            saveSelectedDecoder()
                        }
                        renderDecoderList()
                    }
                }
            }
        )
    }

    private fun saveSelectedDecoder() {
        getSharedPreferences("touchlink_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("dec_auto", decoderAutoMode)
            .putString("dec_name", selectedCodecName)
            .putInt("dec_tier", selectedCodecTier)
            .apply()
    }

    private fun saveDecoderResults(list: List<DecoderCandidate>) {
        // Compact serialized format: name;isHw;tier;avgMs;buf;supported joined by \n
        val serialized = list.joinToString("\n") {
            "${it.codecName};${if (it.isHardware) 1 else 0};${it.lowLatencyProfile};${String.format("%.2f", it.avgDecodeMs)};${it.bufferedFrames};${if (it.supported) 1 else 0}"
        }
        getSharedPreferences("touchlink_prefs", Context.MODE_PRIVATE).edit()
            .putString("dec_bench_list", serialized)
            .apply()
    }

    private fun loadSavedDecoderResults(prefs: android.content.SharedPreferences): List<DecoderCandidate> {
        val raw = prefs.getString("dec_bench_list", null) ?: return emptyList()
        val out = mutableListOf<DecoderCandidate>()
        for (line in raw.split("\n")) {
            val p = line.split(";")
            if (p.size >= 6) {
                val name = p[0]
                val isHw = p[1] == "1"
                val tier = p[2].toIntOrNull() ?: 1
                val avgMs = p[3].toDoubleOrNull() ?: -1.0
                val buf = p[4].toIntOrNull() ?: 0
                val sup = p[5] == "1"
                out.add(
                    DecoderCandidate(
                        codecName = name,
                        isHardware = isHw,
                        lowLatencyProfile = tier,
                        profileTag = DecoderBenchmark.profileTagFor(tier, isHw),
                        avgDecodeMs = avgMs,
                        bufferedFrames = buf,
                        supported = sup
                    )
                )
            }
        }
        return out
    }

    private fun renderDecoderList() {
        decoderListContainer.removeAllViews()

        val fastest = decoderResults.firstOrNull { it.supported }
        if (decoderAutoMode && fastest != null) {
            selectedCodecName = fastest.codecName
            selectedCodecTier = fastest.lowLatencyProfile
        }

        decoderModeBadge.text = if (decoderAutoMode) "AUTO FASTEST" else "MANUAL"
        decoderModeBadge.setTextColor(Color.parseColor(if (decoderAutoMode) "#34D399" else "#93C5FD"))
        (decoderModeBadge.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (decoderAutoMode) "#064E3B" else "#1E3A8A")
        )

        val activeCand = decoderResults.firstOrNull { it.codecName == selectedCodecName }
        decoderStatusText.text = if (activeCand != null && activeCand.avgDecodeMs > 0) {
            String.format(
                "Active: %s (%s • %.1fms • %d buf)",
                activeCand.codecName,
                activeCand.profileTag,
                activeCand.avgDecodeMs,
                activeCand.bufferedFrames
            )
        } else if (selectedCodecName.isNotEmpty()) {
            "Active: $selectedCodecName"
        } else {
            "Tap 'Auto-Test All Decoders' to find the fastest H.264 decoder on this device."
        }

        // Row 0: Auto (Fastest Tested) option
        val autoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (decoderAutoMode) "#0D2420" else "#0F141F"))
                setStroke(dp(1), Color.parseColor(if (decoderAutoMode) "#10B981" else "#242E42"))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(11), dp(9), dp(11), dp(9))
            setOnClickListener {
                decoderAutoMode = true
                if (fastest != null) {
                    selectedCodecName = fastest.codecName
                    selectedCodecTier = fastest.lowLatencyProfile
                }
                saveSelectedDecoder()
                renderDecoderList()
            }
        }
        autoRow.addView(TextView(this).apply {
            text = if (fastest != null && fastest.avgDecodeMs > 0) {
                String.format("★ Auto (Fastest: %.1fms)", fastest.avgDecodeMs)
            } else {
                "★ Auto (Pick Fastest Automatically)"
            }
            setTextColor(Color.parseColor(if (decoderAutoMode) "#34D399" else "#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        autoRow.addView(TextView(this).apply {
            text = if (decoderAutoMode) "ACTIVE" else "USE"
            setTextColor(Color.parseColor(if (decoderAutoMode) "#34D399" else "#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        decoderListContainer.addView(autoRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) })

        // Individual device decoders ranked fastest-first
        for ((index, cand) in decoderResults.withIndex()) {
            val isPicked = !decoderAutoMode && cand.codecName == selectedCodecName
            val isFastestWinner = (index == 0 && cand.supported && cand.avgDecodeMs > 0)

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isPicked) "#13213A" else "#0F141F"))
                    setStroke(dp(1), Color.parseColor(if (isPicked) "#3B82F6" else "#1E2738"))
                    cornerRadius = dp(8).toFloat()
                }
                setPadding(dp(11), dp(8), dp(11), dp(8))
                isEnabled = cand.supported
                alpha = if (cand.supported) 1f else 0.45f
                setOnClickListener {
                    if (!cand.supported) return@setOnClickListener
                    decoderAutoMode = false
                    selectedCodecName = cand.codecName
                    selectedCodecTier = cand.lowLatencyProfile
                    saveSelectedDecoder()
                    renderDecoderList()
                }
            }

            val leftInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            leftInfo.addView(TextView(this).apply {
                text = cand.codecName + if (isFastestWinner) "  (Fastest)" else ""
                setTextColor(Color.parseColor(if (isPicked) "#93C5FD" else "#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
            })
            leftInfo.addView(TextView(this).apply {
                text = if (!cand.supported) {
                    "Unsupported on this stream format"
                } else if (cand.avgDecodeMs > 0) {
                    "${cand.profileTag}  •  ${if (cand.bufferedFrames == 0) "0-frame buffer" else "${cand.bufferedFrames} buf frame(s)"}"
                } else {
                    "${cand.profileTag}  •  Not tested yet"
                }
                setTextColor(Color.parseColor("#8896AE"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            })
            row.addView(leftInfo, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            val speedBadge = TextView(this).apply {
                text = if (!cand.supported) {
                    "N/A"
                } else if (cand.avgDecodeMs > 0) {
                    String.format("%.1f ms", cand.avgDecodeMs)
                } else {
                    if (cand.isHardware) "HW" else "SW"
                }
                val color = when {
                    !cand.supported -> "#64748B"
                    cand.avgDecodeMs > 0 && cand.avgDecodeMs < 10.0 && cand.bufferedFrames == 0 -> "#34D399"
                    cand.avgDecodeMs > 0 && cand.avgDecodeMs < 18.0 -> "#60A5FA"
                    cand.avgDecodeMs > 0 -> "#FBBF24"
                    else -> "#94A3B8"
                }
                setTextColor(Color.parseColor(color))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
            }
            row.addView(speedBadge)

            decoderListContainer.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(5) })
        }
    }

    private fun resolveTargetIp(): String? {
        val typed = ipInput.text.toString().trim()
        if (typed.isNotEmpty()) return typed
        val firstHost = discovered.values.firstOrNull()
        if (firstHost != null) {
            ipInput.setText(firstHost.ip)
            return firstHost.ip
        }
        Toast.makeText(this, "Enter your PC IP or wait for auto-discovery", Toast.LENGTH_SHORT).show()
        return null
    }

    private fun startNetworkTest(ip: String, port: Int) {
        if (isTesting) return
        isTesting = true
        runTestBtn.isEnabled = false
        runTestBtn.text = "Testing..."
        testProgressBar.visibility = View.VISIBLE
        testProgressBar.progress = 5
        applyPlayBtn.visibility = View.GONE
        ratingBadge.text = "TESTING"
        ratingBadge.setTextColor(Color.parseColor("#60A5FA"))
        (ratingBadge.background as? GradientDrawable)?.setColor(Color.parseColor("#1E3A8A"))

        val (nativeW, nativeH) = getTabletNativeResolution()
        ipInput.setText(ip)

        networkTester.runTest(
            hostIp = ip,
            port = port,
            tabletNativeW = nativeW,
            tabletNativeH = nativeH,
            onProgress = { pct, msg ->
                runOnUiThread {
                    testProgressBar.progress = pct
                    testStatusText.text = msg
                }
            },
            onComplete = { report ->
                runOnUiThread {
                    isTesting = false
                    runTestBtn.isEnabled = true
                    runTestBtn.text = "Test Network"
                    testProgressBar.visibility = View.GONE
                    lastReport = report
                    saveNetworkReport(report)
                    renderNetworkReport(report)
                }
            },
            onError = { err ->
                runOnUiThread {
                    isTesting = false
                    runTestBtn.isEnabled = true
                    runTestBtn.text = "Test Network"
                    testProgressBar.visibility = View.GONE
                    testStatusText.text = err
                    ratingBadge.text = "FAILED"
                    ratingBadge.setTextColor(Color.parseColor("#F87171"))
                    (ratingBadge.background as? GradientDrawable)?.setColor(Color.parseColor("#7F1D1D"))
                }
            }
        )
    }

    private fun saveNetworkReport(r: NetworkTestReport) {
        getSharedPreferences("touchlink_prefs", Context.MODE_PRIVATE).edit()
            .putString("last_ip", r.hostIp)
            .putString("opt_ip", r.hostIp)
            .putString("opt_transport", r.transport)
            .putFloat("opt_speed", r.maxCleanMbps.toFloat())
            .putFloat("opt_loss", r.packetLossPct.toFloat())
            .putFloat("opt_ping", r.avgPingMs.toFloat())
            .putFloat("opt_jitter", r.jitterMs.toFloat())
            .putInt("opt_bitrate", r.recBitrateMbps)
            .putInt("opt_width", r.recWidth)
            .putInt("opt_fps", r.recFps)
            .putInt("opt_rating", r.ratingCode)
            .apply()
    }

    private fun renderNetworkReport(r: NetworkTestReport) {
        val (bgHex, fgHex) = when (r.ratingCode) {
            3 -> Pair("#064E3B", "#34D399")
            2 -> Pair("#1E3A8A", "#60A5FA")
            1 -> Pair("#78350F", "#FBBF24")
            else -> Pair("#7F1D1D", "#F87171")
        }
        ratingBadge.text = r.ratingLabel
        ratingBadge.setTextColor(Color.parseColor(fgHex))
        (ratingBadge.background as? GradientDrawable)?.setColor(Color.parseColor(bgHex))

        testStatusText.text = "Link to ${r.hostIp} (${r.transport})"
        speedValueText.text = String.format("%.1fM", r.maxCleanMbps)
        pingValueText.text = String.format("%.1fms", r.avgPingMs)
        jitterValueText.text = String.format("%.1fms", r.jitterMs)
        lossValueText.text = String.format("%.1f%%", r.packetLossPct)

        recConfigText.text = "Best Config: ${r.recBitrateMbps} Mbps • ${r.recWidth}px • ${r.recFps} FPS"
        recTipText.text = r.summaryTip
        applyPlayBtn.visibility = if (r.hostIp.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun setControlsOnlyMode(enabled: Boolean) {
        controlsOnlyMode = enabled
        getSharedPreferences("touchlink_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("controls_only", enabled)
            .apply()
        updateModeButtonsUi()
    }

    private fun updateModeButtonsUi() {
        if (controlsOnlyMode) {
            modeControlsBtn.background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#059669"), Color.parseColor("#10B981"))
            ).apply { cornerRadius = dp(9).toFloat() }
            modeControlsBtn.setTextColor(Color.WHITE)

            modeVideoBtn.background = GradientDrawable().apply {
                setColor(Color.parseColor("#111726"))
                setStroke(dp(1), Color.parseColor("#242E42"))
                cornerRadius = dp(9).toFloat()
            }
            modeVideoBtn.setTextColor(Color.parseColor("#94A3B8"))

            modeHintText.text = "0ms TouchPad: Watch Wild Rift directly on your PC monitor and use your phone/tablet as a customizable Wild Rift controller!"
        } else {
            modeVideoBtn.background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#2563EB"), Color.parseColor("#0EA5E9"))
            ).apply { cornerRadius = dp(9).toFloat() }
            modeVideoBtn.setTextColor(Color.WHITE)

            modeControlsBtn.background = GradientDrawable().apply {
                setColor(Color.parseColor("#111726"))
                setStroke(dp(1), Color.parseColor("#242E42"))
                cornerRadius = dp(9).toFloat()
            }
            modeControlsBtn.setTextColor(Color.parseColor("#94A3B8"))

            modeHintText.text = "Full Stream: Streams PC video + game audio + 10-finger touch to this device."
        }
    }

    private fun launchStream(ip: String, videoPort: Int, touchPort: Int, audioPort: Int) {
        val prefs = getSharedPreferences("touchlink_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("last_ip", ip)
            .putBoolean("use_optimal", useOptimalSwitch.isChecked)
            .putBoolean("stretch", stretchSwitch.isChecked)
            .putBoolean("audio", audioSwitch.isChecked)
            .putBoolean("hud", hudSwitch.isChecked)
            .putBoolean("controls_only", controlsOnlyMode)
            .apply()

        if (controlsOnlyMode) {
            val intent = Intent(this, ControlsOnlyActivity::class.java).apply {
                putExtra("host_ip", ip)
                putExtra("touch_port", touchPort)
            }
            startActivity(intent)
            return
        }

        val rep = if (useOptimalSwitch.isChecked && lastReport?.hostIp == ip) lastReport else null

        val intent = Intent(this, StreamActivity::class.java).apply {
            putExtra("host_ip", ip)
            putExtra("video_port", videoPort)
            putExtra("touch_port", touchPort)
            putExtra("audio_port", audioPort)
            putExtra("stretch", stretchSwitch.isChecked)
            putExtra("audio", audioSwitch.isChecked)
            putExtra("hud", hudSwitch.isChecked)
            putExtra("pref_bitrate", rep?.recBitrateMbps ?: 0)
            putExtra("pref_width", rep?.recWidth ?: 0)
            putExtra("pref_fps", rep?.recFps ?: 0)
            putExtra("pref_codec_name", selectedCodecName)
            putExtra("pref_codec_tier", selectedCodecTier)
        }
        startActivity(intent)
    }

    private fun startDiscovery() {
        if (!scanning.compareAndSet(false, true)) return
        discoveryThread = Thread({
            try {
                val s = DatagramSocket(27186)
                s.broadcast = true
                s.soTimeout = 1500
                discoverySocket = s
                val buf = ByteArray(1024)
                val pkt = DatagramPacket(buf, buf.size)

                while (scanning.get()) {
                    try {
                        s.receive(pkt)
                        val msg = String(buf, 0, pkt.length, Charsets.UTF_8).trim()
                        if (msg.startsWith("TOUCHLINK_HOST|")) {
                            val parts = msg.split("|")
                            if (parts.size >= 6) {
                                val ip = pkt.address.hostAddress ?: continue
                                discovered[ip] = DiscoveredHost(
                                    ip = ip,
                                    machineName = parts[1],
                                    videoPort = parts[2].toIntOrNull() ?: 27183,
                                    touchPort = parts[3].toIntOrNull() ?: 27185,
                                    audioPort = parts[4].toIntOrNull() ?: 27184,
                                    label = parts[5],
                                    lastSeenMs = System.currentTimeMillis()
                                )
                                runOnUiThread { renderDiscoveredHosts() }
                            }
                        }
                    } catch (_: Exception) {
                        val now = System.currentTimeMillis()
                        val removed = discovered.entries.removeIf { now - it.value.lastSeenMs > 6000 }
                        if (removed) runOnUiThread { renderDiscoveredHosts() }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { discoverySocket?.close() } catch (_: Exception) {}
                discoverySocket = null
            }
        }, "TouchLink-Discovery").apply { start() }
    }

    private fun stopDiscovery() {
        scanning.set(false)
        try { discoverySocket?.close() } catch (_: Exception) {}
        discoveryThread?.interrupt()
    }

    private fun renderDiscoveredHosts() {
        discoveredContainer.removeAllViews()
        if (discovered.isEmpty()) {
            scanStatusText.text = "Scanning local Wi-Fi for TouchLink Host..."
            return
        }
        scanStatusText.text = "${discovered.size} PC host(s) online:"

        for (host in discovered.values.sortedBy { it.machineName }) {
            val isLive = host.label.startsWith("Live")
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#111726"))
                    setStroke(dp(1), Color.parseColor(if (isLive) "#3B82F6" else "#242E42"))
                    cornerRadius = dp(10).toFloat()
                }
                setPadding(dp(12), dp(11), dp(10), dp(11))
            }

            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = host.machineName
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            info.addView(TextView(this).apply {
                text = "${host.ip}  •  ${host.label}"
                setTextColor(Color.parseColor(if (isLive) "#60A5FA" else "#8896AE"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            })
            row.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            val testChip = TextView(this).apply {
                text = "Test"
                setTextColor(Color.parseColor("#34D399"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#064E3B"))
                    cornerRadius = dp(8).toFloat()
                }
                setPadding(dp(11), dp(7), dp(11), dp(7))
                setOnClickListener { startNetworkTest(host.ip, host.videoPort) }
            }
            val playChip = TextView(this).apply {
                text = "Play →"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#2563EB"))
                    cornerRadius = dp(8).toFloat()
                }
                setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener {
                    ipInput.setText(host.ip)
                    launchStream(host.ip, host.videoPort, host.touchPort, host.audioPort)
                }
            }

            row.addView(testChip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })
            row.addView(playChip)

            discoveredContainer.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) })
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

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#151B28"))
            setStroke(dp(1), Color.parseColor("#242E42"))
            cornerRadius = dp(14).toFloat()
        }
        val p = dp(16)
        setPadding(p, p, p, p)
    }

    private fun makeSectionLabel(textStr: String, colorHex: String): TextView = TextView(this).apply {
        text = textStr
        setTextColor(Color.parseColor(colorHex))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.05f
    }

    private fun makeMetricTile(label: String): Pair<LinearLayout, TextView> {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F141F"))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(9), dp(8), dp(9), dp(8))
        }
        tile.addView(TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#8896AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        val valueTv = TextView(this).apply {
            text = "--"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(2), 0, 0)
        }
        tile.addView(valueTv)
        return Pair(tile, valueTv)
    }

    private fun makeToggleRow(parent: LinearLayout, label: String, initial: Boolean): Switch {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(3))
        }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val sw = Switch(this).apply { isChecked = initial }
        row.addView(sw)
        parent.addView(row)
        return sw
    }

    private fun makeGradientButton(label: String, startHex: String, endHex: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.DEFAULT_BOLD
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor(startHex), Color.parseColor(endHex))
        ).apply {
            cornerRadius = dp(9).toFloat()
        }
        setPadding(dp(14), dp(11), dp(14), dp(11))
    }

    private fun makeSolidButton(label: String, bgHex: String, borderHex: String, textHex: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.parseColor(textHex))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.DEFAULT_BOLD
        background = GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            setStroke(dp(1), Color.parseColor(borderHex))
            cornerRadius = dp(9).toFloat()
        }
        setPadding(dp(14), dp(11), dp(14), dp(11))
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
