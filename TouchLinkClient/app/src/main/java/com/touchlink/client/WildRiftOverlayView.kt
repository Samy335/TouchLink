package com.touchlink.client

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

enum class ControlShape {
    CIRCLE,
    JOYSTICK,
    RECT_ZONE
}

/**
 * One controller button. Two independent placements:
 *  - normX/normY/radiusFraction : the emulator target, mapped on the PC (where it presses in the game).
 *  - phoneNx/phoneNy/phoneR     : where the button is drawn on this phone/tablet screen.
 * Both are normalized 0..1; radius is a fraction of view height.
 */
data class OverlayControl(
    val id: String,
    var label: String,
    var subLabel: String,
    var normX: Float,
    var normY: Float,
    var radiusFraction: Float, // relative to view height
    var colorHex: String,
    var shape: ControlShape = ControlShape.CIRCLE,
    var visible: Boolean = true,
    // Phone-screen placement. Defaults to the target so old layouts look identical.
    var phoneNx: Float = normX,
    var phoneNy: Float = normY,
    var phoneR: Float = radiusFraction
)

/**
 * High-contrast dark OLED Wild Rift touch controller canvas.
 * - Play mode: Passes 100% of 10-finger multitouch events straight through to TouchSender at 0ms,
 *   while rendering glowing buttons, live joystick thumb tracking, and skillshot aim lines.
 * - Edit mode: Drag any button to match your exact Wild Rift HUD on your PC monitor,
 *   resize it, hide/show it, or send a live Test Tap to verify alignment on PC!
 */
class WildRiftOverlayView(context: Context) : View(context) {

    private data class ActiveFinger(
        val id: Int,
        val startX: Float,
        val startY: Float,
        var x: Float,
        var y: Float,
        val matchedControlId: String?
    )

    val controls: MutableList<OverlayControl> = mutableListOf()
    private val activeFingers = HashMap<Int, ActiveFinger>()

    var editMode: Boolean = false
        set(value) {
            field = value
            if (!value) selectedControlId = null
            invalidate()
        }

    var selectedControlId: String? = null
        private set

    var onSelectionChanged: ((OverlayControl?) -> Unit)? = null
    var onTouchPacket: ((action: Int, pointerId: Int, normX: Float, normY: Float, pressure: Float) -> Unit)? = null

    private var dragOffsetX = 0f
    private var dragOffsetY = 0f
    private var draggingControl: OverlayControl? = null

