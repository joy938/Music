package com.joy.music

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.ImageView

data class Song(
    val id: Long,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val dateAdded: Long,
    val uri: Uri,
    val albumId: Long = 0L
)

object SongLoader {
    fun loadAll(ctx: Context): ArrayList<Song> {
        val list = ArrayList<Song>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.ALBUM_ID
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.TITLE} ASC"

        try {
            ctx.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                sortOrder
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val dateCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                val albCol = c.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID)

                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val title = c.getString(titleCol) ?: "Unknown Track"
                    val rawArtist = c.getString(artistCol) ?: ""
                    val artist = if (rawArtist == "<unknown>" || rawArtist.isBlank()) "Unknown Artist" else rawArtist
                    val dur = c.getLong(durCol)
                    val dateAdded = c.getLong(dateCol)
                    val albumId = if (albCol >= 0) c.getLong(albCol) else 0L
                    if (dur >= 3000L) {
                        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                        list.add(Song(id, title, artist, dur, dateAdded, uri, albumId))
                    }
                }
            }
        } catch (_: Exception) {
        }
        return list
    }
}

object AlbumArtCache {
    private val cache = LruCache<Long, Bitmap>(28)
    private val noArt = HashSet<Long>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun loadInto(ctx: Context, song: Song, iv: ImageView, fallbackRes: Int) {
        iv.tag = song.id
        val cached = cache.get(song.id)
        if (cached != null) {
            iv.setImageBitmap(cached)
            return
        }
        iv.setImageResource(fallbackRes)
        if (noArt.contains(song.id)) return

        Thread {
            var bmp: Bitmap? = null
            if (song.albumId > 0L) {
                try {
                    val albUri = ContentUris.withAppendedId(MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, song.albumId)
                    bmp = ctx.contentResolver.loadThumbnail(albUri, Size(140, 140), null)
                } catch (_: Exception) {
                }
            }
            if (bmp == null) {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(ctx, song.uri)
                    val bytes = mmr.embeddedPicture
                    if (bytes != null) {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                        bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    }
                } catch (_: Exception) {
                } finally {
                    try { mmr.release() } catch (_: Exception) {}
                }
            }

            if (bmp != null) {
                cache.put(song.id, bmp)
                val finalBmp = bmp
                mainHandler.post {
                    if (iv.tag == song.id) iv.setImageBitmap(finalBmp)
                }
            } else {
                noArt.add(song.id)
            }
        }.start()
    }
}
