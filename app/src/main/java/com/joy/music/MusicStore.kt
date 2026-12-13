package com.joy.music

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class CustomPlaylist(
    val name: String,
    val songIds: MutableList<Long>
)

object MusicStore {
    private const val PREF = "music_store_prefs"
    private const val KEY_FAVS = "fav_ids"
    private const val KEY_PLAYLISTS = "playlists_json"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun getFavIds(ctx: Context): MutableSet<Long> {
        val raw = prefs(ctx).getString(KEY_FAVS, "[]") ?: "[]"
        val set = LinkedHashSet<Long>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) set.add(arr.getLong(i))
        } catch (_: Exception) {}
        return set
    }

    fun isFav(ctx: Context, songId: Long): Boolean = getFavIds(ctx).contains(songId)

    fun toggleFav(ctx: Context, songId: Long): Boolean {
        val set = getFavIds(ctx)
        val added = if (set.contains(songId)) {
            set.remove(songId)
            false
        } else {
            set.add(songId)
            true
        }
        val arr = JSONArray()
        for (id in set) arr.put(id)
        prefs(ctx).edit().putString(KEY_FAVS, arr.toString()).apply()
        return added
    }

    fun getPlaylists(ctx: Context): MutableList<CustomPlaylist> {
        val raw = prefs(ctx).getString(KEY_PLAYLISTS, "[]") ?: "[]"
        val list = ArrayList<CustomPlaylist>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("name", "")
                val idsArr = o.optJSONArray("ids") ?: JSONArray()
                val ids = ArrayList<Long>()
                for (j in 0 until idsArr.length()) ids.add(idsArr.getLong(j))
                if (name.isNotEmpty()) list.add(CustomPlaylist(name, ids))
            }
        } catch (_: Exception) {}
        return list
    }

    private fun savePlaylists(ctx: Context, list: List<CustomPlaylist>) {
        val arr = JSONArray()
        for (p in list) {
            val ids = JSONArray()
            for (id in p.songIds) ids.put(id)
            arr.put(JSONObject().apply {
                put("name", p.name)
                put("ids", ids)
            })
        }
        prefs(ctx).edit().putString(KEY_PLAYLISTS, arr.toString()).apply()
    }

    fun createPlaylist(ctx: Context, name: String): Boolean {
        val t = name.trim()
        if (t.isEmpty()) return false
        val list = getPlaylists(ctx)
        if (list.any { it.name.equals(t, ignoreCase = true) }) return false
        list.add(CustomPlaylist(t, ArrayList()))
        savePlaylists(ctx, list)
        return true
    }

    fun deletePlaylist(ctx: Context, name: String) {
        val list = getPlaylists(ctx)
        list.removeAll { it.name == name }
        savePlaylists(ctx, list)
    }

    fun addSongToPlaylist(ctx: Context, playlistName: String, songId: Long) {
        val list = getPlaylists(ctx)
        val pl = list.firstOrNull { it.name == playlistName } ?: return
        if (!pl.songIds.contains(songId)) {
            pl.songIds.add(songId)
            savePlaylists(ctx, list)
        }
    }

    fun removeSongFromPlaylist(ctx: Context, playlistName: String, songId: Long) {
        val list = getPlaylists(ctx)
        val pl = list.firstOrNull { it.name == playlistName } ?: return
        pl.songIds.removeAll { it == songId }
        savePlaylists(ctx, list)
    }
}
