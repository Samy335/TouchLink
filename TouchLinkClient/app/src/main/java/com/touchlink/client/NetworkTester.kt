package com.touchlink.client

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class NetworkTestReport(
    val hostIp: String,
    val transport: String,
    val maxCleanMbps: Double,
    val packetLossPct: Double,
    val avgPingMs: Double,
    val jitterMs: Double,
    val recBitrateMbps: Int,
    val recWidth: Int,
    val recFps: Int,
    val ratingCode: Int // 3=EXCELLENT, 2=GOOD, 1=FAIR, 0=POOR
) {
    val ratingLabel: String
        get() = when (ratingCode) {
            3 -> "EXCELLENT"
            2 -> "GOOD"
            1 -> "FAIR"
            else -> "POOR"
        }

    val summaryTip: String
        get() = when (ratingCode) {
            3 -> "Ultra-fast $transport link! Ready for ${recWidth}p @ ${recFps} FPS with ${recBitrateMbps} Mbps."
            2 -> "Solid link. Optimal preset: ${recBitrateMbps} Mbps, ${recWidth}p, ${recFps} FPS."
            1 -> "Moderate bandwidth (likely 2.4 GHz Wi-Fi). Best at ${recBitrateMbps} Mbps; try 5 GHz hotspot or USB for higher sharpness."
            else -> "High congestion/loss (${String.format("%.1f", packetLossPct)}%). Move closer, switch to 5 GHz, or use USB Mode."
        }
}

/**
 * Steam-Link-style stepped UDP bandwidth, ping, jitter, and packet-loss diagnostic client.
 */
