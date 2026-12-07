package com.larkplayer.feature.lyrics

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import com.larkplayer.core.common.LyricsTextUtils
import com.larkplayer.core.common.MediaFileUtils
import com.larkplayer.core.database.dao.SongDao
import com.larkplayer.core.model.Lyrics
import com.larkplayer.core.model.Song
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LyricsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val songDao: SongDao,
) {
    /** Marks a song whose lyrics were explicitly removed by the user. */
    private val clearedMarker = "##LARK_LYRICS_CLEARED##"

    /** Removes the cached lyrics for [songId] so they are not shown again. */
    suspend fun clearLyrics(songId: Long) = withContext(Dispatchers.IO) {
        if (songId > 0) runCatching { songDao.updateLyrics(songId, clearedMarker) }
        Unit
    }

    /**
     * True when [text] is predominantly Chinese but the song itself is not,
     * which means the lyric belongs to a different (wrong-language) recording.
     * A few CJK characters (titles, names) do not make a lyric Chinese.
     */
    private fun isWrongLanguage(text: String, song: Song): Boolean {
        if (!LyricsTextUtils.looksChinese(text)) return false
        if (LyricsTextUtils.looksChinese(song.title) || LyricsTextUtils.looksChinese(song.artist))
            return false
        // Count CJK ideographs vs total length: reject only when Chinese dominates.
        var cjk = 0
        var letters = 0
        for (ch in text) {
            val code = ch.code
            when {
                code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0xF900..0xFAFF -> cjk++
                code > 0x7F -> letters++ // any non-ASCII non-CJK counts as non-Chinese
            }
        }
        return cjk >= 4 && cjk * 2 >= text.length
    }

    /** Loads lyrics for a song identified by title/artist/path (DB first). */
    suspend fun loadForTitle(
        title: String,
        artist: String = "",
        path: String = "",
    ): Lyrics = withContext(Dispatchers.IO) {
        val localMatch = songDao.observeAllOnce().firstOrNull { song ->
            (path.isNotBlank() && song.path.equals(path, ignoreCase = true)) ||
                (song.title.equals(title, ignoreCase = true) &&
                    (artist.isBlank() || song.artist.equals(artist, ignoreCase = true)))
        }
        if (localMatch != null && localMatch.id > 0) {
            val cached = loadForSongId(localMatch.id)
            // [loadForSongId] already refreshes a plain cache with a timed
            // source when one exists, so its result is final here.
            if (cached.hasText) return@withContext cached
        }

        val library = MediaFileUtils.queryAudio(context)
        val byPath = path.takeIf { it.isNotBlank() }
            ?.let { p -> library.firstOrNull { it.path.equals(p, ignoreCase = true) } }
        val song = byPath ?: library.firstOrNull {
            it.title.equals(title, ignoreCase = true) &&
                (artist.isBlank() || it.artist.equals(artist, ignoreCase = true))
        } ?: library.firstOrNull { it.title.equals(title, ignoreCase = true) }
            ?: return@withContext Lyrics(0)

        resolve(song)
    }

    /** Most reliable path: resolve the exact MediaStore row by song id. */
    suspend fun loadForSongId(id: Long): Lyrics = withContext(Dispatchers.IO) {
        if (id <= 0) return@withContext Lyrics(0)
        val cached = songDao.lyricsFor(id)
        // The user removed these lyrics on purpose: stay empty instead of
        // re-fetching the same wrong-language result from the network.
        if (cached == clearedMarker) return@withContext Lyrics(0)
        // Do not return early for a timed cache: replacing the sibling .lrc
        // file must still take effect. resolve() compares timedScore and keeps
        // the cache when nothing better was found.
        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
        val song = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.DATA,
                ),
                null, null, null,
            )?.use { c ->
                if (!c.moveToFirst()) null else Song(
                    id = c.getLong(0),
                    title = c.getString(1).orEmpty(),
                    artist = c.getString(2).orEmpty(),
                    path = c.getString(3).orEmpty(),
                )
            }
        }.getOrNull()
        if (song == null) {
            // Untimed embedded text is still valid lyrics: keep it plain so the
            // UI can show the "no timing" indicator instead of guessing times.
            return@withContext cached?.let { LrcParser.parse(id, it) } ?: Lyrics(0)
        }
        resolve(song, cached)
    }

    /** Explicit online lookup from the lyrics screen; always caches the result. */
    suspend fun searchOnline(
        title: String,
        artist: String,
        durationMs: Long,
        songId: Long,
    ): Lyrics? = withContext(Dispatchers.IO) {
        val text = LrclibClient.fetch(artist, title, durationMs)
            ?.let { LyricsTextUtils.clean(it) }
            ?.takeIf { it.isNotBlank() }
            ?.takeIf { !isWrongLanguage(it, Song(0, title, artist)) }
            ?: return@withContext null
        if (songId > 0) runCatching { songDao.updateLyrics(songId, text) }
        LrcParser.parse(songId, text)
    }

    /**
     * Embedded tags / local .lrc files, then cache the raw text in Room.
     *
     * The previous version generated fake timestamps from the audio energy of
     * untimed lyrics. That made the highlight drift (the onset detector is not
     * a singer) and hid the honest "unsynchronized" state, so it is no longer
     * applied here: plain lyrics stay plain and scroll freely.
     */
    private suspend fun resolve(song: Song, cachedOverride: String? = null): Lyrics {
        val rawCached = cachedOverride ?: if (song.id > 0) songDao.lyricsFor(song.id) else null
        if (rawCached == clearedMarker) return Lyrics(song.id)
        // A wrong-language cache (e.g. a Chinese cover kept from an older
        // build) is ignored so the correct local/remote lyric can win.
        val cached = rawCached?.takeIf { !isWrongLanguage(it, song) }
        val fresh = MediaFileUtils.findLyricsText(context, song)
            ?.let { LyricsTextUtils.clean(it) }
            ?.takeIf { it.isNotBlank() }
            ?.takeIf { !isWrongLanguage(it, song) }

        val useFresh = fresh != null &&
            (cached.isNullOrBlank() || LyricsTextUtils.timedScore(fresh) > LyricsTextUtils.timedScore(cached))
        var chosen = if (useFresh) fresh else cached
        var fromInternet = false

        // Local .lrc/tags first. When they are missing or untimed, ask LRCLIB
        // (free, no API key). Network failures are silent: local lyrics still work.
        // Only replace a local lyric when the remote is clearly better — this
        // prevents swallowing a correct plain lyric with a wrong-language synced
        // one (e.g. Chinese instead of the original song).
        if (chosen == null || LyricsTextUtils.timedScore(chosen) == 0) {
            val remote = fetchLyricsWithFallbacks(song.artist, song.title, song.duration)
                ?.let { LyricsTextUtils.clean(it) }
                ?.takeIf { it.isNotBlank() }
                ?.takeIf { !isWrongLanguage(it, song) }
            if (remote != null) {
                val remoteScore = LyricsTextUtils.timedScore(remote)
                val localScore = if (chosen == null) -1 else LyricsTextUtils.timedScore(chosen)
                if (chosen == null || (remoteScore == 2 && localScore < 2)) {
                    chosen = remote
                    fromInternet = true
                }
            }
        }
        val text = chosen ?: return Lyrics(song.id)

        val parsed = LrcParser.parse(song.id, text)

        // Auto-sync plain (untimed) lyrics using audio energy analysis so the
        // karaoke highlight follows the song even without an LRC file. Runs once
        // in Dispatchers.IO and the result is cached so it is not reprocessed.
        var autoSynced = false
        val finalParsed = if (!parsed.isSynced && song.path.isNotBlank() && song.duration > 0) {
            // A decoder failure (corrupt file, unsupported codec, low memory)
            // must leave the plain lyrics intact instead of crashing the app.
            runCatching {
                LyricsAutoSync.align(song.path, parsed.lines, song.duration)
            }.getOrNull()?.let { aligned ->
                autoSynced = true
                val generatedLrc = LyricsAutoSync.toLrc(aligned)
                // Persist the generated synced lyrics so we don't reprocess on
                // every load, and skip caching the plain source below.
                if (song.id > 0) runCatching { songDao.updateLyrics(song.id, generatedLrc) }
                Lyrics(
                    songId = song.id,
                    lines = aligned,
                    plainText = generatedLrc,
                    offsetMs = parsed.offsetMs,
                    hasWordTimestamps = parsed.hasWordTimestamps,
                    autoSynced = true,
                )
            } ?: parsed
        } else parsed

        if ((useFresh || fromInternet) && song.id > 0 && text != cached && !autoSynced) {
            runCatching { songDao.updateLyrics(song.id, text) }
        }
        return finalParsed
    }

    /**
     * Looks up lyrics on LRCLIB trying several query shapes so a song is not
     * missed just because the artist tag differs or is missing.
     */
    private suspend fun fetchLyricsWithFallbacks(
        artist: String,
        title: String,
        durationMs: Long,
    ): String? {
        val tried = mutableSetOf<String>()

        suspend fun tryFetch(a: String, t: String): String? {
            val key = "$a||$t"
            if (tried.contains(key) || t.isBlank()) return null
            tried.add(key)
            val result = LrclibClient.fetch(a, t, durationMs)
            if (result != null) return result
            return null
        }

        // 1. artist + title (best match)
        val r1 = tryFetch(artist, title)
        if (r1 != null) return r1

        // 2. title only (artist tag may be wrong or missing)
        val r2 = tryFetch("", title)
        if (r2 != null) return r2

        // 3. artist only (some pages index by artist)
        if (artist.isNotBlank()) {
            val r3 = tryFetch(artist, "")
            if (r3 != null) return r3
        }

        // 4. aggressively cleaned title (removes anything in brackets/parens)
        val stripped = title
            .replace(Regex("""\s*[\(\[][^\)\]]*[\)\]]"""), "")
            .trim()
        if (stripped != title && stripped.isNotBlank()) {
            val r4 = tryFetch(artist, stripped)
            if (r4 != null) return r4
            val r5 = tryFetch("", stripped)
            if (r5 != null) return r5
        }

        // 6. cleaned title (strips feat / remaster / version) + artist
        val cleaned = cleanTitle(title)
        if (cleaned != title && cleaned.isNotBlank()) {
            val r6 = tryFetch(artist, cleaned)
            if (r6 != null) return r6
        }

        return null
    }

    /** Strips common suffixes that can prevent a match on lyrics providers. */
    private fun cleanTitle(title: String): String {
        return title
            .replace(Regex("""\s*\([^)]*\bfeat[^)]*\)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\[[^\]]*\bfeat[^\]]*\]""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\([^)]*\bremaster[^)]*\)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\[[^\]]*\bremaster[^\]]*\]""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\([^)]*\bversion[^)]*\)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\[[^\]]*\bversion[^\]]*\]""", RegexOption.IGNORE_CASE), "")
            .trim()
    }
}
