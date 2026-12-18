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
import android.view.KeyEvent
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
    val upNextQueue: MutableList<Song> = ArrayList()
    var currentIndex: Int = -1
    var isShuffle: Boolean = false
    var repeatMode: Int = 0 // 0 = off, 1 = all, 2 = one
    var playbackSpeed: Float = 1.0f

    private var fadeRunnable: Runnable? = null
    private var isDucked = false
    private var headsetClickCount = 0
    private val headsetClickRunnable = Runnable {
        val count = headsetClickCount
        headsetClickCount = 0
        when (count) {
            1 -> togglePlayPause()
            2 -> playNext(fromUser = true)
            else -> if (count >= 3) playPrevious()
        }
    }
    private val saveProgressRunnable = object : Runnable {
        override fun run() {
            if (isPlaying()) {
                saveLastState()
                handler.postDelayed(this, 3000L)
            }
        }
    }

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
                isDucked = true
                fadeVolume(1.0f, 0.25f, 120L)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                isDucked = false
                fadeVolume(0.25f, 1.0f, 180L)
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
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val ke = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (ke != null && ke.action == KeyEvent.ACTION_DOWN) {
                        when (ke.keyCode) {
                            KeyEvent.KEYCODE_HEADSETHOOK,
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                                if (ke.repeatCount == 0) {
                                    headsetClickCount++
                                    handler.removeCallbacks(headsetClickRunnable)
                                    handler.postDelayed(headsetClickRunnable, 360L)
                                }
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                                playNext(fromUser = true)
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                                playPrevious()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                                if (!isPlaying()) togglePlayPause()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                                if (isPlaying()) togglePlayPause()
                                return true
                            }
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }
                override fun onPlay() { if (!isPlaying()) togglePlayPause() }
                override fun onPause() { if (isPlaying()) togglePlayPause() }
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

    private fun cancelFade() {
        fadeRunnable?.let { handler.removeCallbacks(it) }
        fadeRunnable = null
    }

    private fun fadeVolume(fromVol: Float, toVol: Float, durationMs: Long, onDone: (() -> Unit)? = null) {
        cancelFade()
        val p = player
        if (p == null) {
            onDone?.invoke()
            return
        }
        val steps = (durationMs / 25L).coerceAtLeast(1).toInt()
        var currentStep = 0
        try { p.setVolume(fromVol, fromVol) } catch (_: Exception) {}
        val r = object : Runnable {
            override fun run() {
                val mp = player ?: run {
                    onDone?.invoke()
                    return
                }
                currentStep++
                val frac = (currentStep.toFloat() / steps).coerceIn(0f, 1f)
                val v = fromVol + (toVol - fromVol) * frac
                try { mp.setVolume(v, v) } catch (_: Exception) {}
                if (currentStep < steps) {
                    handler.postDelayed(this, 25L)
                } else {
                    fadeRunnable = null
                    onDone?.invoke()
                }
            }
        }
        fadeRunnable = r
        handler.post(r)
    }

    private fun startProgressSaver() {
        handler.removeCallbacks(saveProgressRunnable)
        handler.postDelayed(saveProgressRunnable, 3000L)
    }

    fun playNextInQueue(song: Song) {
        upNextQueue.removeAll { it.id == song.id }
        upNextQueue.add(0, song)
        notifyStateChanged()
    }

    fun addToQueue(song: Song) {
        upNextQueue.removeAll { it.id == song.id }
        upNextQueue.add(song)
        notifyStateChanged()
    }

    fun removeFromQueue(index: Int) {
        if (index in upNextQueue.indices) {
            upNextQueue.removeAt(index)
            notifyStateChanged()
        }
    }

    fun clearQueue() {
        upNextQueue.clear()
        notifyStateChanged()
    }

    fun playFromQueue(index: Int) {
        if (index !in upNextQueue.indices) return
        val song = upNextQueue.removeAt(index)
        val idxInPl = playlist.indexOfFirst { it.id == song.id }
        if (idxInPl >= 0) {
            playSong(idxInPl)
        } else {
            val mut = playlist.toMutableList()
            mut.add(song)
            playlist = mut
            playSong(mut.lastIndex)
        }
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
                setVolume(0f, 0f)
                setOnCompletionListener {
                    playNext(fromUser = false)
                }
                start()
            }
            fadeVolume(0f, if (isDucked) 0.25f else 1.0f, 240L)
            startProgressSaver()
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
                handler.removeCallbacks(saveProgressRunnable)
                fadeVolume(if (isDucked) 0.25f else 1.0f, 0f, 180L) {
                    try {
                        p.pause()
                        p.setVolume(1.0f, 1.0f)
                    } catch (_: Exception) {}
                    saveLastState()
                    schedulePauseTimeout()
                    updateMediaSessionState()
                    currentSong()?.let { showNotification(it) }
                    notifyStateChanged()
                }
                return
            } else {
                handler.removeCallbacks(autoDismissRunnable)
                requestAudioFocus()
                p.setVolume(0f, 0f)
                p.start()
                if (playbackSpeed != 1.0f) {
                    try {
                        p.playbackParams = PlaybackParams().setSpeed(playbackSpeed)
                    } catch (_: Exception) {
                    }
                }
                fadeVolume(0f, if (isDucked) 0.25f else 1.0f, 220L)
                startProgressSaver()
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
        if (!fromUser && repeatMode == 2 && currentIndex in playlist.indices) {
            playSong(currentIndex)
            return
        }
        if (upNextQueue.isNotEmpty()) {
            playFromQueue(0)
            return
        }
        if (playlist.isEmpty()) return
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
        cancelFade()
        handler.removeCallbacks(saveProgressRunnable)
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
        cancelFade()
        handler.removeCallbacks(saveProgressRunnable)
        handler.removeCallbacks(headsetClickRunnable)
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
