package com.opendrive.androidauto

import android.graphics.ImageFormat
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import com.andrerinas.openheadunit.aap.AapMessageFraming
import com.andrerinas.openheadunit.utils.AppLog
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Hardware MediaCodec H.264/H.265 video decoder targeting an Android [Surface].
 * Reassembles fragmented AAP video frames, caches SPS/PPS/VPS codec config, and renders
 * decoded pictures directly onto the attached surface.
 */
class AndroidAutoVideoRenderer(
    private val onDimensionsChanged: (width: Int, height: Int) -> Unit = { _, _ -> },
    private val onFrameRendered: () -> Unit = {},
    private val onRequestKeyframe: () -> Unit = {}
) {
    private data class QueuedUnit(
        val isConfig: Boolean,
        val bytes: ByteArray,
        val offset: Int,
        val length: Int,
        val ptsUs: Long
    )

    private val lock = Any()
    private val fragmentLock = Any()
    private val fragmentBuffer = ByteArrayOutputStream(256 * 1024)
    private val queue = LinkedBlockingQueue<QueuedUnit>(12)

    @Volatile private var running = false
    @Volatile private var surface: Surface? = null
    @Volatile private var surfaceDirty = false
    @Volatile private var detachLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var hasVideoTraffic = false
    @Volatile private var codecType: AndroidAutoVideoCodec = AndroidAutoVideoCodec.H264
    @Volatile private var configuredWidth: Int = 1280
    @Volatile private var configuredHeight: Int = 720
    @Volatile private var csd: ByteArray? = null

    private var workerThread: Thread? = null
    private var decoder: MediaCodec? = null
    private var parkingReader: ImageReader? = null
    private var decoderConfigured = false

    fun start(codec: AndroidAutoVideoCodec, width: Int, height: Int) {
        stop()
        synchronized(lock) {
            codecType = codec
            configuredWidth = width.coerceAtLeast(320)
            configuredHeight = height.coerceAtLeast(240)
            hasVideoTraffic = false
            surfaceDirty = false
            running = true
            workerThread = Thread(::decodeLoop, "OpenDrive-AA-Video").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun setSurface(newSurface: Surface?) {
        val waitLatch = synchronized(lock) {
            if (newSurface === surface && (!running || decoderConfigured)) {
                return
            }
            surface = newSurface
            if (!running) return
            surfaceDirty = true
            if (newSurface == null && workerThread?.isAlive == true && Thread.currentThread() !== workerThread) {
                java.util.concurrent.CountDownLatch(1).also { detachLatch = it }
            } else {
                null
            }
        }
        workerThread?.interrupt()
        if (waitLatch != null) {
            runCatching { waitLatch.await(300L, TimeUnit.MILLISECONDS) }
        }
    }

    fun submitFragment(flags: Int, isCodecConfig: Boolean, data: ByteArray, offset: Int, size: Int) {
        if (!running) return
        val assembled: ByteArray = synchronized(fragmentLock) {
            if (!running) return
            val isFirst = AapMessageFraming.carriesMessageType(flags)
            val isLast = AapMessageFraming.isLast(flags)
            if (isFirst) {
                fragmentBuffer.reset()
            }
            if (size > offset) {
                fragmentBuffer.write(data, offset, size - offset)
            }
            if (!isLast) return
            val bytes = fragmentBuffer.toByteArray()
            fragmentBuffer.reset()
            bytes
        }
        if (assembled.isEmpty()) return

        if (isCodecConfig) {
            csd = assembled
            queue.offer(QueuedUnit(isConfig = true, bytes = assembled, offset = 0, length = assembled.size, ptsUs = 0L))
        } else {
            // AAP MEDIA_MESSAGE_DATA carries an 8-byte presentation timestamp prefix.
            if (assembled.size <= 8) return
            val ptsUs = readBe64(assembled, 0)
            while (queue.remainingCapacity() == 0 && running) {
                val dropped = queue.peek()
                if (dropped != null && !dropped.isConfig) {
                    queue.poll()
                } else {
                    break
                }
            }
            queue.offer(QueuedUnit(isConfig = false, bytes = assembled, offset = 8, length = assembled.size - 8, ptsUs = ptsUs))
        }
    }

    fun stop() {
        val thread = synchronized(lock) {
            running = false
            surfaceDirty = false
            hasVideoTraffic = false
            detachLatch?.countDown()
            detachLatch = null
            queue.clear()
            synchronized(fragmentLock) { fragmentBuffer.reset() }
            csd = null
            val current = workerThread
            workerThread = null
            current?.interrupt()
            current
        }
        if (thread != null && Thread.currentThread() !== thread) {
            runCatching { thread.join(500L) }
        }
        synchronized(lock) {
            releaseDecoderLocked()
        }
    }

    private fun decodeLoop() {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
        val info = MediaCodec.BufferInfo()
        var pendingFramesInFlight = 0
        while (running) {
            var needKeyframe = false
            synchronized(lock) {
                if (!running) {
                    detachLatch?.countDown()
                    return
                }
                if (surfaceDirty) {
                    surfaceDirty = false
                    val target = surface
                    val activeCodec = decoder
                    if (target == null) {
                        if (decoderConfigured && activeCodec != null) {
                            val swapped = runCatching {
                                val park = ensureParkingSurfaceLocked() ?: return@runCatching false
                                activeCodec.setOutputSurface(park)
                                true
                            }.getOrDefault(false)
                            if (!swapped) {
                                releaseDecoderLocked()
                            }
                        }
                        detachLatch?.countDown()
                        detachLatch = null
                    } else {
                        if (decoderConfigured && activeCodec != null) {
                            val swapped = runCatching {
                                activeCodec.setOutputSurface(target)
                                true
                            }.getOrDefault(false)
                            if (swapped) {
                                drainParkingLocked()
                            } else {
                                releaseDecoderLocked()
                                reconfigureDecoderLocked()
                                if (hasVideoTraffic) needKeyframe = true
                            }
                        } else if (csd != null || hasVideoTraffic) {
                            reconfigureDecoderLocked()
                            if (hasVideoTraffic) needKeyframe = true
                        }
                    }
                }
            }
            if (needKeyframe) {
                onRequestKeyframe()
            }

            val pollTimeoutMs = if (pendingFramesInFlight > 0) 4L else 12L
            val item = try {
                queue.poll(pollTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                if (!running) break else continue
            }

            var queuedFrame = false
            if (item != null) {
                if (item.isConfig) {
                    synchronized(lock) {
                        if (!running) return
                        hasVideoTraffic = true
                        val unchanged = decoderConfigured && csd != null && csd.contentEquals(item.bytes)
                        csd = item.bytes
                        if (!unchanged && surface != null) {
                            reconfigureDecoderLocked()
                            pendingFramesInFlight = 0
                        }
                    }
                } else {
                    val codec = synchronized(lock) {
                        if (!running) return
                        hasVideoTraffic = true
                        if (!decoderConfigured && surface != null) {
                            reconfigureDecoderLocked()
                            pendingFramesInFlight = 0
                        }
                        decoder
                    }
                    if (codec != null) {
                        if (feedInput(codec, item.bytes, item.offset, item.length, item.ptsUs)) {
                            pendingFramesInFlight++
                            queuedFrame = true
                        }
                    }
                }
            }

            val active = synchronized(lock) { decoder }
            if (active != null) {
                val waitUs = if (queuedFrame || pendingFramesInFlight > 0) 2_500L else 0L
                val drained = drainOutput(active, info, waitUs)
                pendingFramesInFlight = (pendingFramesInFlight - drained).coerceAtLeast(0)
            }
        }
        detachLatch?.countDown()
    }

    private fun reconfigureDecoderLocked() {
        val targetSurface = surface ?: return
        releaseDecoderLocked()
        val mime = when (codecType) {
            AndroidAutoVideoCodec.H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
            AndroidAutoVideoCodec.H265 -> MediaFormat.MIMETYPE_VIDEO_HEVC
        }
        runCatching {
            val codec = MediaCodec.createDecoderByType(mime)
            val format = MediaFormat.createVideoFormat(mime, configuredWidth, configuredHeight).apply {
                csd?.let { setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val supportsLowLatency = runCatching {
                        codec.codecInfo.getCapabilitiesForType(mime)
                            .isFeatureSupported(android.media.MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                    }.getOrDefault(false)
                    if (supportsLowLatency) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                }
            }
            codec.configure(format, targetSurface, null, 0)
            codec.start()
            decoder = codec
            decoderConfigured = true
            AppLog.i("AndroidAutoVideoRenderer: started $mime ${configuredWidth}x${configuredHeight}")
        }.onFailure { err ->
            AppLog.w("AndroidAutoVideoRenderer: primary decoder failed for $mime (${err.message}); trying software fallback")
            releaseDecoderLocked()
            val swName = findSoftwareDecoderName(mime)
            if (swName != null) {
                runCatching {
                    val swCodec = MediaCodec.createByCodecName(swName)
                    val format = MediaFormat.createVideoFormat(mime, configuredWidth, configuredHeight).apply {
                        csd?.let { setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                    }
                    swCodec.configure(format, targetSurface, null, 0)
                    swCodec.start()
                    decoder = swCodec
                    decoderConfigured = true
                    AppLog.i("AndroidAutoVideoRenderer: started software fallback $swName")
                }.onFailure { swErr ->
                    AppLog.e("AndroidAutoVideoRenderer: software fallback $swName also failed", swErr)
                    releaseDecoderLocked()
                }
            }
        }
    }

    private fun findSoftwareDecoderName(mime: String): String? {
        val list = runCatching { android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS) }.getOrNull()
            ?: return null
        return list.codecInfos.firstOrNull { info ->
            !info.isEncoder &&
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                (info.name.startsWith("c2.android.", ignoreCase = true) ||
                    info.name.startsWith("OMX.google.", ignoreCase = true))
        }?.name
    }

    private fun releaseDecoderLocked() {
        decoderConfigured = false
        val codec = decoder
        decoder = null
        if (codec != null) {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        val reader = parkingReader
        parkingReader = null
        if (reader != null) {
            runCatching { reader.close() }
        }
    }

    private fun ensureParkingSurfaceLocked(): Surface? {
        val existing = parkingReader
        if (existing != null) return existing.surface
        val w = configuredWidth.coerceAtLeast(320)
        val h = configuredHeight.coerceAtLeast(240)
        return runCatching {
            ImageReader.newInstance(w, h, ImageFormat.PRIVATE, 4).also { parkingReader = it }.surface
        }.getOrNull()
    }

    private fun drainParkingLocked() {
        val reader = parkingReader ?: return
        runCatching {
            while (true) {
                val img = reader.acquireLatestImage() ?: break
                img.close()
            }
        }
    }

    private fun feedInput(codec: MediaCodec, bytes: ByteArray, offset: Int, length: Int, ptsUs: Long): Boolean {
        var queued = false
        runCatching {
            val idx = codec.dequeueInputBuffer(10_000L)
            if (idx >= 0) {
                val buf = codec.getInputBuffer(idx) ?: return false
                buf.clear()
                if (length in 1..buf.capacity()) {
                    buf.put(bytes, offset, length)
                    codec.queueInputBuffer(idx, 0, length, ptsUs, 0)
                    queued = true
                } else {
                    codec.queueInputBuffer(idx, 0, 0, ptsUs, 0)
                }
            }
        }.onFailure { err ->
            AppLog.w("AndroidAutoVideoRenderer: input queue error: ${err.message}")
            if (running && (err is IllegalStateException || err is MediaCodec.CodecException)) {
                synchronized(lock) {
                    if (decoder === codec) {
                        releaseDecoderLocked()
                        onRequestKeyframe()
                    }
                }
            }
        }
        return queued
    }

    private fun drainOutput(codec: MediaCodec, info: MediaCodec.BufferInfo, firstWaitUs: Long = 0L): Int {
        var rendered = 0
        runCatching {
            var idx = codec.dequeueOutputBuffer(info, firstWaitUs)
            while (idx >= 0 || idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val fmt = codec.outputFormat
                    val w = when {
                        fmt.containsKey("crop-right") && fmt.containsKey("crop-left") ->
                            fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
                        fmt.containsKey(MediaFormat.KEY_WIDTH) -> fmt.getInteger(MediaFormat.KEY_WIDTH)
                        else -> configuredWidth
                    }
                    val h = when {
                        fmt.containsKey("crop-bottom") && fmt.containsKey("crop-top") ->
                            fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
                        fmt.containsKey(MediaFormat.KEY_HEIGHT) -> fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        else -> configuredHeight
                    }
                    if (w > 0 && h > 0) {
                        configuredWidth = w
                        configuredHeight = h
                        onDimensionsChanged(w, h)
                    }
                } else if (idx >= 0) {
                    codec.releaseOutputBuffer(idx, true)
                    rendered++
                    if (surface == null) {
                        synchronized(lock) { drainParkingLocked() }
                    } else {
                        onFrameRendered()
                    }
                }
                idx = codec.dequeueOutputBuffer(info, 0L)
            }
        }.onFailure { err ->
            AppLog.w("AndroidAutoVideoRenderer: output drain error: ${err.message}")
            if (running && (err is IllegalStateException || err is MediaCodec.CodecException)) {
                synchronized(lock) {
                    if (decoder === codec) {
                        releaseDecoderLocked()
                        onRequestKeyframe()
                    }
                }
            }
        }
        return rendered
    }

    private fun readBe64(buf: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (buf[offset + i].toLong() and 0xFFL)
        }
        return v
    }
}
