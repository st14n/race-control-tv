package fr.groggy.racecontrol.tv.ui.channel.playback

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Diagnostics for the radio-sync bench: writes the audio the acoustic sync sees (F1's and the radio's) to
 * files, 16 kHz stereo 16-bit, with an index of elapsed-realtime stamps, so both can be lined up offline
 * exactly as the app saw them. Passes everything on to [delegate]. Stops itself after [maxSeconds].
 */
internal class PcmDump(
    context: Context,
    private val name: String,
    private val delegate: TeeAudioProcessor.AudioBufferSink,
    private val maxSeconds: Int = 45 * 60
) : TeeAudioProcessor.AudioBufferSink {

    private val dir = File(context.getExternalFilesDir(null), "pcm-dump").apply { mkdirs() }
    private var out: BufferedOutputStream? = null
    private var index: java.io.Writer? = null
    private var inRate = 0
    private var inChannels = 0
    private var encoding = C.ENCODING_INVALID
    private var phase = 0
    private var accL = 0
    private var accR = 0
    private var framesOut = 0L
    private var stopped = false
    private var writes = 0

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        delegate.flush(sampleRateHz, channelCount, encoding)
        inRate = sampleRateHz
        inChannels = channelCount
        this.encoding = encoding
        phase = 0; accL = 0; accR = 0
        if (stopped) return
        runCatching {
            if (out == null) {
                val stamp = System.currentTimeMillis()
                out = BufferedOutputStream(FileOutputStream(File(dir, "$name-$stamp.pcm")), 1 shl 16)
                index = File(dir, "$name-$stamp.idx").bufferedWriter()
                Log.i(TAG, "PCM dump $name started in ${dir.path} (16 kHz stereo s16le)")
            }
            index?.write("format elapsedMs=${SystemClock.elapsedRealtime()} wallMs=${System.currentTimeMillis()} " +
                "inRate=$sampleRateHz inChannels=$channelCount encoding=$encoding framesOut=$framesOut\n")
        }
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        delegate.handleBuffer(buffer.duplicate())
        if (stopped || encoding != C.ENCODING_PCM_16BIT || inRate <= 0 || inChannels <= 0) return
        val o = out ?: return
        runCatching {
            val b = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val factor = (inRate / TARGET_RATE).coerceAtLeast(1)
            val frames = b.remaining() / (2 * inChannels)
            val chunk = ByteArray(frames / factor * 4 + 4)
            var n = 0
            for (f in 0 until frames) {
                val base = b.position() + f * 2 * inChannels
                val l = b.getShort(base).toInt()
                val r = if (inChannels > 1) b.getShort(base + 2).toInt() else l
                accL += l; accR += r; phase++
                if (phase == factor) {
                    val ol = accL / factor; val orr = accR / factor
                    chunk[n++] = ol.toByte(); chunk[n++] = (ol shr 8).toByte()
                    chunk[n++] = orr.toByte(); chunk[n++] = (orr shr 8).toByte()
                    phase = 0; accL = 0; accR = 0
                }
            }
            o.write(chunk, 0, n)
            framesOut += n / 4
            index?.write("${SystemClock.elapsedRealtime()} $framesOut\n")
            if (framesOut > maxSeconds.toLong() * TARGET_RATE) stop()
        }.onFailure { stop() }
    }

    private fun stop() {
        if (stopped) return
        stopped = true
        runCatching { out?.close(); index?.close() }
        Log.i(TAG, "PCM dump $name stopped after ${framesOut / TARGET_RATE} s")
    }

    companion object {
        private const val TAG = "PcmDump"
        private const val TARGET_RATE = 16_000
        /** Diagnostic builds only: -Pf1.pcmDump=true */
        val ENABLED: Boolean get() = fr.groggy.racecontrol.tv.BuildConfig.PCM_DUMP
    }
}
