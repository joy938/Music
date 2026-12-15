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
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

class MusicService : Service() {

    companion object {
        const val ACTION_PLAY_PAUSE = "com.joy.music.PLAY_PAUSE"
        const val ACTION_NEXT = "com.joy.music.NEXT"
        const val ACTION_PREV = "com.joy.music.PREV"
        const val ACTION_STOP = "com.joy.music.STOP"
        private const val CHANNEL_ID = "music_player_lock_ch"
        private const val NOTIF_ID = 2026
        private const val PAUSE_TIMEOUT_MS = 10 * 60 * 1000L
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
    private var mediaSession: MediaSession? = null

    private val audioManager by lazy {
        getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    private var focusRequest: AudioFocusRequest? = null

    var playlist: List<Song> = emptyList()
    var currentIndex: Int = -1
    var isShuffle: Boolean = false
    var repeatMode: Int = 0 // 0 = off, 1 = all, 2 = one
    var playbackSpeed: Float = 1.0f

    var sleepSecondsLeft: Int = 0
        private set

    var onStateChanged: (() -> Unit)? = null

    private val autoDismissRunnable = Runnable {
        if (!isPlaying()) {
            saveLastState()
            abandonAudioFocus()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            notifyStateChanged()
        }
    }

    private val sleepTickRunnable = object : Runnable {
        override fun run() {
            if (sleepSecondsLeft > 0) {
                sleepSecondsLeft--
                if (sleepSecondsLeft <= 0) {
                    sleepSecondsLeft = 0
                    pauseIfPlaying()
                    notifyStateChanged()
                } else {
                    notifyStateChanged()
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
        mediaSession = MediaSession(this, "JoyMusicSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { togglePlayPause() }
                override fun onPause() { togglePlayPause() }
                override fun onSkipToNext() { playNext(fromUser = true) }
                override fun onSkipToPrevious() { playPrevious() }
                override fun onSeekTo(pos: Long) { seekTo(pos.toInt()) }
                override fun onStop() {
                    saveLastState()
                    stopPlayback()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            })
            isActive = true
        }
    }

    private fun notifyStateChanged() {
        onStateChanged?.invoke()
        MusicWidgetProvider.updateAll(this, currentSong(), isPlaying())
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val act = intent?.action
        if ((act == ACTION_PLAY_PAUSE || act == ACTION_NEXT || act == ACTION_PREV) && playlist.isEmpty()) {
            playlist = SongLoader.loadAll(this)
            restoreLastSongIfIdle()
            if (playlist.isEmpty()) {
                showNotification(Song(0L, "Music", "কোনো গান নেই", 0L, 0L, android.net.Uri.EMPTY))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        when (act) {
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
            updateMediaSessionState()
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
            updateMediaSessionState()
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
        notifyStateChanged()
    }

    fun cancelSleepTimer() {
        handler.removeCallbacks(sleepTickRunnable)
        sleepSecondsLeft = 0
        notifyStateChanged()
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
                setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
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
            updateMediaSessionMetadata(song)
            updateMediaSessionState()
            notifyStateChanged()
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
                setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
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
            updateMediaSessionMetadata(song)
            updateMediaSessionState()
            showNotification(song)
            notifyStateChanged()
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
            updateMediaSessionState()
            currentSong()?.let { showNotification(it) }
            notifyStateChanged()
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
                updateMediaSessionState()
                currentSong()?.let { showNotification(it) }
                notifyStateChanged()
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
                updateMediaSessionState()
                currentSong()?.let { showNotification(it) }
                notifyStateChanged()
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
        updateMediaSessionState()
        notifyStateChanged()
    }

    private fun updateMediaSessionMetadata(song: Song) {
        mediaSession?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, song.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, song.artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, song.durationMs)
                .build()
        )
    }

    private fun updateMediaSessionState() {
        val playing = isPlaying()
        val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP
        mediaSession?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(state, currentPositionMs().toLong(), if (playing) playbackSpeed else 0f)
                .build()
        )
    }

    private fun showNotification(song: Song) {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Music Player",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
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
        val playIcon = if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playLabel = if (playing) "Pause" else "Play"
        val statusText = if (playing) song.artist else "${song.artist} • পজড"

        val style = Notification.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)
        mediaSession?.let { style.setMediaSession(it.sessionToken) }

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(song.title)
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openIntent)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setStyle(style)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous, "Prev", prevIntent).build())
            .addAction(Notification.Action.Builder(playIcon, playLabel, playIntent).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_next, "Next", nextIntent).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent).build())
            .setOngoing(playing)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        MusicWidgetProvider.updateAll(this, null, false)
        saveLastState()
        handler.removeCallbacks(autoDismissRunnable)
        handler.removeCallbacks(sleepTickRunnable)
        if (noisyReceiverRegistered) {
            try { unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
            noisyReceiverRegistered = false
        }
        stopPlayback()
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }
}
