package net.shadowscope.bbsterm.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/**
 * Plays the [Mixer] through one AudioTrack (44.1 kHz stereo, the media volume).
 * The output thread only runs while something is playing; after a couple of
 * seconds of silence it pauses and waits, so an idle session costs nothing.
 */
class SoundEngine(onStopped: (Int) -> Unit) {
    val mixer = Mixer(onStopped)
    @Volatile private var running = true
    private val thread = Thread({ loop() }, "bbs-audio-out").apply { isDaemon = true; start() }

    private fun loop() {
        val frames = 1024
        val min = AudioTrack.getMinBufferSize(Pcm.RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(Pcm.RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(min, frames * 4 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: Exception) { return }
        val buf = ShortArray(frames * 2)
        var playing = false
        var quietSince = 0L
        try {
            while (running) {
                if (!mixer.active()) {
                    if (playing) {
                        // keep feeding silence briefly so the tail isn't cut, then stop
                        if (quietSince == 0L) quietSince = System.currentTimeMillis()
                        if (System.currentTimeMillis() - quietSince > 2000) {
                            track.pause(); track.flush(); playing = false
                        }
                    }
                    if (!playing) {
                        synchronized(mixer.lock) {
                            if (running && !mixer.chans.any { it.busy }) mixer.lock.wait(1000)
                        }
                        continue
                    }
                } else quietSince = 0L
                if (!playing) { track.play(); playing = true }
                mixer.mix(buf, frames)
                track.write(buf, 0, buf.size)
            }
        } catch (_: Exception) {
        } finally {
            try { track.stop() } catch (_: Exception) {}
            track.release()
        }
    }

    fun release() {
        running = false
        mixer.flushAll()
        synchronized(mixer.lock) { mixer.lock.notifyAll() }
    }
}