    // Reusable paints for 120Hz smooth zero-GC drawing
    private val bgGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#141E2F")
        strokeWidth = 1.5f
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.parseColor("#FBBF24")
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val subLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textAlign = Paint.Align.CENTER
    }
    private val aimLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
    }
    private val fingerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val layoutStore = LayoutStore(context)

    /** The full shared document: game profiles + their buttons. */
    var document: LayoutDocument = LayoutDocument.createDefault()
        private set

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        loadSavedLayout()
    }

    fun loadSavedLayout() {
        document = layoutStore.load()
        bindActiveProfile()
    }

    /** Loads the active profile's buttons into the view (without sharing the backing list). */
    private fun bindActiveProfile() {
        val profile = document.activeProfile() ?: return
        controls.clear()
        controls.addAll(profile.controls)
        selectedControlId = null
    }

    fun saveLayout() {
        // Store a fresh list so switching profiles can never mutate another profile's data.
        document.activeProfile()?.controls = controls.toMutableList()
        layoutStore.save(document)
    }

    /** Replace the whole document (used after a sync with the PC). */
    fun applyDocument(remote: LayoutDocument, saveToDisk: Boolean = true) {
        remote.normalize()
        document = remote
        bindActiveProfile()
        if (saveToDisk) layoutStore.save(document, markEdited = false)
        invalidate()
    }

    /** Adopt a remote document only when it is at least as new as ours. */
    fun applyRemoteIfNewer(remote: LayoutDocument): Boolean {
        if (remote.rev >= document.rev || remote.updatedAt >= document.updatedAt) {
            applyDocument(remote)
            return true
        }
        return false
    }

    fun resetToDefaultWildRiftLayout() {
        controls.clear()
        controls.addAll(DefaultLayouts.wildRiftControls())
        saveLayout()
        invalidate()
    }

    fun resizeSelected(delta: Float) {
        val sel = controls.firstOrNull { it.id == selectedControlId } ?: return
        // Resize the button on the phone only; the PC target mapping is untouched.
        sel.phoneR = (sel.phoneR + delta).coerceIn(0.035f, 0.24f)
        saveLayout()
        invalidate()
    }

    fun toggleSelectedVisibility() {
        val sel = controls.firstOrNull { it.id == selectedControlId } ?: return
        sel.visible = !sel.visible
        saveLayout()
        invalidate()
    }

    fun selectControl(id: String?) {
        selectedControlId = id?.takeIf { rid -> controls.any { it.id == rid } }
        onSelectionChanged?.invoke(getSelectedControl())
        invalidate()
    }

    fun getSelectedControl(): OverlayControl? = controls.firstOrNull { it.id == selectedControlId }

    // ------------------------------------------------------------- profiles

    fun profileNames(): List<String> = document.profiles.map { it.name }

    fun activeProfileName(): String = document.activeProfile()?.name ?: document.active

    fun setActiveProfile(name: String) {
        if (document.profiles.none { it.name == name }) return
        document.active = name
        bindActiveProfile()
        saveLayout()
        invalidate()
    }

    fun addProfile(name: String, cloneCurrent: Boolean = true): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        val unique = uniqueProfileName(trimmed)
        val seed = if (cloneCurrent) controls.map { it.copy() }.toMutableList() else mutableListOf()
        document.profiles.add(LayoutProfile(unique, seed))
        document.active = unique
        bindActiveProfile()
        saveLayout()
        invalidate()
        return true
    }

    fun renameActiveProfile(name: String): Boolean {
        val profile = document.activeProfile() ?: return false
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        if (document.profiles.any { it !== profile && it.name.equals(trimmed, ignoreCase = true) }) return false
        profile.name = trimmed
        document.active = trimmed
        saveLayout()
        invalidate()
        return true
    }

    fun deleteActiveProfile(): Boolean {
        if (document.profiles.size <= 1) return false
        val profile = document.activeProfile() ?: return false
        document.profiles.remove(profile)
        document.active = document.profiles.first().name
        bindActiveProfile()
        saveLayout()
        invalidate()
        return true
    }

    private fun uniqueProfileName(base: String): String {
        var name = base
        var n = 2
        while (document.profiles.any { it.name.equals(name, ignoreCase = true) }) name = "$base ${n++}"
        return name
    }

    // ------------------------------------------------------------- editing

    fun addControl(shape: ControlShape = ControlShape.CIRCLE): OverlayControl {
        val c = OverlayControl(uniqueControlId("btn"), "NEW", "", 0.5f, 0.5f, 0.07f, "#3B82F6", shape, true)
        controls.add(c)
        selectedControlId = c.id
        saveLayout()
        onSelectionChanged?.invoke(c)
        invalidate()
        return c
    }

    fun duplicateSelected(): OverlayControl? {
        val sel = getSelectedControl() ?: return null
        // Duplicate keeps the same PC target but lands next to the original on the phone.
        val copy = sel.copy(
            id = uniqueControlId(sel.id),
            phoneNx = (sel.phoneNx + 0.03f).coerceIn(0.02f, 0.98f),
            phoneNy = (sel.phoneNy + 0.03f).coerceIn(0.03f, 0.97f)
        )
        controls.add(copy)
        selectedControlId = copy.id
        saveLayout()
        onSelectionChanged?.invoke(copy)
        invalidate()
        return copy
    }

    fun deleteSelected(): Boolean {
        val sel = getSelectedControl() ?: return false
        controls.remove(sel)
        selectedControlId = null
        saveLayout()
        onSelectionChanged?.invoke(null)
        invalidate()
        return true
    }

    fun updateSelected(
        label: String? = null,
        sub: String? = null,
        color: String? = null,
        shape: ControlShape? = null
    ) {
        val sel = getSelectedControl() ?: return
        if (label != null) sel.label = label
        if (sub != null) sel.subLabel = sub
        if (color != null) sel.colorHex = normalizeColorHex(color)
        if (shape != null) sel.shape = shape
        saveLayout()
        onSelectionChanged?.invoke(sel)
        invalidate()
    }

    private fun uniqueControlId(base: String): String {
        var id = base
        var n = 2
        while (controls.any { it.id == id }) id = "$base${n++}"
        return id
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Pure OLED jet-black background (zero glare, saves battery)
        canvas.drawColor(Color.parseColor("#06080D"))

        // Subtle alignment grid (more visible in Edit Mode, very faint in Play Mode)
        bgGridPaint.color = Color.parseColor(if (editMode) "#1E2B42" else "#0C111B")
        val cols = 10
        val rows = 6
        for (i in 1 until cols) {
            val x = w * i / cols
            canvas.drawLine(x, 0f, x, h, bgGridPaint)
        }
        for (j in 1 until rows) {
            val y = h * j / rows
            canvas.drawLine(0f, y, w, y, bgGridPaint)
        }

        // Subtle center hint text (in edit mode sit below the top edit panel)
        subLabelPaint.textSize = h * 0.024f
        subLabelPaint.color = Color.parseColor(if (editMode) "#FBBF24" else "#1E293B")
        canvas.drawText(
            if (editMode) "EDIT MODE • Drag to place buttons • Tap Done ✓ or Back to finish"
            else "WILD RIFT TOUCHPAD  •  FULLSCREEN 10-FINGER MULTITOUCH",
            w * 0.5f,
            if (editMode) h * 0.24f else h * 0.14f,
            subLabelPaint
        )

        // Draw every Wild Rift control
        for (c in controls) {
            if (!c.visible && !editMode) continue

            // Draw at the phone placement (independent of the emulator target).
            val cx = c.phoneNx * w
            val cy = c.phoneNy * h
            val r = c.phoneR * h
            val baseColor = Color.parseColor(c.colorHex)
            val isPressed = activeFingers.values.any { it.matchedControlId == c.id }
            val isSelected = editMode && c.id == selectedControlId

            val alphaScale = if (!c.visible) 0.25f else 1.0f

            if (c.shape == ControlShape.RECT_ZONE) {
                val rect = RectF(cx - r * 1.15f, cy - r * 0.9f, cx + r * 1.15f, cy + r * 0.9f)
                fillPaint.color = withAlpha(baseColor, ((if (isPressed) 95 else 35) * alphaScale).toInt())
                strokePaint.color = withAlpha(baseColor, ((if (isPressed) 255 else 150) * alphaScale).toInt())
                strokePaint.strokeWidth = if (isPressed) 4.5f else 2.5f
                canvas.drawRoundRect(rect, 18f, 18f, fillPaint)
                canvas.drawRoundRect(rect, 18f, 18f, strokePaint)
                if (isSelected) canvas.drawRoundRect(rect, 18f, 18f, dashedPaint)
            } else {
                // Outer circle
                fillPaint.color = withAlpha(baseColor, ((if (isPressed) 115 else 34) * alphaScale).toInt())
                strokePaint.color = withAlpha(baseColor, ((if (isPressed) 255 else 190) * alphaScale).toInt())
                strokePaint.strokeWidth = if (isPressed) 5f else 3f
                canvas.drawCircle(cx, cy, r, fillPaint)
                canvas.drawCircle(cx, cy, r, strokePaint)

                // Joystick inner ring + dynamic thumbstick knob
                if (c.shape == ControlShape.JOYSTICK) {
                    val finger = activeFingers.values.firstOrNull { it.matchedControlId == c.id }
                    var knobX = cx
                    var knobY = cy
                    if (finger != null) {
                        val dx = finger.x - cx
                        val dy = finger.y - cy
                        val dist = hypot(dx, dy)
                        val maxPull = r * 0.72f
                        if (dist > maxPull && dist > 0.001f) {
                            knobX = cx + (dx / dist) * maxPull
                            knobY = cy + (dy / dist) * maxPull
                        } else {
                            knobX = finger.x
                            knobY = finger.y
                        }
                        aimLinePaint.color = withAlpha(baseColor, 180)
                        canvas.drawLine(cx, cy, knobX, knobY, aimLinePaint)
                    }
                    fillPaint.color = withAlpha(baseColor, if (finger != null) 210 else 85)
                    canvas.drawCircle(knobX, knobY, r * 0.34f, fillPaint)
                }

                if (isSelected) {
                    canvas.drawCircle(cx, cy, r + 9f, dashedPaint)
                }
            }

            // Label text
            labelPaint.textSize = (r * 0.42f).coerceIn(h * 0.022f, h * 0.048f)
            labelPaint.color = withAlpha(Color.WHITE, (240 * alphaScale).toInt())
            val hasSub = c.subLabel.isNotEmpty()
            val yOffset = if (hasSub) -labelPaint.textSize * 0.1f else labelPaint.textSize * 0.35f
            canvas.drawText(c.label, cx, cy + yOffset, labelPaint)

            if (hasSub) {
                subLabelPaint.textSize = (r * 0.24f).coerceIn(h * 0.015f, h * 0.025f)
                subLabelPaint.color = withAlpha(Color.parseColor("#CBD5E1"), (200 * alphaScale).toInt())
                canvas.drawText(c.subLabel, cx, cy + labelPaint.textSize * 0.85f, subLabelPaint)
            }
        }

        // Draw live finger indicators & skillshot drag vectors in Play Mode
        if (!editMode) {
            for (f in activeFingers.values) {
                val ctrl = controls.firstOrNull { it.id == f.matchedControlId }
                val accent = if (ctrl != null) Color.parseColor(ctrl.colorHex) else Color.parseColor("#60A5FA")

                // Draw skillshot aim line if dragging away from button center
                if (ctrl != null && ctrl.shape == ControlShape.CIRCLE) {
                    val cx = ctrl.phoneNx * w
                    val cy = ctrl.phoneNy * h
                    if (hypot(f.x - cx, f.y - cy) > 18f) {
                        aimLinePaint.color = withAlpha(accent, 210)
                        canvas.drawLine(cx, cy, f.x, f.y, aimLinePaint)
                    }
                }

                // Glowing touch dot under thumb
                fingerPaint.color = withAlpha(accent, 110)
                canvas.drawCircle(f.x, f.y, min(w, h) * 0.045f, fingerPaint)
                fingerPaint.color = withAlpha(Color.WHITE, 230)
                canvas.drawCircle(f.x, f.y, min(w, h) * 0.015f, fingerPaint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return true

        if (editMode) {
            handleEditTouch(event, w, h)
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val id = event.getPointerId(idx)
                val x = event.getX(idx)
                val y = event.getY(idx)
                val ctrl = findControlAt(x, y, w, h)
                val (tx, ty) = resolveTarget(x, y, w, h, ctrl)
                activeFingers[id] = ActiveFinger(id, x, y, x, y, ctrl?.id)
                onTouchPacket?.invoke(TouchSender.TOUCH_DOWN, id, tx, ty, event.getPressure(idx))
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val count = event.pointerCount
                for (i in 0 until count) {
                    val id = event.getPointerId(i)
                    val x = event.getX(i)
                    val y = event.getY(i)
                    val finger = activeFingers[id]
                    val ctrl = controlById(finger?.matchedControlId)
                    val (tx, ty) = resolveTarget(x, y, w, h, ctrl)
                    finger?.let {
                        it.x = x
                        it.y = y
                    }
                    onTouchPacket?.invoke(TouchSender.TOUCH_MOVE, id, tx, ty, event.getPressure(i))
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                val id = event.getPointerId(idx)
                val x = event.getX(idx)
                val y = event.getY(idx)
                val ctrl = controlById(activeFingers[id]?.matchedControlId)
                val (tx, ty) = resolveTarget(x, y, w, h, ctrl)
                activeFingers.remove(id)
                onTouchPacket?.invoke(TouchSender.TOUCH_UP, id, tx, ty, 0f)
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                activeFingers.clear()
                onTouchPacket?.invoke(TouchSender.TOUCH_CANCEL, 0, 0f, 0f, 0f)
                invalidate()
            }
        }
        return true
    }

    /**
     * Maps a finger position on the phone onto the emulator target.
     *
     * For a mapped button the press starts at the button's PC target centre, and drags are
     * scaled by (target radius / phone radius) so joysticks and skillshots still behave
     * correctly even though the button sits somewhere else on the phone screen.
     */
    private fun resolveTarget(x: Float, y: Float, w: Float, h: Float, control: OverlayControl?): Pair<Float, Float> {
        if (control == null) {
            return (x / w).coerceIn(0f, 1f) to (y / h).coerceIn(0f, 1f)
        }
        val pcx = control.phoneNx * w
        val pcy = control.phoneNy * h
        val scale = if (control.phoneR > 0.001f) control.radiusFraction / control.phoneR else 1f
        val tx = (control.normX + ((x - pcx) / w) * scale).coerceIn(0f, 1f)
        val ty = (control.normY + ((y - pcy) / h) * scale).coerceIn(0f, 1f)
        return tx to ty
    }

    private fun controlById(id: String?): OverlayControl? =
        if (id == null) null else controls.firstOrNull { it.id == id }

    private fun handleEditTouch(event: MotionEvent, w: Float, h: Float) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = findControlAt(event.x, event.y, w, h, includeHidden = true)
                draggingControl = hit
                selectedControlId = hit?.id
                if (hit != null) {
                    dragOffsetX = event.x - (hit.phoneNx * w)
                    dragOffsetY = event.y - (hit.phoneNy * h)
                }
                onSelectionChanged?.invoke(hit)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val c = draggingControl ?: return
                c.phoneNx = ((event.x - dragOffsetX) / w).coerceIn(0.02f, 0.98f)
                c.phoneNy = ((event.y - dragOffsetY) / h).coerceIn(0.04f, 0.96f)
                onSelectionChanged?.invoke(c)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (draggingControl != null) {
                    saveLayout()
                }
                draggingControl = null
                invalidate()
            }
        }
    }

    private fun findControlAt(x: Float, y: Float, w: Float, h: Float, includeHidden: Boolean = false): OverlayControl? {
        var best: OverlayControl? = null
        var bestDist = Float.MAX_VALUE
        for (c in controls) {
            if (!c.visible && !includeHidden) continue
            val cx = c.phoneNx * w
            val cy = c.phoneNy * h
            val r = c.phoneR * h * 1.15f
            val dist = hypot(x - cx, y - cy)
            if (dist <= r && dist < bestDist) {
                best = c
                bestDist = dist
            }
        }
        return best
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }
}
