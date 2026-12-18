package com.joy.music

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.RecoverableSecurityException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.provider.Settings
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity() {

    private companion object {
        const val REQ_PERM = 101
        const val REQ_DEL = 202
    }

    private val allSongs = ArrayList<Song>()
    private val shownSongs = ArrayList<Song>()
    private var sortMode = 0 // 0 = Title, 1 = Newest, 2 = Duration
    private var activeTab = "ALL" // "ALL", "FAV", or "PL:<name>"
    private var pendingDeleteSong: Song? = null

    private var isLightTheme = false
    private fun cPage() = if (isLightTheme) "#F8FAFC" else "#000000"
    private fun cCard() = if (isLightTheme) "#FFFFFF" else "#0D1117"
    private fun cStroke() = if (isLightTheme) "#CBD5E1" else "#21262D"
    private fun cRowStroke() = if (isLightTheme) "#E2E8F0" else "#161B22"
    private fun cActiveBg() = if (isLightTheme) "#ECFDF5" else "#0A221C"
    private fun cText() = if (isLightTheme) "#0F172A" else "#F8FAFC"
    private fun cSubText() = if (isLightTheme) "#475569" else "#94A3B8"
    private fun cMuted() = if (isLightTheme) "#64748B" else "#6E7681"
    private fun cChipBg() = if (isLightTheme) "#E2E8F0" else "#161B22"
    private fun cGreen() = if (isLightTheme) "#059669" else "#34D399"
    private fun cAmber() = if (isLightTheme) "#D97706" else "#FBBF24"

    private fun toggleTheme() {
        getSharedPreferences("theme_prefs", Context.MODE_PRIVATE).edit().putBoolean("is_light", !isLightTheme).apply()
        recreate()
    }

    private lateinit var tvCount: TextView
    private lateinit var btnSort: Button
    private lateinit var btnQueue: Button
    private lateinit var searchBox: EditText
    private lateinit var playlistBar: LinearLayout
    private lateinit var listView: ListView
    private lateinit var tvEmpty: TextView

    private lateinit var ivNowArt: ImageView
    private lateinit var tvNowTitle: TextView
    private lateinit var tvNowArtist: TextView
    private lateinit var btnNowFav: Button
    private lateinit var seekBar: SeekBar
    private lateinit var tvElapsed: TextView
    private lateinit var tvTotal: TextView

    private lateinit var btnShuffle: Button
    private lateinit var btnPrev: Button
    private lateinit var btnRew10: Button
    private lateinit var btnPlayPause: Button
    private lateinit var btnFwd10: Button
    private lateinit var btnNext: Button
    private lateinit var btnRepeat: Button
    private lateinit var btnSpeed: Button
    private lateinit var btnSleep: Button

    private val adapter = SongAdapter()
    private val handler = Handler(Looper.getMainLooper())
    private var isSeeking = false

    private var musicService: MusicService? = null
    private var bound = false

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as MusicService.LocalBinder
            musicService = binder.getService()
            bound = true
            musicService?.onStateChanged = { runOnUiThread { syncPlayerUi() } }
            if (musicService?.playlist?.isEmpty() == true && allSongs.isNotEmpty()) {
                musicService?.playlist = allSongs
                musicService?.restoreLastSongIfIdle()
            }
            syncPlayerUi()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            musicService = null
        }
    }

    private val progressTask = object : Runnable {
        override fun run() {
            val s = musicService
            if (s != null && !isSeeking && s.currentSong() != null) {
                val dur = s.durationMs().coerceAtLeast(1)
                val pos = s.currentPositionMs().coerceIn(0, dur)
                seekBar.max = dur
                seekBar.progress = pos
                tvElapsed.text = formatTime(pos.toLong())
                tvTotal.text = formatTime(dur.toLong())
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        isLightTheme = getSharedPreferences("theme_prefs", Context.MODE_PRIVATE).getBoolean("is_light", false)
        setTheme(if (isLightTheme) android.R.style.Theme_DeviceDefault_Light_NoActionBar else android.R.style.Theme_DeviceDefault_NoActionBar)
        super.onCreate(savedInstanceState)
        buildUi()

        val svcIntent = Intent(this, MusicService::class.java)
        startService(svcIntent)
        bindService(svcIntent, conn, Context.BIND_AUTO_CREATE)

        checkAudioPermissionAndLoad()
        handler.post(progressTask)
    }

    override fun onDestroy() {
        handler.removeCallbacks(progressTask)
        if (bound) {
            unbindService(conn)
            bound = false
        }
        super.onDestroy()
    }

    private fun checkAudioPermissionAndLoad() {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

        if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) {
            loadSongs()
        } else {
            requestPermissions(arrayOf(perm), REQ_PERM)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            loadSongs()
        } else {
            Toast.makeText(this, "গান দেখার জন্য স্টোরেজ অনুমতি প্রয়োজন", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_DEL && resultCode == RESULT_OK) {
            pendingDeleteSong?.let {
                Toast.makeText(this, "গানটি ডিলিট হয়েছে", Toast.LENGTH_SHORT).show()
                loadSongs()
            }
            pendingDeleteSong = null
        }
    }

    private fun loadSongs() {
        allSongs.clear()
        allSongs.addAll(SongLoader.loadAll(this))
        renderPlaylistBar()
        applySortAndFilter()
        musicService?.let {
            if (it.playlist.isEmpty()) {
                it.playlist = allSongs
                it.restoreLastSongIfIdle()
            }
        }
    }

    private fun renderPlaylistBar() {
        playlistBar.removeAllViews()
        val items = ArrayList<Pair<String, String>>()
        items.add("ALL" to "সব গান")
        items.add("FAV" to "❤️ ফেভারিট")
        for (pl in MusicStore.getPlaylists(this)) {
            items.add("PL:${pl.name}" to "🎵 ${pl.name}")
        }

        for ((key, label) in items) {
            val act = key == activeTab
            val b = Button(this).apply {
                text = label
                textSize = 11.5f
                isAllCaps = false
                setTextColor(Color.parseColor(if (act) "#FFFFFF" else cSubText()))
                background = roundBg(if (act) "#10B981" else cCard(), 14, if (act) "#34D399" else cStroke())
                minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                setPadding(dp(11), dp(6), dp(11), dp(6))
                setOnClickListener {
                    activeTab = key
                    renderPlaylistBar()
                    applySortAndFilter()
                }
                if (key.startsWith("PL:")) {
                    setOnLongClickListener {
                        val plName = key.removePrefix("PL:")
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("প্লেলিস্ট মুছবেন?")
                            .setMessage("\"$plName\" প্লেলিস্টটি মুছে যাবে (ফোনের গান থাকবে)।")
                            .setPositiveButton("মুছুন") { _, _ ->
                                MusicStore.deletePlaylist(this@MainActivity, plName)
                                if (activeTab == key) activeTab = "ALL"
                                renderPlaylistBar()
                                applySortAndFilter()
                            }
                            .setNegativeButton("না", null)
                            .show()
                        true
                    }
                }
            }
            playlistBar.addView(b, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        }

        val btnNewPl = makeChip("+ প্লেলিস্ট", cChipBg(), cText()) { showCreatePlaylistDialog() }
        playlistBar.addView(btnNewPl)
    }

    private fun applySortAndFilter() {
        when (sortMode) {
            0 -> allSongs.sortBy { it.title.lowercase(Locale.getDefault()) }
            1 -> allSongs.sortByDescending { it.dateAdded }
            2 -> allSongs.sortByDescending { it.durationMs }
        }
        btnSort.text = when (sortMode) {
            1 -> "নতুন"
            2 -> "দৈর্ঘ্য"
            else -> "A-Z"
        }

        val favs = if (activeTab == "FAV") MusicStore.getFavIds(this) else null
        val plIds = if (activeTab.startsWith("PL:")) {
            val name = activeTab.removePrefix("PL:")
            MusicStore.getPlaylists(this).firstOrNull { it.name == name }?.songIds?.toHashSet() ?: emptySet()
        } else null

        val q = searchBox.text.toString().trim().lowercase(Locale.getDefault())
        shownSongs.clear()
        for (s in allSongs) {
            val tabOk = when {
                favs != null -> favs.contains(s.id)
                plIds != null -> plIds.contains(s.id)
                else -> true
            }
            val queryOk = q.isEmpty() || s.title.lowercase(Locale.getDefault()).contains(q) ||
                s.artist.lowercase(Locale.getDefault()).contains(q)
            if (tabOk && queryOk) shownSongs.add(s)
        }
        tvCount.text = "${shownSongs.size} টি"
        adapter.notifyDataSetChanged()
    }

    private fun syncPlayerUi() {
        val s = musicService ?: return
        val song = s.currentSong()
        if (song != null) {
            tvNowTitle.text = song.title
            tvNowArtist.text = song.artist
            btnPlayPause.text = if (s.isPlaying()) "⏸" else "▶"
            val fav = MusicStore.isFav(this, song.id)
            btnNowFav.text = if (fav) "❤️" else "🤍"
            AlbumArtCache.loadInto(this, song, ivNowArt, android.R.drawable.ic_media_play)
        } else {
            tvNowTitle.text = "কোনো গান চলছে না"
            tvNowArtist.text = "তালিকা থেকে একটি গান বাছুন"
            btnPlayPause.text = "▶"
            btnNowFav.text = "🤍"
            ivNowArt.setImageResource(android.R.drawable.ic_media_play)
        }

        if (s.isShuffle) {
            btnShuffle.background = roundBg("#10B981", 14, "#34D399")
            btnShuffle.setTextColor(Color.WHITE)
            btnShuffle.elevation = dp(4).toFloat()
            btnShuffle.scaleX = 1.06f
            btnShuffle.scaleY = 1.06f
        } else {
            btnShuffle.background = roundBg(cChipBg(), 14)
            btnShuffle.setTextColor(Color.parseColor(cSubText()))
            btnShuffle.elevation = 0f
            btnShuffle.scaleX = 1.0f
            btnShuffle.scaleY = 1.0f
        }
        btnRepeat.text = when (s.repeatMode) {
            1 -> "🔁 All"
            2 -> "🔂 1"
            else -> "🔁 Off"
        }
        if (s.repeatMode > 0) {
            btnRepeat.background = roundBg("#10B981", 14, "#34D399")
            btnRepeat.setTextColor(Color.WHITE)
        } else {
            btnRepeat.background = roundBg(cChipBg(), 14)
            btnRepeat.setTextColor(Color.parseColor(cSubText()))
        }
        btnSpeed.text = "${s.playbackSpeed}x"

        val left = s.sleepSecondsLeft
        if (left > 0) {
            val mins = (left + 59) / 60
            btnSleep.text = "🌙 ${mins}মি."
            btnSleep.setTextColor(Color.parseColor(cGreen()))
        } else {
            btnSleep.text = "🌙"
            btnSleep.setTextColor(Color.parseColor(cSubText()))
        }
        val qSize = s.upNextQueue.size
        btnQueue.text = if (qSize > 0) "🧾 $qSize" else "🧾 কিউ"
        btnQueue.setTextColor(Color.parseColor(if (qSize > 0) cGreen() else cSubText()))
        adapter.notifyDataSetChanged()
    }

    private fun showQueueDialog() {
        val s = musicService ?: return
        val q = s.upNextQueue
        if (q.isEmpty()) {
            Toast.makeText(this, "কিউ খালি — যেকোনো গানে লং-প্রেস করে 'Play Next' বা 'Add to Queue' দিন", Toast.LENGTH_LONG).show()
            return
        }
        val names = q.mapIndexed { idx, song -> "${idx + 1}. ${song.title}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("প্লে কিউ (${q.size}টি গান)")
            .setItems(names) { _, which ->
                s.playFromQueue(which)
            }
            .setNeutralButton("সব মুছুন") { _, _ ->
                s.clearQueue()
                Toast.makeText(this, "কিউ পরিষ্কার করা হয়েছে", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("বন্ধ", null)
            .show()
    }

    private fun showCreatePlaylistDialog() {
        val et = EditText(this).apply { hint = "প্লেলিস্টের নাম (যেমন: রিল্যাক্স)" }
        AlertDialog.Builder(this)
            .setTitle("নতুন প্লেলিস্ট তৈরি করুন")
            .setView(et)
            .setPositiveButton("তৈরি করুন") { _, _ ->
                val name = et.text.toString().trim()
                if (MusicStore.createPlaylist(this, name)) {
                    activeTab = "PL:$name"
                    renderPlaylistBar()
                    applySortAndFilter()
                } else {
                    Toast.makeText(this, "নাম লিখুন অথবা একই নামে প্লেলিস্ট আছে", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun showSongMenu(song: Song) {
        val isFav = MusicStore.isFav(this, song.id)
        val inCustomPl = activeTab.startsWith("PL:")
        val opts = ArrayList<String>()
        opts.add("⏭ এর পরে বাজান (Play Next)")
        opts.add("➕ কিউতে যোগ করুন (Add to Queue)")
        opts.add("✂️ কাটুন ও রিংটোন বানান")
        opts.add(if (isFav) "💔 ফেভারিট থেকে সরান" else "❤️ ফেভারিটে যোগ করুন")
        opts.add("➕ প্লেলিস্টে যোগ করুন")
        if (inCustomPl) opts.add("➖ এই প্লেলিস্ট থেকে সরান")
        opts.add("📤 গান শেয়ার করুন")
        opts.add("🗑 ফোন থেকে ডিলিট করুন")

        AlertDialog.Builder(this)
            .setTitle(song.title)
            .setItems(opts.toTypedArray()) { _, which ->
                val chosen = opts[which]
                when {
                    chosen.contains("Play Next") -> {
                        musicService?.playNextInQueue(song)
                        Toast.makeText(this, "এর পরেই বাজবে: ${song.title}", Toast.LENGTH_SHORT).show()
                    }
                    chosen.contains("Add to Queue") -> {
                        musicService?.addToQueue(song)
                        Toast.makeText(this, "কিউতে যোগ হয়েছে: ${song.title}", Toast.LENGTH_SHORT).show()
                    }
                    chosen.contains("কাটুন") -> showTrimmerDialog(song)
                    chosen.contains("ফেভারিট") -> {
                        val added = MusicStore.toggleFav(this, song.id)
                        Toast.makeText(this, if (added) "ফেভারিটে যোগ হয়েছে" else "ফেভারিট থেকে সরানো হয়েছে", Toast.LENGTH_SHORT).show()
                        applySortAndFilter()
                        syncPlayerUi()
                    }
                    chosen.contains("প্লেলিস্টে যোগ") -> showPickPlaylistForSong(song)
                    chosen.contains("এই প্লেলিস্ট থেকে") -> {
                        MusicStore.removeSongFromPlaylist(this, activeTab.removePrefix("PL:"), song.id)
                        applySortAndFilter()
                    }
                    chosen.contains("শেয়ার") -> shareSong(song)
                    chosen.contains("ডিলিট") -> confirmDeleteSong(song)
                }
            }
            .show()
    }

    private fun showPickPlaylistForSong(song: Song) {
        val pls = MusicStore.getPlaylists(this)
        if (pls.isEmpty()) {
            Toast.makeText(this, "আগে '+ প্লেলিস্ট' থেকে একটি প্লেলিস্ট বানান", Toast.LENGTH_SHORT).show()
            showCreatePlaylistDialog()
            return
        }
        val names = pls.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("কোন প্লেলিস্টে যোগ করবেন?")
            .setItems(names) { _, which ->
                MusicStore.addSongToPlaylist(this, names[which], song.id)
                Toast.makeText(this, "\"${names[which]}\"-এ যোগ হয়েছে", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun shareSong(song: Song) {
        try {
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "audio/*"
                putExtra(Intent.EXTRA_STREAM, song.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, "গান শেয়ার করুন"))
        } catch (_: Exception) {
            Toast.makeText(this, "শেয়ার করা যায়নি", Toast.LENGTH_SHORT).show()
        }
    }


    private fun showTrimmerDialog(song: Song) {
        val totalMs = song.durationMs.coerceAtLeast(3000L).toInt()
        var startMs = 0
        var endMs = minOf(totalMs, 30_000)

        if (musicService?.isPlaying() == true) {
            musicService?.togglePlayPause()
        }

        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(8))
        }

        val tvClipInfo = makeText("", 13f, cGreen(), bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        }
        val tvStartLbl = makeText("", 13f, cText(), bold = true)
        val sbStart = SeekBar(this).apply { max = totalMs; progress = startMs }
        val tvEndLbl = makeText("", 13f, cText(), bold = true).apply { setPadding(0, dp(8), 0, 0) }
        val sbEnd = SeekBar(this).apply { max = totalMs; progress = endMs }

        fun refreshLabels() {
            val sec = ((endMs - startMs) / 1000).coerceAtLeast(0)
            tvStartLbl.text = "শুরু: ${formatTime(startMs.toLong())}"
            tvEndLbl.text = "শেষ: ${formatTime(endMs.toLong())}"
            tvClipInfo.text = "নির্বাচিত অংশ: $sec সেকেন্ড"
        }
        refreshLabels()

        sbStart.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                startMs = p.coerceAtMost((endMs - 1000).coerceAtLeast(0))
                if (sb != null && sb.progress != startMs) sb.progress = startMs
                refreshLabels()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        sbEnd.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                endMs = p.coerceAtLeast((startMs + 1000).coerceAtMost(totalMs))
                if (sb != null && sb.progress != endMs) sb.progress = endMs
                refreshLabels()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // Fine tune rows
        val startFine = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        startFine.addView(makeChip("-১সে", cChipBg(), cText()) {
            startMs = (startMs - 1000).coerceAtLeast(0)
            sbStart.progress = startMs
            refreshLabels()
        }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        startFine.addView(makeChip("+১সে", cChipBg(), cText()) {
            startMs = (startMs + 1000).coerceAtMost((endMs - 1000).coerceAtLeast(0))
            sbStart.progress = startMs
            refreshLabels()
        })

        val endFine = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        endFine.addView(makeChip("-১সে", cChipBg(), cText()) {
            endMs = (endMs - 1000).coerceAtLeast((startMs + 1000).coerceAtMost(totalMs))
            sbEnd.progress = endMs
            refreshLabels()
        }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        endFine.addView(makeChip("+১সে", cChipBg(), cText()) {
            endMs = (endMs + 1000).coerceAtMost(totalMs)
            sbEnd.progress = endMs
            refreshLabels()
        })

        // Target type chips
        var selectedTarget = AudioTrimmer.TargetType.RINGTONE
        val targets = AudioTrimmer.TargetType.values()
        val targetBtns = ArrayList<Button>()
        val targetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(6))
        }
        fun refreshTargetBtns() {
            targetBtns.forEachIndexed { idx, b ->
                val act = targets[idx] == selectedTarget
                b.background = roundBg(if (act) "#10B981" else cChipBg(), 12)
                b.setTextColor(Color.parseColor(if (act) "#FFFFFF" else cSubText()))
            }
        }
        targets.forEachIndexed { idx, t ->
            val b = Button(this).apply {
                text = t.label
                textSize = 10.5f
                isAllCaps = false
                minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                setPadding(dp(7), dp(6), dp(7), dp(6))
                setOnClickListener {
                    selectedTarget = t
                    refreshTargetBtns()
                }
            }
            targetBtns.add(b)
            targetRow.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (idx < targets.size - 1) rightMargin = dp(4)
            })
        }
        refreshTargetBtns()

        // Preview MediaPlayer
        var previewMp: MediaPlayer? = null
        var isPreviewing = false
        val previewHandler = Handler(Looper.getMainLooper())
        lateinit var btnPreview: Button
        val previewTick = object : Runnable {
            override fun run() {
                val mp = previewMp
                if (isPreviewing && mp != null) {
                    try {
                        if (mp.currentPosition >= endMs) {
                            mp.seekTo(startMs)
                        }
                    } catch (_: Exception) {}
                    previewHandler.postDelayed(this, 200)
                }
            }
        }
        fun stopPreview() {
            isPreviewing = false
            previewHandler.removeCallbacks(previewTick)
            try { previewMp?.stop() } catch (_: Exception) {}
            try { previewMp?.release() } catch (_: Exception) {}
            previewMp = null
            btnPreview.text = "▶ প্রিভিউ শুনুন"
        }

        btnPreview = makeChip("▶ প্রিভিউ শুনুন", "#0284C7", "#FFFFFF") {
            if (isPreviewing) {
                stopPreview()
            } else {
                try {
                    val mp = MediaPlayer().apply {
                        setDataSource(this@MainActivity, song.uri)
                        prepare()
                        seekTo(startMs)
                        start()
                    }
                    previewMp = mp
                    isPreviewing = true
                    btnPreview.text = "⏸ প্রিভিউ থামান"
                    previewHandler.post(previewTick)
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "প্রিভিউ চালানো যায়নি", Toast.LENGTH_SHORT).show()
                }
            }
        }

        wrap.addView(tvClipInfo)
        wrap.addView(tvStartLbl)
        wrap.addView(sbStart)
        wrap.addView(startFine)
        wrap.addView(tvEndLbl)
        wrap.addView(sbEnd)
        wrap.addView(endFine)
        wrap.addView(btnPreview, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        wrap.addView(targetRow)

        fun executeSave(alsoSetDefault: Boolean) {
            if (alsoSetDefault && selectedTarget.ringtoneType >= 0 && !Settings.System.canWrite(this)) {
                Toast.makeText(this, "রিংটোন সেট করতে 'Modify system settings' চালু করুন", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
                return
            }
            stopPreview()
            Toast.makeText(this, "অডিও কাটা হচ্ছে...", Toast.LENGTH_SHORT).show()
            val tType = selectedTarget
            val sMs = startMs.toLong()
            val eMs = endMs.toLong()
            Thread {
                val savedUri = AudioTrimmer.trimAndSave(this, song.uri, "${song.title}_cut", sMs, eMs, tType)
                runOnUiThread {
                    if (savedUri == null) {
                        Toast.makeText(this, "অডিও কাটা যায়নি", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    if (alsoSetDefault && tType.ringtoneType >= 0) {
                        try {
                            RingtoneManager.setActualDefaultRingtoneUri(this, tType.ringtoneType, savedUri)
                            Toast.makeText(this, "${tType.label} হিসেবে সেট হয়েছে!", Toast.LENGTH_LONG).show()
                        } catch (_: Exception) {
                            Toast.makeText(this, "সেভ হয়েছে, তবে ডিফল্ট সেট করা যায়নি", Toast.LENGTH_LONG).show()
                        }
                    } else {
                        Toast.makeText(this, "${tType.label} ফোল্ডারে সেভ হয়েছে!", Toast.LENGTH_LONG).show()
                    }
                    if (tType == AudioTrimmer.TargetType.MUSIC) loadSongs()
                }
            }.start()
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle("✂️ ${song.title}")
            .setView(wrap)
            .setPositiveButton("🔔 সেভ ও সেট") { _, _ -> executeSave(true) }
            .setNeutralButton("💾 শুধু সেভ") { _, _ -> executeSave(false) }
            .setNegativeButton("বাতিল", null)
            .create()
        dlg.setOnDismissListener { stopPreview() }
        dlg.show()
    }

    private fun confirmDeleteSong(song: Song) {
        AlertDialog.Builder(this)
            .setTitle("গান ডিলিট করবেন?")
            .setMessage("\"${song.title}\" স্থায়ীভাবে ফোন থেকে মুছে যাবে।")
            .setPositiveButton("ডিলিট") { _, _ ->
                try {
                    val rows = contentResolver.delete(song.uri, null, null)
                    if (rows > 0) {
                        Toast.makeText(this, "গানটি ডিলিট হয়েছে", Toast.LENGTH_SHORT).show()
                        loadSongs()
                    } else {
                        Toast.makeText(this, "ডিলিট করা যায়নি", Toast.LENGTH_SHORT).show()
                    }
                } catch (sec: SecurityException) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && sec is RecoverableSecurityException) {
                        pendingDeleteSong = song
                        startIntentSenderForResult(sec.userAction.actionIntent.intentSender, REQ_DEL, null, 0, 0, 0)
                    } else {
                        Toast.makeText(this, "ডিলিট করার অনুমতি নেই", Toast.LENGTH_SHORT).show()
                    }
                } catch (_: Exception) {
                    Toast.makeText(this, "ডিলিট করা যায়নি", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(cPage()))
            setPadding(dp(14), dp(24), dp(14), dp(10))
        }

        // Top Bar
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(
            makeText("♪ Music", 21f, cText(), bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        tvCount = makeText("0 টি", 12f, cSubText())
        top.addView(tvCount)
        btnQueue = makeChip("🧾 কিউ", cCard(), cSubText()) { showQueueDialog() }
        top.addView(btnQueue, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        val btnTheme = makeChip(if (isLightTheme) "🌙" else "☀️", cCard(), cText()) { toggleTheme() }
        top.addView(btnTheme, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })
        btnSort = makeChip("A-Z", cCard(), cSubText()) {
            sortMode = (sortMode + 1) % 3
            applySortAndFilter()
        }
        top.addView(btnSort, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })
        root.addView(top)

        // Search
        searchBox = EditText(this).apply {
            hint = "গান বা শিল্পী খুঁজুন..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor(cText()))
            textSize = 13.5f
            setSingleLine(true)
            background = roundBg(cCard(), 14, cStroke())
            setPadding(dp(14), dp(9), dp(14), dp(9))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { applySortAndFilter() }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        root.addView(searchBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // Favourites & Playlists Bar
        val plScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        playlistBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        plScroll.addView(playlistBar)
        root.addView(plScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(4) })

        // Song List
        tvEmpty = makeText("এই তালিকায় কোনো গান নেই", 14f, "#64748B").apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(32), 0, dp(32))
        }
        listView = ListView(this).apply {
            divider = null
            selector = ColorDrawable(Color.TRANSPARENT)
            clipToPadding = false
            setPadding(0, dp(6), 0, dp(6))
            adapter = this@MainActivity.adapter
            emptyView = tvEmpty
            setOnItemClickListener { _, _, pos, _ ->
                if (pos in shownSongs.indices) {
                    musicService?.playlist = ArrayList(shownSongs)
                    musicService?.playSong(pos)
                }
            }
            setOnItemLongClickListener { _, _, pos, _ ->
                if (pos in shownSongs.indices) {
                    showSongMenu(shownSongs[pos])
                    true
                } else false
            }
        }
        root.addView(listView, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(tvEmpty)

        // Now Playing Card
        val playerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(cCard(), 20, cStroke())
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ivNowArt = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundBg(cChipBg(), 10)
            clipToOutline = true
            setImageResource(android.R.drawable.ic_media_play)
        }
        infoRow.addView(ivNowArt, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(10) })

        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tvNowTitle = makeText("কোনো গান চলছে না", 14.5f, cText(), bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvNowArtist = makeText("তালিকা থেকে একটি গান বাছুন", 12f, cSubText()).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(tvNowTitle)
        textCol.addView(tvNowArtist)
        infoRow.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))

        btnNowFav = makeChip("🤍", cChipBg(), cText()) {
            val cur = musicService?.currentSong() ?: return@makeChip
            MusicStore.toggleFav(this, cur.id)
            syncPlayerUi()
            if (activeTab == "FAV") applySortAndFilter()
        }
        infoRow.addView(btnNowFav, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(5) })

        btnSleep = makeChip("🌙", cChipBg(), cSubText()) {
            musicService?.cycleSleepTimer()
        }
        infoRow.addView(btnSleep, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(5) })

        btnSpeed = makeChip("1.0x", cChipBg(), cAmber()) {
            val s = musicService ?: return@makeChip
            val next = when (s.playbackSpeed) {
                1.0f -> 1.25f
                1.25f -> 1.5f
                1.5f -> 0.75f
                else -> 1.0f
            }
            s.setSpeed(next)
            syncPlayerUi()
        }
        infoRow.addView(btnSpeed)
        playerCard.addView(infoRow)

        // Seekbar + Times
        seekBar = SeekBar(this).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) tvElapsed.text = formatTime(progress.toLong())
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { isSeeking = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isSeeking = false
                    sb?.let { musicService?.seekTo(it.progress) }
                }
            })
        }
        playerCard.addView(seekBar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        val timeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tvElapsed = makeText("00:00", 11f, cSubText())
        tvTotal = makeText("00:00", 11f, cSubText())
        timeRow.addView(tvElapsed, LinearLayout.LayoutParams(0, -2, 1f))
        timeRow.addView(tvTotal)
        playerCard.addView(timeRow)

        // Controls Row: Shuffle, Prev, -10s, Play/Pause, +10s, Next, Repeat
        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }

        btnShuffle = makeChip("🔀", cChipBg(), cSubText()) {
            val s = musicService ?: return@makeChip
            s.isShuffle = !s.isShuffle
            Toast.makeText(this, if (s.isShuffle) "এলোমেলো (Shuffle) চালু" else "সিরিয়াল অনুযায়ী চলবে", Toast.LENGTH_SHORT).show()
            syncPlayerUi()
        }
        btnPrev = makeChip("⏮", cChipBg(), cText()) {
            musicService?.playPrevious()
        }
        btnRew10 = makeChip("-10s", cChipBg(), cSubText()) {
            val s = musicService ?: return@makeChip
            s.seekTo((s.currentPositionMs() - 10_000).coerceAtLeast(0))
        }
        btnPlayPause = Button(this).apply {
            text = "▶"
            textSize = 17f
            setTextColor(Color.WHITE)
            background = roundBg("#10B981", 28)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(dp(16), dp(7), dp(16), dp(7))
            setOnClickListener { musicService?.togglePlayPause() }
        }
        btnFwd10 = makeChip("+10s", cChipBg(), cSubText()) {
            val s = musicService ?: return@makeChip
            val dur = s.durationMs().coerceAtLeast(1)
            s.seekTo((s.currentPositionMs() + 10_000).coerceAtMost(dur))
        }
        btnNext = makeChip("⏭", cChipBg(), cText()) {
            musicService?.playNext(fromUser = true)
        }
        btnRepeat = makeChip("🔁 Off", cChipBg(), cSubText()) {
            val s = musicService ?: return@makeChip
            s.repeatMode = (s.repeatMode + 1) % 3
            syncPlayerUi()
        }

        ctrlRow.addView(btnShuffle, ctrlLp())
        ctrlRow.addView(btnPrev, ctrlLp())
        ctrlRow.addView(btnRew10, ctrlLp())
        ctrlRow.addView(btnPlayPause, ctrlLp())
        ctrlRow.addView(btnFwd10, ctrlLp())
        ctrlRow.addView(btnNext, ctrlLp())
        ctrlRow.addView(btnRepeat, ctrlLp())

        playerCard.addView(ctrlRow)
        root.addView(playerCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        setContentView(root)
    }

    private fun ctrlLp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-2, -2).apply {
            leftMargin = dp(3)
            rightMargin = dp(3)
        }

    private fun makeChip(label: String, bg: String, fg: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11.5f
            isAllCaps = false
            setTextColor(Color.parseColor(fg))
            background = roundBg(bg, 14)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(dp(9), dp(7), dp(9), dp(7))
            setOnClickListener { onClick() }
        }
    }

    private fun makeText(txt: String, size: Float, colorHex: String, bold: Boolean = false): TextView {
        return TextView(this).apply {
            text = txt
            textSize = size
            setTextColor(Color.parseColor(colorHex))
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }
    }

    private fun roundBg(colorHex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val m = totalSec / 60
        val s = totalSec % 60
        return String.format(Locale.US, "%02d:%02d", m, s)
    }

    private inner class SongAdapter : BaseAdapter() {
        override fun getCount(): Int = shownSongs.size
        override fun getItem(position: Int): Any = shownSongs[position]
        override fun getItemId(position: Int): Long = shownSongs[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val s = shownSongs[position]
            val active = musicService?.currentSong()?.id == s.id

            val wrap = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(7))
            }

            val card = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(9), dp(8), dp(9))
                background = roundBg(
                    if (active) cActiveBg() else cCard(),
                    14,
                    if (active) "#10B981" else cRowStroke()
                )
            }

            val artIv = ImageView(this@MainActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundBg(cChipBg(), 8)
                clipToOutline = true
            }
            AlbumArtCache.loadInto(this@MainActivity, s, artIv, android.R.drawable.ic_media_play)
            card.addView(artIv, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(10) })

            val left = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            val titleTv = makeText(
                (if (active) "♫ " else "") + s.title,
                14f,
                if (active) cGreen() else cText(),
                bold = active
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val favTag = if (MusicStore.isFav(this@MainActivity, s.id)) "❤️ " else ""
            val artistTv = makeText("$favTag${s.artist} • ${formatTime(s.durationMs)}", 11.5f, cMuted()).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            left.addView(titleTv)
            left.addView(artistTv)
            card.addView(left, LinearLayout.LayoutParams(0, -2, 1f))

            val btnMenu = Button(this@MainActivity).apply {
                text = "⋮"
                textSize = 16f
                setTextColor(Color.parseColor(cSubText()))
                background = ColorDrawable(Color.TRANSPARENT)
                minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                setPadding(dp(10), dp(6), dp(10), dp(6))
                isFocusable = false
                setOnClickListener { showSongMenu(s) }
            }
            card.addView(btnMenu)

            wrap.addView(card)
            return wrap
        }
    }
}
