package com.touchlink.client

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Zero-latency Controls-Only mode (no video stream).
 * Watch Wild Rift directly on your PC monitor at native FPS while holding your phone/tablet
 * as a glowing, customizable 10-finger Wild Rift touch controller!
 */
class ControlsOnlyActivity : Activity() {

    private lateinit var overlayView: WildRiftOverlayView
    private lateinit var statusPill: TextView
    private lateinit var menuContainer: LinearLayout
    private lateinit var menuScroll: HorizontalScrollView
    private lateinit var menuBar: LinearLayout
    private lateinit var editPanel: LinearLayout
    private lateinit var editBar: LinearLayout
    private lateinit var editSelText: TextView

    private var touchSender: TouchSender? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var hostIp: String
    private var touchPort = 27185

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        hostIp = intent.getStringExtra("host_ip") ?: "127.0.0.1"
        touchPort = intent.getIntExtra("touch_port", 27185)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#06080D"))
        }

        // Fullscreen customizable Wild Rift TouchPad
        overlayView = WildRiftOverlayView(this).apply {
            onTouchPacket = { action, id, nx, ny, pressure ->
                touchSender?.sendTouch(action, id, nx, ny, pressure)
            }
            onSelectionChanged = { ctrl ->
                updateEditSelectionText(ctrl)
            }
        }
        root.addView(
            overlayView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Top-right connection status pill
        statusPill = TextView(this).apply {
            text = "● Connecting ($hostIp)..."
            setTextColor(Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC111726"))
                setStroke(dp(1), Color.parseColor("#44F59E0B"))
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        root.addView(
            statusPill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(10)
                marginEnd = dp(12)
            }
        )

        // Top-left floating menu pill (stays out of minimap center, compact at very top-left)
        menuContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val toggleBtn = makePillButton("☰ Menu", "#CC151B28", "#663B82F6") {
            menuScroll.visibility = if (menuScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        menuContainer.addView(toggleBtn)

        menuBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, 0, 0)
        }
        menuBar.addView(makePillButton("✎ Edit Layout", "#CC1E3A8A", "#60A5FA") {
            menuScroll.visibility = View.GONE
            setEditMode(true)
        })
        menuBar.addView(makePillButton("Profiles", "#CC172A45", "#2563EB") { openProfileManager() })
        menuBar.addView(makePillButton("⇅ Sync PC", "#CC064E3B", "#10B981") { syncLayoutWithHost() })
        menuBar.addView(makePillButton("◀ Back") { touchSender?.sendKey(KeyEvent.KEYCODE_BACK) })
        menuBar.addView(makePillButton("⌂ Home") { touchSender?.sendKey(KeyEvent.KEYCODE_HOME) })
        menuBar.addView(makePillButton("Exit", "#CCDC2626", "#FFEF4444") { finish() })

        // Scrollable so every action stays reachable on narrow phones.
        menuScroll = HorizontalScrollView(this).apply {
            visibility = View.GONE
            isHorizontalScrollBarEnabled = false
            addView(menuBar)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        menuContainer.addView(menuScroll)

        root.addView(
            menuContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                topMargin = dp(10)
                marginStart = dp(10)
                marginEnd = dp(10)
            }
        )

        // Top Layout Editor panel (visible only in Edit Mode).
        // A fixed header keeps "Done" always on-screen; the action pills scroll below it.
        editPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2111827"))
                setStroke(dp(1), Color.parseColor("#F59E0B"))
                cornerRadius = dp(16).toFloat()
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        val editHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        editHeader.addView(TextView(this).apply {
            text = "✎  EDIT LAYOUT"
            setTextColor(Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        editHeader.addView(makePillButton("✓ Done", "#FF2563EB", "#BFDBFE") { setEditMode(false) })
        editPanel.addView(editHeader)

        editSelText = TextView(this).apply {
            text = "Drag buttons to place them on the phone"
            setTextColor(Color.parseColor("#FCD34D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(3), 0, dp(7))
            maxLines = 2
        }
        editPanel.addView(editSelText)

        editBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        editBar.addView(makePillButton("Edit…", "#FF1E3A8A", "#60A5FA") { openControlEditor() })
        editBar.addView(makePillButton("+ Add", "#FF172A45", "#2563EB") {
            overlayView.addControl()
            updateEditSelectionText(overlayView.getSelectedControl())
            Toast.makeText(this, "Added a new button — tap Edit… to rename it", Toast.LENGTH_SHORT).show()
        })
        editBar.addView(makePillButton("Smaller", "#FF1E293B", "#94A3B8") { overlayView.resizeSelected(-0.008f) })
        editBar.addView(makePillButton("Bigger", "#FF1E293B", "#94A3B8") { overlayView.resizeSelected(+0.008f) })
        editBar.addView(makePillButton("Test Tap", "#FF065F46", "#10B981") { sendTestTapForSelected() })
        editBar.addView(makePillButton("Hide/Show", "#FF1E293B", "#94A3B8") { overlayView.toggleSelectedVisibility() })
        editBar.addView(makePillButton("Profiles", "#FF172A45", "#38BDF8") { openProfileManager() })
        editBar.addView(makePillButton("Sync PC", "#FF064E3B", "#10B981") { syncLayoutWithHost() })
        editBar.addView(makePillButton("Reset", "#FF7F1D1D", "#FCA5A5") {
            AlertDialog.Builder(this)
                .setTitle("Reset profile?")
                .setMessage("Replace this profile's buttons with the default Wild Rift layout?")
                .setPositiveButton("Reset") { _, _ ->
                    overlayView.resetToDefaultWildRiftLayout()
                    updateEditSelectionText(null)
                    Toast.makeText(this, "Reset to default Wild Rift layout", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        editPanel.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(editBar)
        })

        root.addView(
            editPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(10)
                marginStart = dp(8)
                marginEnd = dp(8)
            }
        )

        setContentView(root)
        enterImmersiveMode()

        // Connect ONLY the 0ms touch socket (no video, no audio, no decoder!)
        touchSender = TouchSender(hostIp, touchPort) { connected ->
            runOnUiThread {
                if (connected) {
                    statusPill.text = "● 0ms TouchPad • Connected"
                    statusPill.setTextColor(Color.parseColor("#34D399"))
                    (statusPill.background as? GradientDrawable)?.setStroke(dp(1), Color.parseColor("#6610B981"))
                } else {
                    statusPill.text = "● Reconnecting ($hostIp)..."
                    statusPill.setTextColor(Color.parseColor("#FBBF24"))
                    (statusPill.background as? GradientDrawable)?.setStroke(dp(1), Color.parseColor("#66F59E0B"))
                }
            }
        }.also { it.start() }

        // Pull the newest shared layout from the PC (if it is reachable and newer than ours).
        autoPullLayout()
    }

    private fun setEditMode(enabled: Boolean) {
        overlayView.editMode = enabled
        editPanel.visibility = if (enabled) View.VISIBLE else View.GONE
        // Keep the edit header clear by hiding the play-mode menu/status while editing.
        menuContainer.visibility = if (enabled) View.GONE else View.VISIBLE
        statusPill.visibility = if (enabled) View.GONE else View.VISIBLE
        if (!enabled) {
            menuScroll.visibility = View.GONE
            overlayView.saveLayout()
            Toast.makeText(this, "Layout saved", Toast.LENGTH_SHORT).show()
        } else {
            updateEditSelectionText(overlayView.getSelectedControl())
        }
    }

    /**
     * In edit mode the system Back gesture leaves edit mode (instead of closing the whole
     * session). Outside edit mode it behaves normally.
     */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (overlayView.editMode) {
            setEditMode(false)
            return
        }
        super.onBackPressed()
    }

    // ------------------------------------------------------------- layout sync

    private fun autoPullLayout() {
        Thread {
            val remote = LayoutSyncClient.get(hostIp)?.layout ?: return@Thread
            runOnUiThread {
                if (overlayView.applyRemoteIfNewer(remote)) {
                    updateEditSelectionText(null)
                    if (overlayView.editMode) {
                        editSelText.text = "Synced  •  Profile: ${overlayView.activeProfileName()}"
                    }
                }
            }
        }.start()
    }

    private fun syncLayoutWithHost() {
        Toast.makeText(this, "Syncing layout with PC…", Toast.LENGTH_SHORT).show()
        val snapshot = overlayView.document.clone()
        Thread {
            val result = LayoutSyncClient.put(hostIp, snapshot)
            val applied = result?.layout ?: LayoutSyncClient.get(hostIp)?.layout
            runOnUiThread {
                if (applied != null) {
                    overlayView.applyDocument(applied)
                    updateEditSelectionText(overlayView.getSelectedControl())
                    editSelText.text = if (overlayView.editMode) {
                        "Synced  •  Profile: ${overlayView.activeProfileName()}"
                    } else editSelText.text
                    Toast.makeText(this, "Layout synced with PC", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "PC not reachable on TCP ${LayoutSyncClient.PORT}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // ------------------------------------------------------------- profiles

    private fun openProfileManager() {
        val names = overlayView.profileNames().toTypedArray()
        val active = overlayView.activeProfileName()
        val labeled = names.map { if (it == active) "● $it" else it }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Game profiles")
            .setItems(labeled) { _, which ->
                overlayView.setActiveProfile(names[which])
                updateEditSelectionText(null)
                editSelText.text = "Profile: ${overlayView.activeProfileName()}"
                Toast.makeText(this, "Profile: ${overlayView.activeProfileName()}", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("New") { _, _ ->
                promptText("New profile", "Profile name", "New Profile") { name ->
                    if (overlayView.addProfile(name, cloneCurrent = true)) {
                        updateEditSelectionText(null)
                        editSelText.text = "Profile: ${overlayView.activeProfileName()}"
                    } else {
                        Toast.makeText(this, "Invalid profile name", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNeutralButton("Rename") { _, _ ->
                promptText("Rename profile", "New name", overlayView.activeProfileName()) { name ->
                    if (overlayView.renameActiveProfile(name)) {
                        editSelText.text = "Profile: ${overlayView.activeProfileName()}"
                    } else {
                        Toast.makeText(this, "Invalid or duplicate name", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Delete") { _, _ ->
                if (overlayView.deleteActiveProfile()) {
                    updateEditSelectionText(null)
                    editSelText.text = "Profile: ${overlayView.activeProfileName()}"
                } else {
                    Toast.makeText(this, "At least one profile must remain", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    // ------------------------------------------------------------- control editor

    private fun openControlEditor() {
        val c = overlayView.getSelectedControl()
        if (c == null) {
            Toast.makeText(this, "Tap a button first, then tap Edit…", Toast.LENGTH_SHORT).show()
            return
        }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }

        val labelInput = EditText(this).apply {
            hint = "Big label (e.g. Q)"
            setText(c.label)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val subInput = EditText(this).apply {
            hint = "Small sub-label (optional)"
            setText(c.subLabel)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        panel.addView(labelInput)
        panel.addView(subInput)

        panel.addView(TextView(this).apply {
            text = "Color"
            setTextColor(Color.parseColor("#8896AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(8), 0, dp(4))
        })

        var pendingColor = c.colorHex
        var pendingShape = c.shape
        val colorRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val palette = listOf("#3B82F6", "#06B6D4", "#F59E0B", "#10B981", "#EF4444", "#A855F7", "#FACC15", "#FB923C")
        for (hex in palette) {
            val swatch = View(this).apply {
                setBackgroundColor(Color.parseColor(hex))
                layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(6) }
                setOnClickListener {
                    pendingColor = hex
                    Toast.makeText(this@ControlsOnlyActivity, "Color $hex", Toast.LENGTH_SHORT).show()
                }
            }
            colorRow.addView(swatch)
        }
        val colorScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(colorRow)
        }
        panel.addView(colorScroll)

        panel.addView(TextView(this).apply {
            text = "Shape"
            setTextColor(Color.parseColor("#8896AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(8), 0, dp(4))
        })
        val shapeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val shapeNames = listOf(ControlShape.CIRCLE to "Circle", ControlShape.JOYSTICK to "Joystick", ControlShape.RECT_ZONE to "Rect zone")
        for ((shape, label) in shapeNames) {
            shapeRow.addView(makePillButton(
                label,
                if (shape == pendingShape) "#FF1E3A8A" else "#FF1E293B",
                if (shape == pendingShape) "#FF60A5FA" else "#FF475569"
            ) {
                pendingShape = shape
                Toast.makeText(this@ControlsOnlyActivity, "Shape: $label", Toast.LENGTH_SHORT).show()
            })
        }
        panel.addView(shapeRow)

        AlertDialog.Builder(this)
            .setTitle("Edit button: ${c.id}")
            .setView(panel)
            .setPositiveButton("Save") { _, _ ->
                overlayView.updateSelected(
                    label = labelInput.text.toString(),
                    sub = subInput.text.toString(),
                    color = pendingColor,
                    shape = pendingShape
                )
                updateEditSelectionText(overlayView.getSelectedControl())
            }
            .setNeutralButton("Duplicate") { _, _ ->
                overlayView.duplicateSelected()
                updateEditSelectionText(overlayView.getSelectedControl())
            }
            .setNegativeButton("Delete") { _, _ ->
                overlayView.deleteSelected()
                updateEditSelectionText(null)
            }
            .show()
    }

    private fun promptText(title: String, hint: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(initial)
            this.hint = hint
            setSelectAllOnFocus(true)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("OK") { _, _ -> onOk(input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateEditSelectionText(ctrl: OverlayControl?) {
        editSelText.text = if (ctrl == null) {
            "Drag any button to place it on the phone"
        } else {
            String.format(
                "%s  •  phone %.0f%%,%.0f%%  →  PC %.0f%%,%.0f%%",
                ctrl.label, ctrl.phoneNx * 100f, ctrl.phoneNy * 100f, ctrl.normX * 100f, ctrl.normY * 100f
            )
        }
    }

    private fun sendTestTapForSelected() {
        val c = overlayView.getSelectedControl()
        if (c == null) {
            Toast.makeText(this, "Tap a button first, then tap Test Tap", Toast.LENGTH_SHORT).show()
            return
        }
        val sender = touchSender ?: return
        sender.sendTouch(TouchSender.TOUCH_DOWN, 9, c.normX, c.normY, 1.0f)
        mainHandler.postDelayed({
            sender.sendTouch(TouchSender.TOUCH_UP, 9, c.normX, c.normY, 0f)
        }, 70)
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

    override fun onDestroy() {
        super.onDestroy()
        touchSender?.stop()
        touchSender = null
    }

    private fun makePillButton(
        label: String,
        bgHex: String = "#CC151B28",
        borderHex: String = "#44FFFFFF",
        onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                setStroke(dp(1), Color.parseColor(borderHex))
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(5) }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
