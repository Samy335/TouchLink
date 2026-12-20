package com.touchlink.client

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Shared controller-layout model. The JSON shape here matches the PC host's
 * TouchLinkHost.Models.LayoutDocument exactly (camelCase keys), so the layout can travel
 * over the LAN in both directions without any translation layer.
 *
 * Document: { version, rev, updatedAt, active, profiles: [ { name, controls: [ ... ] } ] }
 * Control:  { id, label, sub, nx, ny, r, phoneNx, phoneNy, phoneR, color, shape, visible }
 *
 * nx/ny/r are the emulator target (mapped on the PC). phoneNx/phoneNy/phoneR are where the
 * button is drawn on the phone and are edited on this device. When the phone fields are absent
 * they fall back to the target, so older layouts keep working unchanged.
 */

fun ControlShape.toWireName(): String = name

fun controlShapeFromWire(value: String?): ControlShape = when (value?.uppercase()) {
    "JOYSTICK" -> ControlShape.JOYSTICK
    "RECT_ZONE", "RECTZONE" -> ControlShape.RECT_ZONE
    else -> ControlShape.CIRCLE
}

fun normalizeColorHex(value: String?): String {
    var s = (value ?: "").trim()
    if (!s.startsWith("#")) s = "#$s"
    if (s.length != 7) return "#3B82F6"
    for (i in 1 until s.length) if (!s[i].isHexDigit()) return "#3B82F6"
    return s.uppercase()
}

private fun Char.isHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

fun OverlayControl.toJson(): JSONObject = JSONObject().apply {
    put("id", id)
    put("label", label)
    put("sub", subLabel)
    put("nx", normX.toDouble())
    put("ny", normY.toDouble())
    put("r", radiusFraction.toDouble())
    put("phoneNx", phoneNx.toDouble())
    put("phoneNy", phoneNy.toDouble())
    put("phoneR", phoneR.toDouble())
    put("color", colorHex)
    put("shape", shape.toWireName())
    put("visible", visible)
}

/** Reads a phone-placement value, treating a missing/negative/NaN value as "follow the target". */
private fun phoneValue(o: JSONObject, key: String, fallback: Float, min: Float, max: Float): Float {
    val v = o.optDouble(key, fallback.toDouble()).toFloat()
    return if (v.isNaN() || v < 0f) fallback else v.coerceIn(min, max)
}

fun overlayControlFromJson(o: JSONObject): OverlayControl? {
    val id = o.optString("id", "").trim()
    if (id.isEmpty()) return null
    val nx = o.optDouble("nx", 0.5).toFloat().coerceIn(0.02f, 0.98f)
    val ny = o.optDouble("ny", 0.5).toFloat().coerceIn(0.03f, 0.97f)
    val r = o.optDouble("r", 0.07).toFloat().coerceIn(0.02f, 0.25f)
    return OverlayControl(
        id = id,
        label = o.optString("label", ""),
        subLabel = o.optString("sub", ""),
        normX = nx,
        normY = ny,
        radiusFraction = r,
        colorHex = normalizeColorHex(o.optString("color", "#3B82F6")),
        shape = controlShapeFromWire(o.optString("shape", "CIRCLE")),
        visible = o.optBoolean("visible", true),
        phoneNx = phoneValue(o, "phoneNx", nx, 0.02f, 0.98f),
        phoneNy = phoneValue(o, "phoneNy", ny, 0.03f, 0.97f),
        phoneR = phoneValue(o, "phoneR", r, 0.02f, 0.25f)
    )
}

