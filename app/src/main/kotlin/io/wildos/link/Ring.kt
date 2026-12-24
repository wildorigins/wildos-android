package io.wildos.link

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log

/** Rings this phone as an alarm does, through silent and Do not disturb. */
object Ring {
    private var player: MediaPlayer? = null
    private var volume = -1
    private val limit = Runnable { stop() }
    private val audio get() = Link.context.getSystemService(AudioManager::class.java)

    fun start(from: String) = Link.main.post {
        end()
        Notices.show(
            Notices.RING,
            // Any touch stops it: the button is folded away once the banner has gone.
            Notices.button(R.string.stop, ActionReceiver.STOP_RING, Notices.RING).let {
                Notices.builder(Notices.CHANNEL_RING, Link.context.getString(R.string.ringing, from), Link.context.getString(R.string.ringing_stop))
                    .setGroup("ring").addAction(it).setContentIntent(it.actionIntent).setDeleteIntent(it.actionIntent).build()
            },
        )
        try {
            volume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            val alarm = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            player = MediaPlayer().apply {
                setAudioAttributes(alarm)
                setDataSource(Link.context, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                isLooping = true
                prepare()
                start()
            }
            @Suppress("DEPRECATION")
            Link.context.getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0), alarm)
        } catch (e: Exception) {
            Log.w(Link.TAG, "The phone could not ring", e)
        }
        Link.main.postDelayed(limit, 60_000)
    }.let { }

    fun stop() = Link.main.post(::end).let { }

    private fun end() {
        Link.main.removeCallbacks(limit)
        player?.release()
        player = null
        Link.context.getSystemService(Vibrator::class.java).cancel()
        if (volume >= 0) audio.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0)
        volume = -1
        Notices.manager().cancel(Notices.RING)
    }
}
