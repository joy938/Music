package com.joy.music

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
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
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity() {

    private val allSongs = ArrayList<Song>()
    private val shownSongs = ArrayList<Song>()
    private var sortMode = 0 // 0 = Title, 1 = Newest, 2 = Duration

    private lateinit var tvCount: TextView
    private lateinit var btnSort: Button
    private lateinit var searchBox: EditText
    private lateinit var listView: ListView
    private lateinit var tvEmpty: TextView

    private lateinit var tvNowTitle: TextView
    private lateinit var tvNowArtist: TextView
    private lateinit var tvElapsed: TextView
    private lateinit var tvTotal: TextView
    private lateinit var seekBar: SeekBar

    private lateinit var btnShuffle: Button
    private lateinit var btnPrev: Button
    private lateinit var btnPlayPause: Button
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
            requestPermissions(arrayOf(perm), 101)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            loadSongs()
        } else {
            Toast.makeText(this, "গান দেখার জন্য স্টোরেজ অনুমতি প্রয়োজন", Toast.LENGTH_LONG).show()
        }
    }

    private fun loadSongs() {
        allSongs.clear()
        allSongs.addAll(SongLoader.loadAll(this))
        applySortAndFilter()
        musicService?.let {
            if (it.playlist.isEmpty()) {
                it.playlist = allSongs
                it.restoreLastSongIfIdle()
            }
        }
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
        val q = searchBox.text.toString().trim().lowercase(Locale.getDefault())
        shownSongs.clear()
        for (s in allSongs) {
            if (q.isEmpty() || s.title.lowercase(Locale.getDefault()).contains(q) ||
                s.artist.lowercase(Locale.getDefault()).contains(q)
            ) {
                shownSongs.add(s)
            }
        }
        tvCount.text = "${allSongs.size} টি গান"
        adapter.notifyDataSetChanged()
    }

    private fun syncPlayerUi() {
        val s = musicService ?: return
        val song = s.currentSong()
        if (song != null) {
            tvNowTitle.text = song.title
            tvNowArtist.text = song.artist
            btnPlayPause.text = if (s.isPlaying()) "⏸" else "▶"
        } else {
            tvNowTitle.text = "কোনো গান চলছে না"
            tvNowArtist.text = "তালিকা থেকে একটি গান বাছুন"
            btnPlayPause.text = "▶"
        }

        btnShuffle.setTextColor(Color.parseColor(if (s.isShuffle) "#34D399" else "#94A3B8"))
        btnRepeat.text = when (s.repeatMode) {
            1 -> "🔁 All"
            2 -> "🔂 1"
            else -> "🔁 Off"
        }
        btnRepeat.setTextColor(Color.parseColor(if (s.repeatMode > 0) "#34D399" else "#94A3B8"))
        btnSpeed.text = "${s.playbackSpeed}x"

        val left = s.sleepSecondsLeft
        if (left > 0) {
            val mins = (left + 59) / 60
            btnSleep.text = "🌙 ${mins}মি."
            btnSleep.setTextColor(Color.parseColor("#34D399"))
        } else {
            btnSleep.text = "🌙"
            btnSleep.setTextColor(Color.parseColor("#94A3B8"))
        }
        adapter.notifyDataSetChanged()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            setPadding(dp(14), dp(28), dp(14), dp(10))
        }

        // Top Bar
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(
            makeText("♪ Music", 21f, "#F8FAFC", bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        tvCount = makeText("0 টি গান", 12f, "#94A3B8")
        top.addView(tvCount)
        btnSort = makeChip("A-Z", "#161B22", "#94A3B8") {
            sortMode = (sortMode + 1) % 3
            applySortAndFilter()
        }
        val sortLp = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) }
        top.addView(btnSort, sortLp)
        root.addView(top)

        // Search
        searchBox = EditText(this).apply {
            hint = "গান বা শিল্পী খুঁজুন..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 14f
            setSingleLine(true)
            background = roundBg("#161B22", 14, "#30363D")
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { applySortAndFilter() }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        val sp = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        root.addView(searchBox, sp)

        // Song List
        tvEmpty = makeText("ফোনে কোনো অডিও গান পাওয়া যায়নি", 14f, "#64748B").apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(32), 0, dp(32))
        }
        listView = ListView(this).apply {
            divider = null
            selector = ColorDrawable(Color.TRANSPARENT)
            clipToPadding = false
            setPadding(0, dp(10), 0, dp(10))
            adapter = this@MainActivity.adapter
            emptyView = tvEmpty
            setOnItemClickListener { _, _, pos, _ ->
                val clicked = shownSongs[pos]
                val realIdx = allSongs.indexOfFirst { it.id == clicked.id }
                if (realIdx >= 0) {
                    musicService?.playlist = allSongs
                    musicService?.playSong(realIdx)
                }
            }
        }
        root.addView(listView, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(tvEmpty)

        // Now Playing Card
        val playerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg("#161B22", 20, "#26303D")
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        tvNowTitle = makeText("কোনো গান চলছে না", 15f, "#F8FAFC", bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvNowArtist = makeText("তালিকা থেকে একটি গান বাছুন", 12f, "#94A3B8").apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(tvNowTitle)
        textCol.addView(tvNowArtist)
        infoRow.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))

        btnSleep = makeChip("🌙", "#1F2937", "#94A3B8") {
            musicService?.cycleSleepTimer()
        }
        infoRow.addView(btnSleep, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })

        btnSpeed = makeChip("1.0x", "#1F2937", "#FBBF24") {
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
        val seekLp = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        playerCard.addView(seekBar, seekLp)

        val timeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tvElapsed = makeText("00:00", 11f, "#94A3B8")
        tvTotal = makeText("00:00", 11f, "#94A3B8")
        timeRow.addView(tvElapsed, LinearLayout.LayoutParams(0, -2, 1f))
        timeRow.addView(tvTotal)
        playerCard.addView(timeRow)

        // Controls Row
        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }

        btnShuffle = makeChip("🔀", "#1F2937", "#94A3B8") {
            val s = musicService ?: return@makeChip
            s.isShuffle = !s.isShuffle
            syncPlayerUi()
        }
        btnPrev = makeChip("⏮", "#1F2937", "#F8FAFC") {
            musicService?.playPrevious()
        }
        btnPlayPause = Button(this).apply {
            text = "▶"
            textSize = 18f
            setTextColor(Color.parseColor("#0D1117"))
            background = roundBg("#10B981", 28)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(20), dp(8), dp(20), dp(8))
            setOnClickListener { musicService?.togglePlayPause() }
        }
        btnNext = makeChip("⏭", "#1F2937", "#F8FAFC") {
            musicService?.playNext(fromUser = true)
        }
        btnRepeat = makeChip("🔁 Off", "#1F2937", "#94A3B8") {
            val s = musicService ?: return@makeChip
            s.repeatMode = (s.repeatMode + 1) % 3
            syncPlayerUi()
        }

        ctrlRow.addView(btnShuffle, ctrlLp())
        ctrlRow.addView(btnPrev, ctrlLp())
        ctrlRow.addView(btnPlayPause, ctrlLp())
        ctrlRow.addView(btnNext, ctrlLp())
        ctrlRow.addView(btnRepeat, ctrlLp())

        playerCard.addView(ctrlRow)
        root.addView(playerCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        setContentView(root)
    }

    private fun ctrlLp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-2, -2).apply {
            leftMargin = dp(5)
            rightMargin = dp(5)
        }

    private fun makeChip(label: String, bg: String, fg: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor(fg))
            background = roundBg(bg, 16)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(11), dp(8), dp(11), dp(8))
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
                setPadding(0, 0, 0, dp(8))
            }

            val card = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = roundBg(
                    if (active) "#132A24" else "#161B22",
                    14,
                    if (active) "#10B981" else "#21262D"
                )
            }

            val left = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            val titleTv = makeText(
                (if (active) "♫ " else "") + s.title,
                14.5f,
                if (active) "#34D399" else "#F1F5F9",
                bold = active
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val artistTv = makeText(s.artist, 12f, "#8B949E").apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            left.addView(titleTv)
            left.addView(artistTv)
            card.addView(left, LinearLayout.LayoutParams(0, -2, 1f))

            val durTv = makeText(formatTime(s.durationMs), 12f, "#8B949E")
            card.addView(durTv)

            wrap.addView(card)
            return wrap
        }
    }
}