class LayoutProfile(
    var name: String = "New Profile",
    var controls: MutableList<OverlayControl> = mutableListOf()
) {
    fun clone(): LayoutProfile = LayoutProfile(
        name = name,
        controls = controls.map { it.copy() }.toMutableList()
    )

    fun normalize() {
        if (name.isBlank()) name = "New Profile"
        for (c in controls) {
            c.normX = c.normX.coerceIn(0.02f, 0.98f)
            c.normY = c.normY.coerceIn(0.03f, 0.97f)
            c.radiusFraction = c.radiusFraction.coerceIn(0.02f, 0.25f)
            c.phoneNx = c.phoneNx.coerceIn(0.02f, 0.98f)
            c.phoneNy = c.phoneNy.coerceIn(0.03f, 0.97f)
            c.phoneR = c.phoneR.coerceIn(0.02f, 0.25f)
            c.colorHex = normalizeColorHex(c.colorHex)
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("controls", JSONArray().apply { for (c in controls) put(c.toJson()) })
    }
}

class LayoutDocument(
    var version: Int = 1,
    var rev: Int = 0,
    var updatedAt: Long = 0L,
    var active: String = "Wild Rift",
    var profiles: MutableList<LayoutProfile> = mutableListOf()
) {
    fun activeProfile(): LayoutProfile? =
        profiles.firstOrNull { it.name == active } ?: profiles.firstOrNull()

    fun clone(): LayoutDocument = LayoutDocument(
        version = version,
        rev = rev,
        updatedAt = updatedAt,
        active = active,
        profiles = profiles.map { it.clone() }.toMutableList()
    )

    fun normalize() {
        version = version.coerceAtLeast(1)
        rev = rev.coerceAtLeast(0)
        if (profiles.isEmpty()) {
            profiles.add(LayoutProfile("Wild Rift", DefaultLayouts.wildRiftControls()))
        }
        for (p in profiles) p.normalize()
        if (active.isBlank() || profiles.none { it.name == active }) {
            active = profiles.first().name
        }
    }

    /** Bump the revision/clock so the PC host accepts our edit as newer. */
    fun markEdited() {
        rev += 1
        updatedAt = System.currentTimeMillis()
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("version", version)
        put("rev", rev)
        put("updatedAt", updatedAt)
        put("active", active)
        put("profiles", JSONArray().apply { for (p in profiles) put(p.toJson()) })
    }

    fun toJsonString(): String = toJson().toString()

    companion object {
        fun fromJson(o: JSONObject): LayoutDocument {
            val doc = LayoutDocument(
                version = o.optInt("version", 1),
                rev = o.optInt("rev", 0),
                updatedAt = o.optLong("updatedAt", 0L),
                active = o.optString("active", "Wild Rift"),
                profiles = mutableListOf()
            )
            val arr = o.optJSONArray("profiles")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val po = arr.optJSONObject(i) ?: continue
                    val controls = mutableListOf<OverlayControl>()
                    val carr = po.optJSONArray("controls")
                    if (carr != null) {
                        for (j in 0 until carr.length()) {
                            carr.optJSONObject(j)?.let { co -> overlayControlFromJson(co)?.let { controls.add(it) } }
                        }
                    }
                    doc.profiles.add(LayoutProfile(po.optString("name", "Profile"), controls))
                }
            }
            doc.normalize()
            return doc
        }

        fun fromJsonString(raw: String?): LayoutDocument? {
            if (raw.isNullOrBlank()) return null
            return try {
                fromJson(JSONObject(raw))
            } catch (_: Exception) {
                null
            }
        }

        fun createDefault(): LayoutDocument = LayoutDocument(
            active = "Wild Rift",
            profiles = mutableListOf(LayoutProfile("Wild Rift", DefaultLayouts.wildRiftControls()))
        ).also { it.normalize() }
    }
}

