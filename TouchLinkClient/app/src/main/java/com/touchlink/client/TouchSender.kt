package com.touchlink.client

import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency 10-finger multitouch & Android key sender.
 * Sends 16-byte big-endian packets matching TouchLinkAgent/Main.java.
 */
class TouchSender(
    private val hostIp: String,
    private val port: Int,
    private val onConnectionChanged: ((Boolean) -> Unit)? = null
) {
    companion object {
        const val TYPE_TOUCH = 1
        const val TYPE_KEY = 2
        const val TYPE_PING = 3

        const val TOUCH_DOWN = 0
        const val TOUCH_UP = 1
        const val TOUCH_MOVE = 2
        const val TOUCH_CANCEL = 3

        const val KEY_PRESS = 2
    }

    private data class Packet(
        val type: Int,
        val action: Int,
        val idOrCode: Int,
        val normX: Float,
        val normY: Float,
        val pressure: Float
    )

    private val queue = LinkedBlockingQueue<Packet>(512)
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    @Volatile private var socket: Socket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({ runLoop() }, "TouchLink-TouchTx").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun stop() {
        running.set(false)
        try { socket?.close() } catch (_: Exception) {}
        thread?.interrupt()
    }

    fun sendTouch(action: Int, pointerId: Int, normX: Float, normY: Float, pressure: Float) {
        if (!running.get()) return
        // If queue gets backed up on a terrible Wi-Fi spike, drop oldest MOVE only
        if (queue.remainingCapacity() == 0 && action == TOUCH_MOVE) {
            queue.poll()
        }
        queue.offer(Packet(TYPE_TOUCH, action, pointerId, normX, normY, pressure))
    }

    fun sendKey(keyCode: Int) {
        if (!running.get()) return
        queue.offer(Packet(TYPE_KEY, KEY_PRESS, keyCode, 0f, 0f, 0f))
    }

    private fun runLoop() {
        while (running.get()) {
            try {
                val s = Socket()
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(hostIp, port), 4000)
                socket = s
                onConnectionChanged?.invoke(true)
                val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1024))

                while (running.get()) {
                    val pkt = queue.poll(500, TimeUnit.MILLISECONDS)
                    if (pkt != null) {
                        writePacket(out, pkt)
                        var burst = 0
                        while (burst < 16) {
                            val next = queue.poll() ?: break
                            writePacket(out, next)
                            burst++
                        }
                        out.flush()
                    }
                }
            } catch (_: Exception) {
                onConnectionChanged?.invoke(false)
                try { socket?.close() } catch (_: Exception) {}
                socket = null
                if (running.get()) {
                    try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                }
            }
        }
        onConnectionChanged?.invoke(false)
        try { socket?.close() } catch (_: Exception) {}
    }

    private fun writePacket(out: DataOutputStream, p: Packet) {
        out.writeByte(p.type)
        out.writeByte(p.action)
        out.writeShort(p.idOrCode)
        out.writeFloat(p.normX)
        out.writeFloat(p.normY)
        out.writeFloat(p.pressure)
    }
}