class NetworkTester {
    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
    }

    fun runTest(
        hostIp: String,
        port: Int,
        tabletNativeW: Int,
        tabletNativeH: Int,
        onProgress: (percent: Int, status: String) -> Unit,
        onComplete: (NetworkTestReport) -> Unit,
        onError: (String) -> Unit
    ) {
        cancelled.set(false)
        Thread({
            var tcp: Socket? = null
            var udp: DatagramSocket? = null
            val udpRunning = AtomicBoolean(false)
            try {
                onProgress(5, "Connecting to $hostIp:$port...")
                val u = DatagramSocket(0).apply {
                    receiveBufferSize = 512 * 1024
                    soTimeout = 100
                }
                udp = u
                val localUdpPort = u.localPort

                val s = Socket()
                s.tcpNoDelay = true
                s.soTimeout = 6000
                s.connect(InetSocketAddress(hostIp, port), 4500)
                tcp = s

                val input = DataInputStream(BufferedInputStream(s.getInputStream(), 16384))
                val output = DataOutputStream(s.getOutputStream())

                // Send 16-byte TEST header: "TEST" + localUdpPort + tabletW + tabletH
                output.writeBytes("TEST")
                output.writeInt(localUdpPort)
                output.writeInt(tabletNativeW)
                output.writeInt(tabletNativeH)
                output.flush()

                // Read transport mode: "TMOD" + (1=UDP, 2=TCP)
                val tmod = readTag(input)
                if (tmod != "TMOD") throw IllegalStateException("Unexpected response '$tmod' (update TouchLinkHost)")
                val mode = input.readInt()
                val transport = if (mode == 1) "UDP (Wi-Fi)" else "TCP (USB)"

                // Phase 1: 20 Ping/Pong packets for RTT & Jitter
                onProgress(15, "Measuring ping & jitter ($transport)...")
                for (i in 0 until 20) {
                    if (cancelled.get()) return@Thread
                    val tag = readTag(input)
                    if (tag != "PING") throw IllegalStateException("Expected PING, got $tag")
                    val seq = input.readInt()
                    output.writeBytes("PONG")
                    output.writeInt(seq)
                    output.flush()
                }

                // Shared UDP counter state for stepped ramp
                val activeStep = AtomicInteger(-1)
                val stepPacketsRx = AtomicInteger(0)
                val stepBytesRx = AtomicLong(0)
                val stepFirstNs = AtomicLong(0)
                val stepLastNs = AtomicLong(0)

                if (mode == 1) {
                    udpRunning.set(true)
                    Thread({
                        val buf = ByteArray(2048)
                        val pkt = DatagramPacket(buf, buf.size)
                        while (udpRunning.get() && !cancelled.get()) {
                            try {
                                u.receive(pkt)
                                if (pkt.length >= 16 &&
                                    buf[0] == 'T'.code.toByte() &&
                                    buf[1] == 'S'.code.toByte() &&
                                    buf[2] == 'T'.code.toByte() &&
                                    buf[3] == 'U'.code.toByte()
                                ) {
                                    val sIdx = ((buf[4].toInt() and 0xFF) shl 24) or
                                        ((buf[5].toInt() and 0xFF) shl 16) or
                                        ((buf[6].toInt() and 0xFF) shl 8) or
                                        (buf[7].toInt() and 0xFF)
                                    if (sIdx == activeStep.get()) {
                                        val now = System.nanoTime()
                                        stepFirstNs.compareAndSet(0L, now)
                                        stepLastNs.set(now)
                                        stepPacketsRx.incrementAndGet()
                                        stepBytesRx.addAndGet(pkt.length.toLong())
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }, "TouchLink-NetTestUdp").apply {
                        priority = Thread.MAX_PRIORITY
                        start()
                    }
                }

                // Phase 2 & 3: Loop over host commands ("STRT", "SEND", "TBST", "TRES")
                var progress = 25
                while (!cancelled.get()) {
                    val tag = readTag(input)
                    when (tag) {
                        "STRT" -> {
                            val stepIdx = input.readInt()
                            val targetMbps = input.readInt()
                            input.readInt() // packetsToSend
                            stepPacketsRx.set(0)
                            stepBytesRx.set(0)
                            stepFirstNs.set(0)
                            stepLastNs.set(0)
                            activeStep.set(stepIdx)
                            progress = (25 + stepIdx * 10).coerceAtMost(90)
                            onProgress(progress, "Testing UDP speed: $targetMbps Mbps...")
                        }
                        "SEND" -> {
                            val stepIdx = input.readInt()
                            val targetMbps = input.readInt()
                            val sentCount = input.readInt().coerceAtLeast(1)
                            // Allow brief 45ms drain for in-flight UDP packets
                            Thread.sleep(45)
                            activeStep.set(-1)

                            val rxCount = stepPacketsRx.get()
                            val rxBytes = stepBytesRx.get()
                            val t0 = stepFirstNs.get()
                            val t1 = stepLastNs.get()
                            val durSec = if (t0 > 0 && t1 > t0) {
                                ((t1 - t0) / 1_000_000_000.0).coerceAtLeast(0.05)
                            } else {
                                0.35
                            }
                            val rxMbps = (rxBytes * 8.0) / (durSec * 1_000_000.0)
                            val lossPct = (((sentCount - rxCount).coerceAtLeast(0)) * 100.0) / sentCount

                            onProgress(
                                (progress + 5).coerceAtMost(94),
                                String.format("UDP %dM -> %.1f Mbps (%.1f%% loss)", targetMbps, rxMbps, lossPct)
                            )

                            output.writeBytes("SACK")
                            output.writeInt((rxMbps * 10.0).toInt().coerceAtLeast(0))
                            output.writeInt((lossPct * 100.0).toInt().coerceAtLeast(0))
                            output.flush()
                        }
                        "TBST" -> {
                            val totalBytes = input.readInt()
                            input.readInt(); input.readInt() // padding
                            onProgress(55, "Testing USB TCP speed (4 MB burst)...")
                            val buf = ByteArray(32768)
                            var left = totalBytes
                            val t0 = System.nanoTime()
                            while (left > 0 && !cancelled.get()) {
                                val n = input.read(buf, 0, minOf(buf.size, left))
                                if (n <= 0) throw IllegalStateException("USB burst interrupted")
                                left -= n
                            }
                            val durSec = ((System.nanoTime() - t0) / 1_000_000_000.0).coerceAtLeast(0.005)
                            val rxMbps = (totalBytes * 8.0) / (durSec * 1_000_000.0)

                            output.writeBytes("SACK")
                            output.writeInt((rxMbps * 10.0).toInt().coerceAtLeast(10))
                            output.writeInt(0)
                            output.flush()
                        }
                        "TRES" -> {
                            val maxCleanMbps = input.readInt() / 10.0
                            val lossPct = input.readInt() / 100.0
                            val avgPing = input.readInt() / 10.0
                            val jitter = input.readInt() / 10.0
                            val recBitrate = input.readInt()
                            val recWidth = input.readInt()
                            val recFps = input.readInt()
                            val ratingCode = input.readInt()

                            onProgress(100, "Network test complete!")
                            onComplete(
                                NetworkTestReport(
                                    hostIp = hostIp,
                                    transport = transport,
                                    maxCleanMbps = maxCleanMbps,
                                    packetLossPct = lossPct,
                                    avgPingMs = avgPing,
                                    jitterMs = jitter,
                                    recBitrateMbps = recBitrate,
                                    recWidth = recWidth,
                                    recFps = recFps,
                                    ratingCode = ratingCode
                                )
                            )
                            return@Thread
                        }
                        else -> throw IllegalStateException("Unknown test opcode '$tag'")
                    }
                }
            } catch (e: Exception) {
                if (!cancelled.get()) {
                    onError("Network test failed: ${e.message ?: "could not reach host"}")
                }
            } finally {
                udpRunning.set(false)
                try { udp?.close() } catch (_: Exception) {}
                try { tcp?.close() } catch (_: Exception) {}
            }
        }, "TouchLink-NetTest").start()
    }

    private fun readTag(input: DataInputStream): String {
        val b = ByteArray(4)
        input.readFully(b)
        return String(b, Charsets.US_ASCII)
    }
}