/** On-device persistence for the shared layout + one-time migration from the old flat format. */
class LayoutStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("touchlink_layout", Context.MODE_PRIVATE)

    fun load(): LayoutDocument {
        val raw = prefs.getString(KEY_DOC, null)
        val doc = LayoutDocument.fromJsonString(raw)
        if (doc != null) return doc

        // Migrate the old semicolon layout ("id;nx;ny;r;visible" per line) if present.
        val migrated = LayoutDocument.createDefault()
        migrateLegacy(migrated)
        save(migrated, markEdited = false)
        return migrated
    }

    fun save(doc: LayoutDocument, markEdited: Boolean = true) {
        if (markEdited) doc.markEdited()
        doc.normalize()
        prefs.edit().putString(KEY_DOC, doc.toJsonString()).apply()
    }

    private fun migrateLegacy(doc: LayoutDocument) {
        val legacyPrefs = context.getSharedPreferences("touchlink_wr_layout", Context.MODE_PRIVATE)
        val raw = legacyPrefs.getString("layout_v1", null) ?: return
        val byId = doc.activeProfile()?.controls?.associateBy { it.id } ?: return
        for (line in raw.split("\n")) {
            val p = line.split(";")
            if (p.size >= 5) {
                val c = byId[p[0]] ?: continue
                p[1].toFloatOrNull()?.let { c.normX = it.coerceIn(0.02f, 0.98f) }
                p[2].toFloatOrNull()?.let { c.normY = it.coerceIn(0.03f, 0.97f) }
                p[3].toFloatOrNull()?.let { c.radiusFraction = it.coerceIn(0.03f, 0.25f) }
                c.visible = p[4] == "1"
                // Legacy layouts had a single placement: mirror it onto the phone too.
                c.phoneNx = c.normX
                c.phoneNy = c.normY
                c.phoneR = c.radiusFraction
            }
        }
    }

    companion object {
        private const val KEY_DOC = "doc_v1"
    }
}

/** Factory for the built-in Wild Rift controller used as a starting point. */
object DefaultLayouts {
    fun wildRiftControls(): MutableList<OverlayControl> = mutableListOf(
        // Left side: movement + minimap + shop
        OverlayControl("move", "MOVE", "JOYSTICK", 0.145f, 0.740f, 0.165f, "#06B6D4", ControlShape.JOYSTICK),
        OverlayControl("minimap", "MINIMAP", "TAP / PAN", 0.105f, 0.175f, 0.135f, "#334155", ControlShape.RECT_ZONE),
        OverlayControl("shop", "SHOP", "", 0.055f, 0.430f, 0.052f, "#F59E0B", ControlShape.CIRCLE),

        // Bottom-center utilities
        OverlayControl("recall", "B", "RECALL", 0.565f, 0.895f, 0.054f, "#38BDF8", ControlShape.CIRCLE),
        OverlayControl("boots", "BOOTS", "ACTIVE", 0.635f, 0.895f, 0.054f, "#14B8A6", ControlShape.CIRCLE),

        // Summoner spells
        OverlayControl("flash", "F", "FLASH", 0.710f, 0.890f, 0.056f, "#FACC15", ControlShape.CIRCLE),
        OverlayControl("spell2", "D", "SPELL", 0.738f, 0.750f, 0.056f, "#FB923C", ControlShape.CIRCLE),

        // Ability arc
        OverlayControl("q", "1", "Q", 0.788f, 0.870f, 0.068f, "#3B82F6", ControlShape.CIRCLE),
        OverlayControl("w", "2", "W", 0.808f, 0.688f, 0.068f, "#3B82F6", ControlShape.CIRCLE),
        OverlayControl("e", "3", "E", 0.875f, 0.560f, 0.068f, "#3B82F6", ControlShape.CIRCLE),
        OverlayControl("r", "ULT", "R", 0.942f, 0.470f, 0.070f, "#A855F7", ControlShape.CIRCLE),

        // Attack + minion + turret + ward
        OverlayControl("atk", "ATK", "", 0.908f, 0.810f, 0.095f, "#F59E0B", ControlShape.CIRCLE),
        OverlayControl("minion", "MIN", "", 0.832f, 0.912f, 0.048f, "#10B981", ControlShape.CIRCLE),
        OverlayControl("turret", "TUR", "", 0.952f, 0.655f, 0.048f, "#F97316", ControlShape.CIRCLE),
        OverlayControl("ward", "WARD", "", 0.952f, 0.345f, 0.048f, "#EAB308", ControlShape.CIRCLE)
    )
}
