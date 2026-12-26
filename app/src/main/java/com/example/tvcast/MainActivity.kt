package com.example.tvcast

import android.app.Activity
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.*
import android.view.*
import android.widget.*
import androidx.media3.common.*
import androidx.media3.datasource.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import java.util.concurrent.FutureTask

class MainActivity : Activity() {
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var tip: TextView
    private var dlna: Dlna? = null
    private var lock: WifiManager.MulticastLock? = null
    private var uri = ""
    private var idle: CharSequence = ""
    private var triedHls = false
    private var lastBack = 0L

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http))).build()
        view = PlayerView(this).also { it.player = player }
        tip = TextView(this).apply {
            textSize = 22f; gravity = Gravity.CENTER; setTextColor(-1)
            setLineSpacing(0f, 1.5f); setBackgroundResource(R.drawable.bg)
        }
        setContentView(FrameLayout(this).apply { addView(view); addView(tip) })
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                // 有些地址没有后缀，第一次失败后按 HLS 再试一次
                if (!triedHls) { triedHls = true; load(MimeTypes.APPLICATION_M3U8); player.play() }
                else { tip.text = "播放失败：${error.errorCodeName}"; tip.visibility = View.VISIBLE }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        lock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createMulticastLock("dlna").apply { acquire() }
        val name = "电视投屏-${Build.MODEL}"
        dlna = Dlna(name, ::handle).also {
            idle = if (it.start()) android.text.SpannableString("电视投屏\n$name\n手机连接同一 Wi-Fi，在视频 App 中点“投屏”\nIP：${it.ip}").apply {
                setSpan(android.text.style.RelativeSizeSpan(2.4f), 0, 4, 0)
                setSpan(android.text.style.ForegroundColorSpan(0xFF7DD3FC.toInt()), 5, 5 + name.length, 0)
            } else "启动失败，请检查网络后重新打开"
            tip.text = idle
        }
        tip.visibility = View.VISIBLE
    }

    override fun onStop() {
        dlna?.stop(); lock?.release(); player.stop()
        super.onStop()
    }

    override fun onDestroy() { player.release(); super.onDestroy() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val now = SystemClock.elapsedRealtime()
        if (lastBack != 0L && now - lastBack < 2000) finish()
        else { lastBack = now; Toast.makeText(this, "再按一次返回键退出", Toast.LENGTH_SHORT).show() }
    }

    override fun dispatchKeyEvent(e: KeyEvent) =
        (e.keyCode != KeyEvent.KEYCODE_BACK && view.dispatchKeyEvent(e)) || super.dispatchKeyEvent(e)

    private fun load(mime: String? = null) {
        player.setMediaItem(MediaItem.Builder().setUri(uri).setMimeType(mime).build())
        player.prepare()
    }

    /** 网络线程调用，切到主线程执行 */
    private fun handle(action: String, a: Map<String, String>): Map<String, String> {
        val task = FutureTask { execute(action, a) }
        runOnUiThread(task)
        return task.get()
    }

    private fun execute(action: String, a: Map<String, String>): Map<String, String> {
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val pos = time(player.currentPosition)
        val dur = time(player.duration)
        val status = when {
            uri.isEmpty() -> "NO_MEDIA_PRESENT"
            player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED -> "STOPPED"
            player.playbackState == Player.STATE_BUFFERING -> "TRANSITIONING"
            player.playWhenReady -> "PLAYING"
            else -> "PAUSED_PLAYBACK"
        }
        when (action) {
            "SetAVTransportURI" -> { uri = a["CurrentURI"].orEmpty(); triedHls = false; load(); tip.visibility = View.GONE }
            "Play" -> {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                player.play(); tip.visibility = View.GONE
            }
            "Pause" -> player.pause()
            "Stop" -> { player.stop(); player.seekTo(0); tip.text = idle; tip.visibility = View.VISIBLE }
            "Seek" -> if (a["Unit"]?.endsWith("TIME") == true) {
                val s = a["Target"].orEmpty().split(":").fold(0.0) { t, p -> t * 60 + (p.toDoubleOrNull() ?: 0.0) }
                player.seekTo((s * 1000).toLong())
            }
            "SetVolume" -> a["DesiredVolume"]?.toIntOrNull()?.let {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, it.coerceIn(0, 100) * max / 100, 0)
            }
            "SetMute" -> player.volume = if (a["DesiredMute"] in listOf("1", "true")) 0f else 1f
            "GetVolume" -> return mapOf("CurrentVolume" to "${audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max}")
            "GetMute" -> return mapOf("CurrentMute" to if (player.volume == 0f) "1" else "0")
            "GetTransportInfo" -> return mapOf("CurrentTransportState" to status, "CurrentTransportStatus" to "OK", "CurrentSpeed" to "1")
            "GetPositionInfo" -> return mapOf("Track" to "1", "TrackDuration" to dur, "TrackMetaData" to "",
                "TrackURI" to uri, "RelTime" to pos, "AbsTime" to pos, "RelCount" to "0", "AbsCount" to "0")
            "GetMediaInfo" -> return mapOf("NrTracks" to "1", "MediaDuration" to dur, "CurrentURI" to uri, "CurrentURIMetaData" to "")
            "GetProtocolInfo" -> return mapOf("Source" to "", "Sink" to
                listOf("video/mp4", "video/x-flv", "video/x-matroska", "application/vnd.apple.mpegurl", "application/dash+xml", "audio/mpeg")
                    .joinToString(",") { "http-get:*:$it:*" })
        }
        return emptyMap()
    }

    private fun time(ms: Long): String {
        val s = if (ms < 0) 0 else ms / 1000
        return "%02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
    }
}
