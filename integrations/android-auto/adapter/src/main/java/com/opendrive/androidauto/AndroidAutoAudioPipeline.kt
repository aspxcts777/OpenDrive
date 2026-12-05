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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles Android Auto multi-channel PCM audio playback (Media 48kHz stereo, Speech/Guidance
 * 16kHz mono, System 16kHz mono), Android AudioFocus negotiation, and 16kHz mono microphone
 * capture uplink.
 */
class AndroidAutoAudioPipeline(
    context: Context,
    private val focusEnabled: Boolean = true
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val tracks = ConcurrentHashMap<Int, AudioTrack>()
    private var focusRequest: AudioFocusRequest? = null

    private val micRunning = AtomicBoolean(false)
    private var micThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    fun requestAudioFocus(gainType: Int = AudioManager.AUDIOFOCUS_GAIN) {
        if (!focusEnabled) return
        abandonAudioFocus()
        val req = AudioFocusRequest.Builder(gainType)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = req
        audioManager.requestAudioFocus(req)
    }

    fun abandonAudioFocus() {
        val req = focusRequest ?: return
        focusRequest = null
        runCatching { audioManager.abandonAudioFocusRequest(req) }
    }

    fun startTrack(channel: Int) {
        if (tracks.containsKey(channel)) return
        val (sampleRate, channelMask, usage, contentType) = when (channel) {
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
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(8192)
        val channelCount = if (channelMask == AudioFormat.CHANNEL_OUT_STEREO) 2 else 1
        val targetBuf = if (channel == Channel.ID_AUD) {
            maxOf(minBuf * 4, sampleRate * channelCount * 2 * 300 / 1000)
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
            track.play()
            tracks[channel] = track
        }.onFailure { err ->
            AppLog.e("AndroidAutoAudioPipeline: failed to start track on ch=$channel", err)
        }
    }

    fun writePcm(channel: Int, data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        val track = tracks[channel] ?: run {
            startTrack(channel)
            tracks[channel]
        } ?: return
        runCatching {
            track.write(data, offset, length)
        }.onFailure { err ->
            AppLog.w("AndroidAutoAudioPipeline: write error ch=$channel: ${err.message}")
        }
    }

    fun stopTrack(channel: Int) {
        val track = tracks.remove(channel) ?: return
        runCatching {
            track.pause()
            track.flush()
            track.release()
        }
    }

    @SuppressLint("MissingPermission")
    fun startMicrophone(onChunk: (timestampUs: Long, pcm: ByteArray, length: Int) -> Unit): Boolean {
        stopMicrophone()
        val minBuf = AudioRecord.getMinBufferSize(
            MicCaptureFormat.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return false
        val bufferSize = maxOf(minBuf, MicCaptureFormat.CHUNK_BYTES * 4)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MicCaptureFormat.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (e: Throwable) {
            AppLog.e("AndroidAutoAudioPipeline: failed to create AudioRecord", e)
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        audioRecord = record
        micRunning.set(true)
        micThread = Thread({
            val chunk = ByteArray(MicCaptureFormat.CHUNK_BYTES)
            runCatching { record.startRecording() }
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
        runCatching { audioRecord?.stop() }
        audioRecord = null
        micThread?.join(250)
        micThread = null
    }

    fun stopAll() {
        stopMicrophone()
        tracks.keys.toList().forEach(::stopTrack)
        abandonAudioFocus()
    }

    private data class Quad(
        val sampleRate: Int,
        val channelMask: Int,
        val usage: Int,
        val contentType: Int
    )
}
