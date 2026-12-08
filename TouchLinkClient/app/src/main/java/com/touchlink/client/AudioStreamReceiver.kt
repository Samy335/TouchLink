package com.touchlink.client

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Receives low-latency 16-bit stereo PCM audio packets over UDP :27184 from TouchLinkHost
 * and plays them via Android's low-latency AudioTrack.
 */
class AudioStreamReceiver(
    private val port: Int = 27184
) {
    private val running = AtomicBoolean(false)
    @Volatile var muted: Boolean = false
    private var thread: Thread? = null
    @Volatile private var socket: DatagramSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({ runLoop() }, "TouchLink-AudioRx").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun stop() {
        running.set(false)
        try { socket?.close() } catch (_: Exception) {}
        thread?.interrupt()
    }

    private fun runLoop() {
        var track: AudioTrack? = null
        var currentSampleRate = 0
        try {
            val s = DatagramSocket(port)
            s.soTimeout = 1000
            socket = s
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)

            while (running.get()) {
                try {
                    s.receive(pkt)
                } catch (_: Exception) {
                    continue
                }
                if (pkt.length <= 4) continue
                if (muted) continue

                val sampleRate = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
                if (sampleRate < 8000 || sampleRate > 192000) continue

                if (track == null || sampleRate != currentSampleRate) {
                    try { track?.stop(); track?.release() } catch (_: Exception) {}
                    currentSampleRate = sampleRate
                    val minBuf = AudioTrack.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    val builder = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_GAME)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(minBuf, 4096))
                        .setTransferMode(AudioTrack.MODE_STREAM)

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    }
                    track = builder.build()
                    track.play()
                }

                track.write(buf, 4, pkt.length - 4, AudioTrack.WRITE_NON_BLOCKING)
            }
        } catch (_: Exception) {
        } finally {
            try { track?.stop(); track?.release() } catch (_: Exception) {}
            try { socket?.close() } catch (_: Exception) {}
        }
    }
}
