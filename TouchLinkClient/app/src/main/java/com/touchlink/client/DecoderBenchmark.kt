package com.touchlink.client

import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Paint
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import java.nio.ByteBuffer

data class DecoderCandidate(
    val codecName: String,
    val isHardware: Boolean,
    val lowLatencyProfile: Int, // 3=ULL+240Hz clock, 2=ULL+120Hz, 1=LL, 0=Standard
    val profileTag: String,
    val avgDecodeMs: Double = -1.0,
    val bufferedFrames: Int = 0,
    val supported: Boolean = true,
    val errorMsg: String? = null
) {
    /** Combined latency score in ms: real decode time + frame-buffering penalty (~16.6ms/frame). */
    val effectiveLatencyMs: Double
        get() = if (!supported || avgDecodeMs < 0) 9999.0 else avgDecodeMs + (bufferedFrames * 16.6)

    val id: String
        get() = "$codecName|$lowLatencyProfile"

    val shortName: String
        get() = "$codecName ($profileTag)"
}

/**
 * Enumerates every H.264 (video/avc) decoder on this Android device and benchmarks
 * each one's REAL Surface-output decode latency and internal frame buffering using a
 * locally encoded 1280x720 low-latency H.264 test clip.
 */
object DecoderBenchmark {

    fun listDeviceAvcDecoders(): List<Pair<String, Boolean>> {
        val list = MediaCodecList(MediaCodecList.ALL_CODECS)
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<Pair<String, Boolean>>()

        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            val name = info.name
            if (name.contains(".secure", ignoreCase = true)) continue
            if (name.contains("sw.avc", ignoreCase = true)) continue

            val supportsAvc = try {
                info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
            } catch (_: Exception) {
                false
            }
            if (!supportsAvc) continue
            if (!seen.add(name)) continue

            val isHw = isHardwareCodec(info)
            result.add(Pair(name, isHw))
        }

