package com.joy.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

class MusicService : Service() {

    companion object {
        const val ACTION_PLAY_PAUSE = "com.joy.music.PLAY_PAUSE"
        const val ACTION_NEXT = "com.joy.music.NEXT"
        const val ACTION_PREV = "com.joy.music.PREV"
        const val ACTION_STOP = "com.joy.music.STOP"
        private const val CHANNEL_ID = "music_player_channel"
        private const val NOTIF_ID = 2026
        private const val PAUSE_TIMEOUT_MS = 10 * 60 * 1000L // 10 minutes
        private const val PREFS_NAME = "music_prefs"
        private const val KEY_LAST_ID = "last_song_id"
        private const val KEY_LAST_POS = "last_song_pos"
    }

    inner class LocalBinder : Binder() {
        fun getService(): MusicService = this@MusicService
    }

    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var noisyReceiverRegistered = false

    private val audioManager by lazy {
        getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    private var focusRequest: AudioFocusRequest? = null

    var playlist: List<Song> = emptyList()
    var currentIndex: Int = -1
    var isShuffle: Boolean = false
    var repeatMode: Int = 0 // 0 = off, 1 = all, 2 = one
    var playbackSpeed: Float = 1.0f

    // Built-in optional sleep timer (in seconds remaining, 0 = off)
    var sleepSecondsLeft: Int = 0
        private set

    var onStateChanged: (() -> Unit)? = null

    // Auto-dismiss notification after 10 minutes of pause
    private val autoDismissRunnable = Runnable {
        if (!isPlaying()) {
            saveLastState()
            abandonAudioFocus()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            onStateChanged?.invoke()
        }
    }

    private val sleepTickRunnable = object : Runnable {
        override fun run() {
            if (sleepSecondsLeft > 0) {
                sleepSecondsLeft--
                if (sleepSecondsLeft <= 0) {
                    sleepSecondsLeft = 0
                    pauseIfPlaying()
                    onStateChanged?.invoke()
                } else {
                    onStateChanged?.invoke()
                    handler.postDelayed(this, 1000L)
                }
            }
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                pauseIfPlaying()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                try { player?.setVolume(0.25f, 0.25f) } catch (_: Exception) {}
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try { player?.setVolume(1.0f, 1.0f) } catch (_: Exception) {}
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pauseIfPlaying()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!noisyReceiverRegistered) {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            registerReceiver(noisyReceiver, filter)
            noisyReceiverRegistered = true
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> togglePlayPause()
            ACTION_NEXT -> playNext(fromUser = true)
            ACTION_PREV -> playPrevious()
            ACTION_STOP -> {
                saveLastState()
                cancelSleepTimer()
                handler.removeCallbacks(autoDismissRunnable)
                stopPlayback()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    fun currentSong(): Song? =
        if (currentIndex in playlist.indices) playlist[currentIndex] else null

    fun isPlaying(): Boolean = try {
        player?.isPlaying == true
    } catch (_: Exception) {
        false
    }

    fun currentPositionMs(): Int = try {
        player?.currentPosition ?: 0
    } catch (_: Exception) {
        0
    }

    fun durationMs(): Int = try {
        player?.duration ?: 0
    } catch (_: Exception) {
        0
    }

    fun seekTo(ms: Int) {
        try {
            player?.seekTo(ms)
            saveLastState()
        } catch (_: Exception) {
        }
    }

    fun setSpeed(speed: Float) {
        playbackSpeed = speed
        try {
            player?.let {
                if (it.isPlaying) {
                    it.playbackParams = PlaybackParams().setSpeed(speed)
                }
            }
        } catch (_: Exception) {
        }
    }

    fun cycleSleepTimer() {
        handler.removeCallbacks(sleepTickRunnable)
        sleepSecondsLeft = when {
            sleepSecondsLeft <= 0 -> 15 * 60
            sleepSecondsLeft <= 15 * 60 -> 30 * 60
            sleepSecondsLeft <= 30 * 60 -> 45 * 60
            sleepSecondsLeft <= 45 * 60 -> 60 * 60
            else -> 0
        }
        if (sleepSecondsLeft > 0) {
            handler.postDelayed(sleepTickRunnable, 1000L)
        }
        onStateChanged?.invoke()
    }

    fun cancelSleepTimer() {
        handler.removeCallbacks(sleepTickRunnable)
        sleepSecondsLeft = 0
        onStateChanged?.invoke()
    }

    fun restoreLastSongIfIdle() {
        if (player != null || playlist.isEmpty()) return
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastId = prefs.getLong(KEY_LAST_ID, -1L)
        val lastPos = prefs.getInt(KEY_LAST_POS, 0)
        if (lastId == -1L) return
        val idx = playlist.indexOfFirst { it.id == lastId }
        if (idx >= 0) {
            prepareSongOnly(idx, lastPos)
        }
    }

    private fun prepareSongOnly(index: Int, seekMs: Int) {
        if (index !in playlist.indices) return
        currentIndex = index
        val song = playlist[index]
        try {
            player?.release()
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setDataSource(applicationContext, song.uri)
                prepare()
                if (seekMs > 0 && seekMs < duration) {
                    seekTo(seekMs)
                }
                setOnCompletionListener {
                    playNext(fromUser = false)
                }
            }
            onStateChanged?.invoke()
        } catch (_: Exception) {
        }
    }

    fun playSong(index: Int, seekMs: Int = 0) {
        if (index !in playlist.indices) return
        currentIndex = index
        val song = playlist[index]
        handler.removeCallbacks(autoDismissRunnable)

        try {
            player?.release()
            requestAudioFocus()
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setDataSource(applicationContext, song.uri)
                prepare()
                if (seekMs > 0 && seekMs < duration) {
                    seekTo(seekMs)
                }
                if (playbackSpeed != 1.0f) {
                    try {
                        playbackParams = PlaybackParams().setSpeed(playbackSpeed)
                    } catch (_: Exception) {
                    }
                }
                setOnCompletionListener {
                    playNext(fromUser = false)
                }
                start()
            }
            saveLastState()
            showNotification(song)
            onStateChanged?.invoke()
        } catch (_: Exception) {
        }
    }

    fun togglePlayPause() {
        val p = player
        if (p == null) {
            if (currentIndex in playlist.indices) {
                playSong(currentIndex)
            } else if (playlist.isNotEmpty()) {
                playSong(0)
            }
            return
        }
        try {
            if (p.isPlaying) {
                p.pause()
                saveLastState()
                schedulePauseTimeout()
            } else {
                handler.removeCallbacks(autoDismissRunnable)
                requestAudioFocus()
                p.setVolume(1.0f, 1.0f)
                p.start()
                if (playbackSpeed != 1.0f) {
                    try {
                        p.playbackParams = PlaybackParams().setSpeed(playbackSpeed)
                    } catch (_: Exception) {
                    }
                }
            }
            currentSong()?.let { showNotification(it) }
            onStateChanged?.invoke()
        } catch (_: Exception) {
        }
    }

    private fun pauseIfPlaying() {
        val p = player ?: return
        try {
            if (p.isPlaying) {
                p.pause()
                saveLastState()
                schedulePauseTimeout()
                currentSong()?.let { showNotification(it) }
                onStateChanged?.invoke()
            }
        } catch (_: Exception) {
        }
    }

    private fun schedulePauseTimeout() {
        handler.removeCallbacks(autoDismissRunnable)
        handler.postDelayed(autoDismissRunnable, PAUSE_TIMEOUT_MS)
    }

    fun playNext(fromUser: Boolean) {
        if (playlist.isEmpty()) return
        if (!fromUser && repeatMode == 2 && currentIndex in playlist.indices) {
            playSong(currentIndex)
            return
        }
        val nextIdx = if (isShuffle && playlist.size > 1) {
            var r = (playlist.indices).random()
            while (r == currentIndex) r = (playlist.indices).random()
            r
        } else {
            val candidate = currentIndex + 1
            if (candidate < playlist.size) candidate
            else if (repeatMode == 1 || fromUser) 0
            else {
                saveLastState()
                schedulePauseTimeout()
                currentSong()?.let { showNotification(it) }
                onStateChanged?.invoke()
                return
            }
        }
        playSong(nextIdx)
    }

    fun playPrevious() {
        if (playlist.isEmpty()) return
        if (currentPositionMs() > 3000) {
            seekTo(0)
            return
        }
        val prevIdx = if (currentIndex - 1 >= 0) currentIndex - 1 else playlist.lastIndex
        playSong(prevIdx)
    }

    private fun requestAudioFocus() {
        val attrs = AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        focusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private fun saveLastState() {
        val song = currentSong() ?: return
        val pos = currentPositionMs()
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_ID, song.id)
            .putInt(KEY_LAST_POS, pos)
            .apply()
    }

    private fun stopPlayback() {
        try {
            player?.stop()
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        abandonAudioFocus()
        onStateChanged?.invoke()
    }

    private fun showNotification(song: Song) {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Music Player",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(ch)

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val prevIntent = PendingIntent.getService(
            this, 1,
            Intent(this, MusicService::class.java).setAction(ACTION_PREV),
            PendingIntent.FLAG_IMMUTABLE
        )
        val playIntent = PendingIntent.getService(
            this, 2,
            Intent(this, MusicService::class.java).setAction(ACTION_PLAY_PAUSE),
            PendingIntent.FLAG_IMMUTABLE
        )
        val nextIntent = PendingIntent.getService(
            this, 3,
            Intent(this, MusicService::class.java).setAction(ACTION_NEXT),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 4,
            Intent(this, MusicService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )

        val playing = isPlaying()
        val playLabel = if (playing) "Pause" else "Play"
        val statusText = if (playing) song.artist else "${song.artist} • পজড (১০ মি. পর বন্ধ হবে)"

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(song.title)
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "Prev", prevIntent).build())
            .addAction(Notification.Action.Builder(null, playLabel, playIntent).build())
            .addAction(Notification.Action.Builder(null, "Next", nextIntent).build())
            .addAction(Notification.Action.Builder(null, "✕", stopIntent).build())
            .setOngoing(playing)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        saveLastState()
        handler.removeCallbacks(autoDismissRunnable)
        handler.removeCallbacks(sleepTickRunnable)
        if (noisyReceiverRegistered) {
            try { unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
            noisyReceiverRegistered = false
        }
        stopPlayback()
        super.onDestroy()
    }
}
