package com.opendrive.androidauto

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.aap.protocol.MicCaptureFormat
import com.andrerinas.openheadunit.utils.AppLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles Android Auto multi-channel PCM audio playback (Media 48kHz stereo, Speech/Guidance
 * 16kHz mono, System 16kHz mono), Android AudioFocus negotiation, and 16kHz/48kHz mono microphone
 * capture uplink. AudioTrack writes execute on dedicated per-channel worker threads so audio sink
 * backpressure never stalls AAP video or control loops.
 */
class AndroidAutoAudioPipeline(
    context: Context,
    private val focusEnabled: Boolean = true,
    private val bypassSameDeviceLoopbackMix: Boolean = false,
    private val mediaPcmFilterFactory: (() -> ((ByteArray, Int, Int, Int, Int) -> Unit))? = null
) {
    private class ChannelSink(
        val channel: Int,
        val track: AudioTrack,
        val sampleRate: Int,
        val channelCount: Int,
        val pcmFilter: ((ByteArray, Int, Int, Int, Int) -> Unit)?
    ) {
        val queue = LinkedBlockingQueue<ByteArray>(MAX_QUEUED_CHUNKS)
        val active = AtomicBoolean(true)
        private var playbackStarted = channel != Channel.ID_AUD
        private var prebufferedBytes = 0
        private val startThresholdBytes = if (channel == Channel.ID_AUD) {
            (sampleRate * channelCount * 2 * 60) / 1000
        } else {
            0
        }
        val worker = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
            while (active.get()) {
                val pcm = try {
                    queue.take()
                } catch (_: InterruptedException) {
                    break
                }
                if (!active.get()) break
                runCatching {
                    pcmFilter?.invoke(pcm, 0, pcm.size, sampleRate, channelCount)
                    val written = track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                    if (!playbackStarted && written > 0) {
                        prebufferedBytes += written
                        if (prebufferedBytes >= startThresholdBytes) {
                            track.play()
                            playbackStarted = true
                        }
                    }
                }.onFailure { err ->
                    if (active.get()) {
                        AppLog.w("AndroidAutoAudioPipeline: write error ch=$channel: ${err.message}")
                    }
                }
            }
        }, "OpenDrive-AA-Audio-$channel").apply {
            isDaemon = true
            start()
        }

        fun enqueue(data: ByteArray, offset: Int, length: Int) {
            if (!active.get() || length <= 0) return
            val copy = data.copyOfRange(offset, offset + length)
            while (!queue.offer(copy) && active.get()) {
                queue.poll()
            }
        }

        fun close() {
            if (!active.compareAndSet(true, false)) return
            queue.clear()
            runCatching { track.pause() }
            runCatching { track.flush() }
            worker.interrupt()
            runCatching { worker.join(250L) }
            runCatching { track.release() }
        }
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val sinks = ConcurrentHashMap<Int, ChannelSink>()
    private val focusLock = Any()
    private var focusRequest: AudioFocusRequest? = null

    private val micRunning = AtomicBoolean(false)
    private var micThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    fun requestAudioFocus(gainType: Int = AudioManager.AUDIOFOCUS_GAIN) {
        if (!focusEnabled) return
        synchronized(focusLock) {
            abandonAudioFocusLocked()
            val usage = if (gainType == AudioManager.AUDIOFOCUS_GAIN) {
                AudioAttributes.USAGE_MEDIA
            } else {
                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
            }
            val contentType = if (gainType == AudioManager.AUDIOFOCUS_GAIN) {
                AudioAttributes.CONTENT_TYPE_MUSIC
            } else {
                AudioAttributes.CONTENT_TYPE_SPEECH
            }
            val req = AudioFocusRequest.Builder(gainType)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(contentType)
                        .build()
                )
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener { change ->
                    AppLog.i("AndroidAutoAudioPipeline: audio focus change=$change")
                }
                .build()
            val res = runCatching { audioManager.requestAudioFocus(req) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            if (res != AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
                focusRequest = req
            }
        }
    }

    fun abandonAudioFocus() {
        synchronized(focusLock) {
            abandonAudioFocusLocked()
        }
    }

    private fun abandonAudioFocusLocked() {
        val req = focusRequest ?: return
        focusRequest = null
        runCatching { audioManager.abandonAudioFocusRequest(req) }
    }

    @Synchronized
    fun startTrack(channel: Int) {
        if (sinks.containsKey(channel)) return
        val (sampleRate, channelMask, defaultUsage, defaultContentType) = when (channel) {
            Channel.ID_AUD -> Quad(
                48000,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioAttributes.USAGE_MEDIA,
                AudioAttributes.CONTENT_TYPE_MUSIC
            )
            Channel.ID_AU1 -> Quad(
                16000,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                AudioAttributes.CONTENT_TYPE_SPEECH
            )
            else -> Quad(
                16000,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                AudioAttributes.CONTENT_TYPE_SONIFICATION
            )
        }
        // When AA Headunit Server runs on the same device (127.0.0.1), gearhead registers an
        // AudioPolicy capturing USAGE_MEDIA / USAGE_ASSISTANCE_NAVIGATION_GUIDANCE / USAGE_ASSISTANT
        // back into REMOTE_SUBMIX. USAGE_UNKNOWN stays on STRATEGY_MEDIA (STREAM_MUSIC) without
        // matching gearhead's AudioMix, letting audio play out of Speaker / Bluetooth.
        val usage = if (bypassSameDeviceLoopbackMix) AudioAttributes.USAGE_UNKNOWN else defaultUsage
        val contentType = if (bypassSameDeviceLoopbackMix) AudioAttributes.CONTENT_TYPE_UNKNOWN else defaultContentType
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(8192)
        val channelCount = if (channelMask == AudioFormat.CHANNEL_OUT_STEREO) 2 else 1
        val targetBuf = if (channel == Channel.ID_AUD) {
            maxOf(minBuf * 3, sampleRate * channelCount * 2 * 220 / 1000)
        } else {
            minBuf * 2
        }
        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(contentType)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(targetBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (channel != Channel.ID_AUD) {
                track.play()
            }
            val filter = if (channel == Channel.ID_AUD) mediaPcmFilterFactory?.invoke() else null
            sinks[channel] = ChannelSink(channel, track, sampleRate, channelCount, filter)
            AppLog.i(
                "AndroidAutoAudioPipeline: AudioTrack started ch=$channel rate=$sampleRate chCount=$channelCount " +
                    "usage=$usage loopbackBypass=$bypassSameDeviceLoopbackMix buf=$targetBuf"
            )
        }.onFailure { err ->
            AppLog.e("AndroidAutoAudioPipeline: failed to start track on ch=$channel", err)
        }
    }

    fun writePcm(channel: Int, data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        val sink = sinks[channel] ?: run {
            startTrack(channel)
            sinks[channel]
        } ?: return
        sink.enqueue(data, offset, length)
    }

    fun stopTrack(channel: Int) {
        sinks.remove(channel)?.close()
    }

    @SuppressLint("MissingPermission")
    fun startMicrophone(onChunk: (timestampUs: Long, pcm: ByteArray, length: Int) -> Unit): Boolean {
        stopMicrophone()
        val rates = listOf(MicCaptureFormat.SAMPLE_RATE_HZ, MicCaptureFormat.FALLBACK_SAMPLE_RATE_HZ)
        var chosenRecord: AudioRecord? = null
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT
        )
        for (rate in rates) {
            val minBuf = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) continue
            val chunkBytes = if (rate == MicCaptureFormat.SAMPLE_RATE_HZ) {
                MicCaptureFormat.CHUNK_BYTES
            } else {
                (rate / 100) * 2 * 2
            }
            val bufferSize = maxOf(minBuf, chunkBytes * 4)
            for (source in sources) {
                val record = try {
                    AudioRecord(
                        source,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize
                    )
                } catch (e: Throwable) {
                    AppLog.e("AndroidAutoAudioPipeline: failed to create AudioRecord rate=$rate src=$source", e)
                    null
                }
                if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                    val started = runCatching { record.startRecording() }.isSuccess
                    if (started) {
                        chosenRecord = record
                        break
                    }
                }
                runCatching { record?.release() }
            }
            if (chosenRecord != null) break
        }
        val record = chosenRecord ?: return false
        audioRecord = record
        micRunning.set(true)
        micThread = Thread({
            val chunk = ByteArray(MicCaptureFormat.CHUNK_BYTES)
            while (micRunning.get()) {
                val read = record.read(chunk, 0, chunk.size)
                if (read > 0) {
                    val tsUs = SystemClock.elapsedRealtimeNanos() / 1000L
                    onChunk(tsUs, chunk, read)
                } else if (read < 0) {
                    break
                }
            }
            runCatching { record.stop() }
            runCatching { record.release() }
        }, "OpenDrive-AA-Mic").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stopMicrophone() {
        micRunning.set(false)
        val rec = audioRecord
        runCatching { rec?.stop() }
        val thread = micThread
        if (thread != null && Thread.currentThread() !== thread) {
            runCatching { thread.join(350L) }
            if (thread.isAlive) {
                runCatching { rec?.release() }
            }
        }
        micThread = null
        audioRecord = null
    }

    fun stopAll() {
        stopMicrophone()
        sinks.keys.toList().forEach(::stopTrack)
        abandonAudioFocus()
    }

    private data class Quad(
        val sampleRate: Int,
        val channelMask: Int,
        val usage: Int,
        val contentType: Int
    )

    private companion object {
        const val MAX_QUEUED_CHUNKS = 256
    }
}
