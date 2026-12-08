package com.touchlink.client

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Tiny client for the host's layout sync server (TCP 27188).
 *
 * Framing is identical on both directions:
 *   4 bytes magic "LAY1" + int32 big-endian payload length + UTF-8 JSON
 *
 * Request:  { "cmd": "get" | "put" | "ping", "layout": { ... } }
 * Reply:    { "ok": bool, "adopted": bool, "error": string?, "layout": { ... }? }
 */
object LayoutSyncClient {

    const val PORT = 27188
    private const val MAGIC = "LAY1"
    private const val MAX_PAYLOAD = 4 * 1024 * 1024

    data class Result(
        val ok: Boolean,
        val adopted: Boolean,
        val error: String?,
        val layout: LayoutDocument?
    )

    fun get(hostIp: String, port: Int = PORT, timeoutMs: Int = 3000): Result? =
        exchange(hostIp, port, timeoutMs, "get", null)

    fun put(hostIp: String, doc: LayoutDocument, port: Int = PORT, timeoutMs: Int = 4000): Result? =
        exchange(hostIp, port, timeoutMs, "put", doc)

    private fun exchange(
        hostIp: String,
        port: Int,
        timeoutMs: Int,
        cmd: String,
        layout: LayoutDocument?
    ): Result? {
        var socket: Socket? = null
        return try {
            socket = Socket()
            socket.connect(InetSocketAddress(hostIp, port), timeoutMs)
            socket.soTimeout = timeoutMs

            val request = JSONObject().put("cmd", cmd)
            if (layout != null) request.put("layout", layout.toJson())
            val payload = request.toString().toByteArray(Charsets.UTF_8)

            val out = DataOutputStream(socket.getOutputStream())
            out.write(MAGIC.toByteArray(Charsets.US_ASCII))
            out.writeInt(payload.size)
            out.write(payload)
            out.flush()

            val input = DataInputStream(socket.getInputStream())
            val magic = ByteArray(4)
            input.readFully(magic)
            if (String(magic, Charsets.US_ASCII) != MAGIC) return null
            val len = input.readInt()
            if (len <= 0 || len > MAX_PAYLOAD) return null
            val replyBytes = ByteArray(len)
            input.readFully(replyBytes)

            val reply = JSONObject(String(replyBytes, Charsets.UTF_8))
            val layoutJson = reply.optJSONObject("layout")
            Result(
                ok = reply.optBoolean("ok", false),
                adopted = reply.optBoolean("adopted", false),
                error = reply.optString("error", "").ifBlank { null },
                layout = layoutJson?.let { LayoutDocument.fromJson(it) }
            )
        } catch (_: Exception) {
            null
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }
}
