package com.touchlink.client

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class VideoStreamReceiver(
    private val hostIp: String,
    private val port: Int,
    private val tabletNativeWidth: Int,
    private val tabletNativeHeight: Int,
    private val preferredBitrateMbps: Int = 0,
    private val preferredWidth: Int = 0,
    private val preferredFps: Int = 0,
    private val preferredCodecName: String = "",
    private val preferredCodecTier: Int = -1,
    private val surface: Surface,
    private val onVideoSize: (Int, Int) -> Unit,
    private val onStats: (fps: Int, mbps: Double, transport: String, decodeMs: Double) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onDisconnected: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var outputThread: Thread? = null
    @Volatile private var tcpSocket: Socket? = null
    @Volatile private var udpSocket: DatagramSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread({ runLoop() }, "TouchLink-VideoRx").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun stop() {
        running.set(false)
        try { udpSocket?.close() } catch (_: Exception) {}
        try { tcpSocket?.close() } catch (_: Exception) {}
        workerThread?.interrupt()
        outputThread?.interrupt()
    }

    private fun configureDecoderWithFallback(
        width: Int,
        height: Int,
        sps: ByteArray?,
        pps: ByteArray?
    ): Pair<MediaCodec, String> {
        val attempts = mutableListOf<Triple<String?, Int, Boolean>>()

        // 1. If a specific decoder was benchmarked (Auto Fastest) or manually picked by user, try it FIRST!
        if (preferredCodecName.isNotEmpty()) {
            val isHw = !preferredCodecName.lowercase().startsWith("c2.android.") &&
                !preferredCodecName.lowercase().startsWith("omx.google.")
            if (preferredCodecTier >= 0) {
                attempts.add(Triple(preferredCodecName, preferredCodecTier, isHw))
            }
            for (t in listOf(3, 2, 1, 0)) {
                if (t != preferredCodecTier) attempts.add(Triple(preferredCodecName, t, isHw))
            }
        }

        // 2. Try device's discovered decoders in smart priority order (.low_latency HW first, then HW, then SW)
        for ((name, isHw) in DecoderBenchmark.listDeviceAvcDecoders()) {
            if (name == preferredCodecName) continue
            val tiers = if (isHw) listOf(3, 2, 1, 0) else listOf(1, 0)
            for (t in tiers) {
                attempts.add(Triple(name, t, isHw))
            }
        }

        // 3. Final generic fallback
        attempts.add(Triple(null, 1, true))
        attempts.add(Triple(null, 0, true))

        var lastError: Exception? = null
        for ((codecName, tier, isHw) in attempts) {
            var codec: MediaCodec? = null
            try {
                codec = if (codecName != null) {
                    MediaCodec.createByCodecName(codecName)
                } else {
                    MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                }

                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
                if (sps != null) format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                if (pps != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))

                DecoderBenchmark.applyLowLatencyProfile(format, tier)

                codec.configure(format, surface, null, 0)
                codec.start()
                val tag = DecoderBenchmark.profileTagFor(tier, isHw)
                return Pair(codec, tag)
            } catch (e: Exception) {
                lastError = e
                try { codec?.release() } catch (_: Exception) {}
            }
        }
        throw lastError ?: IllegalStateException("No compatible H.264 decoder found")
    }

    private fun runLoop() {
        var codec: MediaCodec? = null
        try {
            val udp = DatagramSocket(0)
            udp.receiveBufferSize = 512 * 1024
            udp.soTimeout = 1000
            udpSocket = udp
            val localUdpPort = udp.localPort

            onStatus("Connecting to $hostIp:$port...")
            val s = Socket()
            s.tcpNoDelay = true
            // Keep TCP receive buffer tight (64 KB) for instant USB delivery without frame pileup
            s.receiveBufferSize = 64 * 1024
            s.connect(InetSocketAddress(hostIp, port), 5000)
            tcpSocket = s

            // Unbuffered direct stream read eliminates userspace read-ahead buffering on USB TCP
            val input = DataInputStream(s.getInputStream())
            val output = DataOutputStream(s.getOutputStream())

            // 1. Send 28-byte TLK3 Client Hello
            output.writeBytes("TLK3")
            output.writeInt(tabletNativeWidth)
            output.writeInt(tabletNativeHeight)
            output.writeInt(localUdpPort)
            output.writeInt(preferredBitrateMbps)
            output.writeInt(preferredWidth)
            output.writeInt(preferredFps)
            output.flush()

            // 2. Receive network speed probe: "PROB" + probeBytes
            onStatus(if (preferredBitrateMbps > 0) "Applying optimal config..." else "Testing network speed...")
            val probMagic = ByteArray(4)
            input.readFully(probMagic)
            if (String(probMagic, Charsets.US_ASCII) != "PROB") {
                onDisconnected("Click 'Start Streaming' on TouchLinkHost first (or update TouchLinkHost.exe).")
                return
            }
            val probeBytes = input.readInt()
            val probeBuf = ByteArray(32768)
            var left = probeBytes
            val t0 = System.nanoTime()
            while (left > 0 && running.get()) {
                val n = input.read(probeBuf, 0, minOf(probeBuf.size, left))
                if (n <= 0) throw IllegalStateException("Connection closed during speed probe")
                left -= n
            }
            val elapsedMs = ((System.nanoTime() - t0) / 1_000_000.0).coerceAtLeast(1.0)
            val measuredMbps = (probeBytes * 8.0) / (elapsedMs * 1000.0)
            val mbpsX10 = (measuredMbps * 10.0).toInt().coerceAtLeast(1)

            output.writeBytes("DONE")
            output.writeInt(mbpsX10)
            output.writeInt(elapsedMs.toInt())
            output.flush()

            // 3. Receive 16-byte Server Ready: "RDY2" + transportMode + bitrateMbps + targetWidth
            val rdyMagic = ByteArray(4)
            input.readFully(rdyMagic)
            if (String(rdyMagic, Charsets.US_ASCII) != "RDY2") {
                onDisconnected("Handshake failed (expected RDY2)")
                return
            }
            val transportMode = input.readInt()
            val chosenBitrate = input.readInt()
            val targetWidth = input.readInt().coerceIn(640, 2560)
            val useUdp = (transportMode == 1)
            val transportLabel = if (useUdp) "UDP" else "USB"

            onStatus("Starting $transportLabel • ${chosenBitrate} Mbps...")

            var sps: ByteArray? = null
            var pps: ByteArray? = null
            var pendingSpsForIdr = false
            var frameCount = 0
            var bytesCount = 0L
            var decodeSumUs = 0L
            var decodeSamples = 0
            var lastStatsMs = System.currentTimeMillis()
            val startNano = System.nanoTime()
            var modeTag = ""

            fun handleCompleteNal(nalData: ByteArray, nalLen: Int) {
                if (nalLen < 5) return
                val nalType = nalData[4].toInt() and 0x1F
                if (nalType == 7) {
                    sps = nalData.copyOf(nalLen)
                    pendingSpsForIdr = true
                    return // Will be prepended directly onto the upcoming IDR Access Unit!
                } else if (nalType == 8) {
                    pps = nalData.copyOf(nalLen)
                    pendingSpsForIdr = true
                    return
                }

                if (codec == null) {
                    if (sps != null && pps != null) {
                        val initH = (targetWidth * 9 / 16).coerceIn(360, 1440)
                        val (dec, tag) = configureDecoderWithFallback(targetWidth, initH, sps, pps)
                        codec = dec
                        modeTag = tag
                        onStatus("$transportLabel/$tag • ${chosenBitrate}M")

                        outputThread = Thread({
                            val info = MediaCodec.BufferInfo()
                            while (running.get()) {
                                try {
                                    val outIdx = dec.dequeueOutputBuffer(info, 2_000)
                                    if (outIdx >= 0) {
                                        var latestIdx = outIdx
                                        var latestPts = info.presentationTimeUs
                                        // Drain all queued decoded frames immediately and render ONLY the newest!
                                        while (true) {
                                            val nextIdx = dec.dequeueOutputBuffer(info, 0)
                                            if (nextIdx >= 0) {
                                                dec.releaseOutputBuffer(latestIdx, false)
                                                latestIdx = nextIdx
                                                latestPts = info.presentationTimeUs
                                            } else {
                                                if (nextIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                                    val outFmt = dec.outputFormat
                                                    val w = outFmt.getInteger(MediaFormat.KEY_WIDTH)
                                                    val h = outFmt.getInteger(MediaFormat.KEY_HEIGHT)
                                                    if (w > 0 && h > 0) onVideoSize(w, h)
                                                }
                                                break
                                            }
                                        }
                                        val nowNs = System.nanoTime()
                                        // Present immediately at current wall-clock timestamp (zero SurfaceFlinger queue)
                                        dec.releaseOutputBuffer(latestIdx, nowNs)

                                        val nowUs = (nowNs - startNano) / 1000L
                                        val decUs = (nowUs - latestPts).coerceIn(0L, 500_000L)
                                        decodeSumUs += decUs
                                        decodeSamples++
                                        frameCount++

                                        val now = System.currentTimeMillis()
                                        val elapsed = now - lastStatsMs
                                        if (elapsed >= 1000) {
                                            val fps = (frameCount * 1000 / elapsed).toInt()
                                            val mbps = (bytesCount * 8.0) / (elapsed * 1000.0)
                                            val avgDecMs = if (decodeSamples > 0) (decodeSumUs / decodeSamples) / 1000.0 else 0.0
                                            frameCount = 0
                                            bytesCount = 0L
                                            decodeSumUs = 0L
                                            decodeSamples = 0
                                            lastStatsMs = now
                                            onStats(fps, mbps, "$transportLabel/$modeTag", avgDecMs)
                                        }
                                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                        val outFmt = dec.outputFormat
                                        val w = outFmt.getInteger(MediaFormat.KEY_WIDTH)
                                        val h = outFmt.getInteger(MediaFormat.KEY_HEIGHT)
                                        if (w > 0 && h > 0) onVideoSize(w, h)
                                    }
                                } catch (_: Exception) {
                                    if (!running.get()) break
                                }
                            }
                        }, "TouchLink-VideoOut").apply {
                            priority = Thread.MAX_PRIORITY
                            start()
                        }
                    } else {
                        return
                    }
                }

                // Combine SPS + PPS + IDR into ONE Access Unit submission so MediaCodec decodes immediately!
                val prependConfig = (nalType == 5 && pendingSpsForIdr && sps != null && pps != null)
                val totalSize = if (prependConfig) sps!!.size + pps!!.size + nalLen else nalLen

                val inIdx = codec!!.dequeueInputBuffer(5_000)
                if (inIdx >= 0) {
                    val dst: ByteBuffer? = codec!!.getInputBuffer(inIdx)
                    if (dst != null && dst.capacity() >= totalSize) {
                        dst.clear()
                        if (prependConfig) {
                            dst.put(sps!!)
                            dst.put(pps!!)
                            pendingSpsForIdr = false
                        }
                        dst.put(nalData, 0, nalLen)
                        val ptsUs = (System.nanoTime() - startNano) / 1000L
                        val flags = if (nalType == 5) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        codec!!.queueInputBuffer(inIdx, 0, totalSize, ptsUs, flags)
                    } else {
                        codec!!.queueInputBuffer(inIdx, 0, 0, 0, 0)
                    }
                }
            }

            if (useUdp) {
                val pktBuf = ByteArray(2048)
                val pkt = DatagramPacket(pktBuf, pktBuf.size)

                var curSeq = -1L
                var curFragCount = 0
                var receivedFrags = 0
                var fragMask = BooleanArray(0)
                var fragData = arrayOfNulls<ByteArray>(0)
                var totalAsmLen = 0
                var asmBuf = ByteArray(256 * 1024)
                var waitForIdr = false

                while (running.get()) {
                    try {
                        udp.receive(pkt)
                    } catch (_: Exception) {
                        continue
                    }
                    if (pkt.length < 12) continue
                    bytesCount += pkt.length

                    val seq = ((pktBuf[0].toLong() and 0xFF) shl 24) or
                        ((pktBuf[1].toLong() and 0xFF) shl 16) or
                        ((pktBuf[2].toLong() and 0xFF) shl 8) or
                        (pktBuf[3].toLong() and 0xFF)
                    val fragIdx = ((pktBuf[4].toInt() and 0xFF) shl 8) or (pktBuf[5].toInt() and 0xFF)
                    val fragCount = ((pktBuf[6].toInt() and 0xFF) shl 8) or (pktBuf[7].toInt() and 0xFF)
                    val nalType = pktBuf[8].toInt() and 0x1F
                    val payloadLen = ((pktBuf[10].toInt() and 0xFF) shl 8) or (pktBuf[11].toInt() and 0xFF)

                    if (fragCount <= 0 || fragIdx >= fragCount || payloadLen <= 0 || 12 + payloadLen > pkt.length) {
                        continue
                    }

                    if (fragCount == 1) {
                        if (nalType == 5) waitForIdr = false
                        if (waitForIdr && nalType == 1) continue
                        if (asmBuf.size < payloadLen) asmBuf = ByteArray(payloadLen)
                        System.arraycopy(pktBuf, 12, asmBuf, 0, payloadLen)
                        handleCompleteNal(asmBuf, payloadLen)
                        continue
                    }

                    if (seq < curSeq) continue

                    if (seq > curSeq) {
                        if (curSeq >= 0 && receivedFrags < curFragCount) {
                            waitForIdr = true
                        }
                        curSeq = seq
                        curFragCount = fragCount
                        receivedFrags = 0
                        totalAsmLen = 0
                        fragMask = BooleanArray(fragCount)
                        fragData = arrayOfNulls(fragCount)
                    }

                    if (fragIdx < curFragCount && !fragMask[fragIdx]) {
                        val copy = ByteArray(payloadLen)
                        System.arraycopy(pktBuf, 12, copy, 0, payloadLen)
                        fragData[fragIdx] = copy
                        fragMask[fragIdx] = true
                        receivedFrags++
                        totalAsmLen += payloadLen

                        if (receivedFrags == curFragCount) {
                            if (nalType == 5) waitForIdr = false
                            if (!waitForIdr || nalType != 1) {
                                if (asmBuf.size < totalAsmLen) asmBuf = ByteArray(totalAsmLen)
                                var pos = 0
                                for (i in 0 until curFragCount) {
                                    val chunk = fragData[i] ?: continue
                                    System.arraycopy(chunk, 0, asmBuf, pos, chunk.size)
                                    pos += chunk.size
                                }
                                handleCompleteNal(asmBuf, pos)
                            }
                            curSeq = -1L
                        }
                    }
                }
            } else {
                var nalBuf = ByteArray(256 * 1024)
                while (running.get()) {
                    val nalLen = input.readInt()
                    if (nalLen <= 0 || nalLen > 8 * 1024 * 1024) {
                        throw IllegalStateException("Corrupt NAL length: $nalLen")
                    }
                    if (nalBuf.size < nalLen) nalBuf = ByteArray(nalLen)
                    input.readFully(nalBuf, 0, nalLen)
                    bytesCount += nalLen + 4
                    handleCompleteNal(nalBuf, nalLen)
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                onDisconnected("Video error: ${e.message ?: "connection closed"}")
            }
        } finally {
            running.set(false)
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { udpSocket?.close() } catch (_: Exception) {}
            try { tcpSocket?.close() } catch (_: Exception) {}
        }
    }
}