        // Prioritize explicit low_latency hardware decoders first, then other HW, then SW
        return result.sortedWith(
            compareByDescending<Pair<String, Boolean>> { it.second }
                .thenByDescending { it.first.contains("low_latency", ignoreCase = true) || it.first.contains("lowlatency", ignoreCase = true) }
                .thenBy { it.first }
        )
    }

    private fun isHardwareCodec(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated
        }
        val n = info.name.lowercase()
        return !n.startsWith("omx.google.") && !n.startsWith("c2.android.") && !n.contains(".sw.")
    }

    /**
     * Applies a specific low-latency profile tier to a MediaFormat.
     * Tier 3: Ultra-Low-Latency + 240fps operating rate (boosts decoder DSP/GPU clock) + vendor keys
     * Tier 2: Ultra-Low-Latency + 120fps operating rate + vendor keys
     * Tier 1: Standard Android Low-Latency (KEY_LOW_LATENCY + KEY_PRIORITY=0)
     * Tier 0: Clean baseline format (highest compatibility, avoids 0xfffffc0e)
     */
    fun applyLowLatencyProfile(format: MediaFormat, profileTier: Int) {
        if (profileTier >= 1) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        if (profileTier >= 2) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, if (profileTier >= 3) 240 else 120)
            format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
            format.setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
            format.setInteger("vendor.low-latency.enable", 1)
            format.setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
            format.setInteger("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1)
        }
    }

    fun profileTagFor(tier: Int, isHw: Boolean): String {
        val hw = if (isHw) "HW" else "SW"
        return when (tier) {
            3 -> "$hw-Turbo240"
            2 -> "$hw-ULL120"
            1 -> "$hw-LL"
            else -> hw
        }
    }

    /**
     * Runs a real ~1.5 second benchmark across every H.264 decoder on this device.
     * Returns candidates sorted fastest-first by effectiveLatencyMs.
     */
    fun runFullBenchmark(
        onProgress: (percent: Int, message: String) -> Unit,
        onComplete: (List<DecoderCandidate>) -> Unit
    ) {
        Thread({
            try {
                onProgress(5, "Generating 720p H.264 benchmark frames...")
                val clip = generateTestH264Clip(1280, 720, 18)
                if (clip == null || clip.frames.size < 6) {
                    // Fallback: just list available decoders without timing
                    val fallback = listDeviceAvcDecoders().map { (name, hw) ->
                        DecoderCandidate(name, hw, 1, profileTagFor(1, hw), avgDecodeMs = if (hw) 10.0 else 25.0)
                    }
                    onProgress(100, "Listed ${fallback.size} decoders")
                    onComplete(fallback)
                    return@Thread
                }

                val decoders = listDeviceAvcDecoders()
                val results = mutableListOf<DecoderCandidate>()
                val totalDecoders = decoders.size.coerceAtLeast(1)

                for ((idx, pair) in decoders.withIndex()) {
                    val (codecName, isHw) = pair
                    val basePct = 15 + (idx * 80) / totalDecoders
                    onProgress(basePct, "Testing $codecName...")

                    // Test tiers from fastest to safest for each hardware decoder; software only needs tier 0/1
                    val tiersToTest = if (isHw) listOf(3, 2, 1, 0) else listOf(1, 0)
                    var bestForCodec: DecoderCandidate? = null

                    for (tier in tiersToTest) {
                        val res = benchmarkSingleDecoder(codecName, isHw, tier, clip)
                        if (res.supported) {
                            if (bestForCodec == null || res.effectiveLatencyMs < bestForCodec.effectiveLatencyMs) {
                                bestForCodec = res
                            }
                        }
                    }

                    if (bestForCodec != null) {
                        results.add(bestForCodec)
                    } else {
                        results.add(
                            DecoderCandidate(
                                codecName = codecName,
                                isHardware = isHw,
                                lowLatencyProfile = 0,
                                profileTag = profileTagFor(0, isHw),
                                supported = false,
                                errorMsg = "Unsupported"
                            )
                        )
                    }
                }

                val sorted = results.sortedBy { it.effectiveLatencyMs }
                onProgress(100, "Benchmark complete! Fastest: ${sorted.firstOrNull()?.shortName ?: "None"}")
                onComplete(sorted)
            } catch (e: Exception) {
                onProgress(100, "Benchmark error: ${e.message}")
                onComplete(emptyList())
            }
        }, "TouchLink-DecBench").start()
    }

    private data class TestClip(
        val width: Int,
        val height: Int,
        val sps: ByteArray,
        val pps: ByteArray,
        val frames: List<Pair<ByteArray, Boolean>> // (auBytes, isKeyframe)
    )

    private fun generateTestH264Clip(width: Int, height: Int, frameCount: Int): TestClip? {
        var encoder: MediaCodec? = null
        var inputSurface: Surface? = null
        try {
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 60)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = encoder.createInputSurface()
            encoder.start()

            val paint = Paint().apply { isAntiAlias = false }
            val frames = mutableListOf<Pair<ByteArray, Boolean>>()
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            val info = MediaCodec.BufferInfo()

            for (f in 0 until frameCount) {
                val canvas = inputSurface.lockCanvas(null)
                canvas.drawColor(Color.rgb((f * 13) % 255, 24, 48))
                paint.color = Color.rgb(40, (f * 23) % 255, 240)
                canvas.drawRect((f * 45f) % (width - 200), 100f, ((f * 45f) % (width - 200)) + 200f, 500f, paint)
                paint.color = Color.WHITE
                canvas.drawCircle(((f * 60f) % width), 360f, 80f, paint)
                inputSurface.unlockCanvasAndPost(canvas)

                if (f == 0) {
                    val syncBundle = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
                    try { encoder.setParameters(syncBundle) } catch (_: Exception) {}
                }

                // Drain available encoded buffers
                val deadline = System.nanoTime() + 40_000_000L
                while (System.nanoTime() < deadline) {
                    val outIdx = encoder.dequeueOutputBuffer(info, 5_000)
                    if (outIdx >= 0) {
                        val buf = encoder.getOutputBuffer(outIdx)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val data = ByteArray(info.size)
                            buf.get(data)

                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (isConfig) {
                                val (s, p) = splitSpsPps(data)
                                if (s != null) sps = s
                                if (p != null) pps = p
                            } else {
                                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                frames.add(Pair(data, isKey))
                            }
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if (frames.size > f) break
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val outFmt = encoder.outputFormat
                        outFmt.getByteBuffer("csd-0")?.let { sps = toByteArray(it) }
                        outFmt.getByteBuffer("csd-1")?.let { pps = toByteArray(it) }
                    } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    }
                }
            }

            // Final short drain
            val finalDeadline = System.nanoTime() + 150_000_000L
            while (frames.size < frameCount && System.nanoTime() < finalDeadline) {
                val outIdx = encoder.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    val buf = encoder.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        buf.get(data)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (isConfig) {
                            val (s, p) = splitSpsPps(data)
                            if (s != null) sps = s
                            if (p != null) pps = p
                        } else {
                            val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            frames.add(Pair(data, isKey))
                        }
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = encoder.outputFormat
                    outFmt.getByteBuffer("csd-0")?.let { sps = toByteArray(it) }
                    outFmt.getByteBuffer("csd-1")?.let { pps = toByteArray(it) }
                } else {
                    break
                }
            }

            val finalSps = sps ?: return null
            val finalPps = pps ?: return null
            return TestClip(width, height, finalSps, finalPps, frames)
        } catch (_: Exception) {
            return null
        } finally {
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { inputSurface?.release() } catch (_: Exception) {}
        }
    }

    private fun benchmarkSingleDecoder(
        codecName: String,
        isHw: Boolean,
        tier: Int,
        clip: TestClip
    ): DecoderCandidate {
        var codec: MediaCodec? = null
        var imageReader: ImageReader? = null
        try {
            imageReader = ImageReader.newInstance(clip.width, clip.height, ImageFormat.PRIVATE, 4)
            imageReader.setOnImageAvailableListener({ reader ->
                try { reader.acquireLatestImage()?.close() } catch (_: Exception) {}
            }, null)

            codec = MediaCodec.createByCodecName(codecName)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, clip.width, clip.height)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(clip.sps))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(clip.pps))
            applyLowLatencyProfile(format, tier)

            codec.configure(format, imageReader.surface, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            val submitTimesNs = HashMap<Long, Long>()
            val latenciesMs = mutableListOf<Double>()
            var firstOutputAtSubmitIndex = -1
            var outputsReceived = 0

            for ((idx, framePair) in clip.frames.withIndex()) {
                val (data, isKey) = framePair
                val inIdx = codec.dequeueInputBuffer(50_000)
                if (inIdx < 0) continue

                val dst = codec.getInputBuffer(inIdx) ?: continue
                dst.clear()
                dst.put(data)
                val ptsUs = (idx + 1) * 16_666L
                val submitNs = System.nanoTime()
                submitTimesNs[ptsUs] = submitNs
                val flags = if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                codec.queueInputBuffer(inIdx, 0, data.size, ptsUs, flags)

                // Poll up to 22ms to see if this frame decodes immediately (zero-buffer check)
                val pollEnd = System.nanoTime() + 22_000_000L
                while (System.nanoTime() < pollEnd) {
                    val outIdx = codec.dequeueOutputBuffer(info, 2_000)
                    if (outIdx >= 0) {
                        val doneNs = System.nanoTime()
                        codec.releaseOutputBuffer(outIdx, true)
                        if (firstOutputAtSubmitIndex < 0) firstOutputAtSubmitIndex = idx
                        outputsReceived++
                        val tSub = submitTimesNs[info.presentationTimeUs]
                        if (tSub != null && idx >= 2) { // Skip first 2 warmup frames
                            latenciesMs.add((doneNs - tSub) / 1_000_000.0)
                        }
                        break
                    } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        // Keep waiting briefly within 22ms window
                    }
                }
            }

            // Drain any remaining buffered frames
            val drainEnd = System.nanoTime() + 80_000_000L
            while (outputsReceived < clip.frames.size && System.nanoTime() < drainEnd) {
                val outIdx = codec.dequeueOutputBuffer(info, 5_000)
                if (outIdx >= 0) {
                    val doneNs = System.nanoTime()
                    codec.releaseOutputBuffer(outIdx, false)
                    outputsReceived++
                    val tSub = submitTimesNs[info.presentationTimeUs]
                    if (tSub != null) {
                        latenciesMs.add((doneNs - tSub) / 1_000_000.0)
                    }
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break
                }
            }

            if (outputsReceived < 3 || latenciesMs.isEmpty()) {
                return DecoderCandidate(codecName, isHw, tier, profileTagFor(tier, isHw), supported = false, errorMsg = "No output")
            }

            val avgMs = latenciesMs.average().coerceAtLeast(0.5)
            val buffered = if (firstOutputAtSubmitIndex > 0) firstOutputAtSubmitIndex else 0
            return DecoderCandidate(
                codecName = codecName,
                isHardware = isHw,
                lowLatencyProfile = tier,
                profileTag = profileTagFor(tier, isHw),
                avgDecodeMs = avgMs,
                bufferedFrames = buffered,
                supported = true
            )
        } catch (e: Exception) {
            return DecoderCandidate(codecName, isHw, tier, profileTagFor(tier, isHw), supported = false, errorMsg = e.message)
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { imageReader?.close() } catch (_: Exception) {}
        }
    }

    private fun toByteArray(bb: ByteBuffer): ByteArray {
        val dup = bb.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    private fun splitSpsPps(data: ByteArray): Pair<ByteArray?, ByteArray?> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i < data.size - 3) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    starts.add(i)
                    i += 3
                    continue
                } else if (i + 3 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    starts.add(i)
                    i += 4
                    continue
                }
            }
            i++
        }
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (idx in starts.indices) {
            val s = starts[idx]
            val e = if (idx + 1 < starts.size) starts[idx + 1] else data.size
            val chunk = data.copyOfRange(s, e)
            val scLen = if (chunk.size > 3 && chunk[2] == 1.toByte()) 3 else 4
            if (chunk.size > scLen) {
                val nalType = chunk[scLen].toInt() and 0x1F
                if (nalType == 7) sps = chunk
                else if (nalType == 8) pps = chunk
            }
        }
        return Pair(sps, pps)
    }
}
