package com.wallisland.island

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * "What song is this?": a few seconds of audio go to AudD, a music-recognition service (a few tries a day
 * work without a key; an AudD key gives more). If it doesn't know, or the free tries are used up, Gemini
 * listens instead when there's a Google AI key: less exact than a fingerprint, but fine for songs with
 * vocals.
 */
object SongId {
    data class Song(val title: String, val artist: String, val via: String, val link: String? = null)

    /** What the last attempt did, for the card and Troubleshoot. */
    @Volatile var log = "Not used yet"
        private set

    /** 16-bit mono PCM to a WAV file. */
    fun wav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(sampleRate)
            .putInt(sampleRate * 2).putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(pcm.size)
        return header.array() + pcm
    }

    /** Keeps a found song in the island's recent list, so it can be found again later. */
    fun remember(ctx: Context, song: Song) {
        val q = query(song)
        val pi = android.app.PendingIntent.getActivity(
            ctx, q.hashCode(),
            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(spotifyWeb(q))),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        IslandHub.addQuiet(
            Notice(
                key = "song:" + android.os.SystemClock.uptimeMillis(), pkg = ctx.packageName, appName = "Song ID",
                title = song.title, text = song.artist, icon = ctx.getDrawable(R.drawable.ic_stat_island), avatar = null,
                intent = pi, autoCancel = false, color = Look.accent,
            ),
        )
    }

    /** Opens the song in Spotify (the app, else the website) or YouTube Music. */
    fun open(ctx: Context, song: Song, spotify: Boolean) {
        val q = query(song)
        val tries = if (spotify) listOf("spotify:search:$q", spotifyWeb(q))
        else listOf("https://music.youtube.com/search?q=" + android.net.Uri.encode(q))
        for (uri in tries) {
            try {
                ctx.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(uri))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                return
            } catch (_: Exception) {
            }
        }
    }

    private fun query(song: Song) = "${song.title} ${song.artist}".trim()

    private fun spotifyWeb(q: String) = "https://open.spotify.com/search/" + android.net.Uri.encode(q)

    /** Blocking: call off the main thread. Null when neither service recognised it. */
    fun identify(ctx: Context, wav: ByteArray): Song? {
        val audd = try {
            audd(Prefs(ctx).auddToken, wav)
        } catch (e: Exception) {
            log = "AudD: ${e.message}"
            null
        }
        if (audd != null) return audd
        if (!Gemini.hasKey(ctx)) return null
        return try {
            gemini(ctx, wav)
        } catch (e: Exception) {
            log = "Gemini: ${e.message}"
            null
        }
    }

    private fun audd(token: String, wav: ByteArray): Song? {
        val boundary = "----wallisland" + System.nanoTime()
        val body = ByteArrayOutputStream()
        fun field(name: String, value: String) {
            body.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        if (token.isNotBlank()) field("api_token", token)
        field("return", "spotify")
        body.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"clip.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
        body.write(wav)
        body.write("\r\n--$boundary--\r\n".toByteArray())

        val conn = URL("https://api.audd.io/").openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            val text = (if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val json = JSONObject(text)
            if (json.optString("status") != "success") {
                log = "AudD: " + (json.optJSONObject("error")?.optString("error_message") ?: "error").take(80)
                return null
            }
            val r = json.optJSONObject("result") ?: run { log = "AudD didn't know it"; return null }
            val title = r.optString("title")
            if (title.isBlank()) return null
            log = "Found by AudD"
            return Song(title, r.optString("artist"), "AudD", r.optString("song_link").takeIf { it.startsWith("http") })
        } finally {
            conn.disconnect()
        }
    }

    private fun gemini(ctx: Context, wav: ByteArray): Song? {
        val schema = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put("found", JSONObject().put("type", "boolean"))
                    .put("title", JSONObject().put("type", "string"))
                    .put("artist", JSONObject().put("type", "string")),
            )
            .put("required", JSONArray().put("found").put("title").put("artist"))
        val out = Gemini.json(
            ctx,
            "You identify recorded music. Name the song only if you genuinely recognise it from the lyrics or the " +
                "melody; otherwise set found to false. Never guess.",
            "Which song is playing in this recording?",
            schema,
            audio = wav,
        )
        if (!out.optBoolean("found") || out.optString("title").isBlank()) {
            log = "Gemini didn't recognise it"
            return null
        }
        log = "Found by Gemini"
        return Song(out.optString("title").trim(), out.optString("artist").trim(), "Gemini")
    }
}
