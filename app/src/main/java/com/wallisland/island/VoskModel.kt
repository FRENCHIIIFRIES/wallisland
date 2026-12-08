package com.wallisland.island

import android.content.Context
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * The wake word's speech model: Vosk's small English model (about 40 MB), downloaded once the first time
 * the wake word is switched on and kept on the phone. Everything it hears is recognised on the phone.
 */
object VoskModel {
    private const val URL_EN = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
    private const val DIR = "vosk-en"
    private const val DONE = ".ready"

    /** 0..100 while downloading, -1 otherwise. */
    @Volatile var progress = -1
        private set

    /** What went wrong last time, if anything. */
    @Volatile var error = ""
        private set

    @Volatile private var downloading = false
    private var model: Model? = null
    private var words: Set<String>? = null

    private fun dir(ctx: Context) = File(ctx.filesDir, DIR)

    fun ready(ctx: Context) = File(dir(ctx), DONE).exists()

    fun downloading() = downloading

    /** Starts the download in the background (once); [done] runs on that thread with the outcome. */
    fun download(ctx: Context, done: (Boolean) -> Unit = {}) {
        if (ready(ctx)) return done(true)
        synchronized(this) {
            if (downloading) return
            downloading = true
        }
        val app = ctx.applicationContext
        Thread {
            val ok = try {
                fetch(app)
                error = ""
                true
            } catch (e: Exception) {
                error = e.message ?: "Download failed"
                false
            } finally {
                progress = -1
                downloading = false
            }
            done(ok)
        }.apply { name = "vosk-download"; start() }
    }

    private fun fetch(ctx: Context) {
        val zip = File(ctx.cacheDir, "vosk-en.zip")
        progress = 0
        val conn = URL(URL_EN).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        try {
            if (conn.responseCode !in 200..299) throw java.io.IOException("The model server said ${conn.responseCode}")
            val total = conn.contentLengthLong.coerceAtLeast(1)
            conn.inputStream.use { input ->
                zip.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        progress = (got * 100 / total).toInt().coerceIn(0, 99)
                    }
                }
            }
        } catch (e: java.io.IOException) {
            throw java.io.IOException("Couldn't download the speech model (${e.message})")
        } finally {
            conn.disconnect()
        }
        // Unpack into a fresh folder, dropping the zip's top-level folder name.
        val target = dir(ctx)
        val tmp = File(ctx.filesDir, "$DIR.tmp")
        tmp.deleteRecursively()
        tmp.mkdirs()
        val root = tmp.canonicalPath + File.separator
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val name = e.name.substringAfter('/', "")
                if (name.isEmpty()) continue
                val out = File(tmp, name)
                // Never write outside the folder, whatever the archive says.
                if (!out.canonicalPath.startsWith(root)) continue
                if (e.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { z.copyTo(it) }
                }
            }
        }
        zip.delete()
        target.deleteRecursively()
        if (!tmp.renameTo(target)) throw java.io.IOException("Couldn't unpack the speech model")
        File(target, DONE).writeText("ok")
        progress = 100
    }

    /** The loaded model (a second or two the first time). Blocking. */
    @Synchronized
    fun load(ctx: Context): Model {
        model?.let { return it }
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        return Model(dir(ctx).absolutePath).also { model = it }
    }

    /** Whether the model has this word (names it doesn't know can't be listened for). */
    @Synchronized
    fun knows(ctx: Context, word: String): Boolean {
        val w = word.lowercase().trim()
        if (w.isEmpty()) return false
        val set = words ?: try {
            File(dir(ctx), "graph/words.txt").takeIf { it.exists() }?.useLines { lines ->
                lines.map { it.substringBefore(' ') }.toHashSet()
            }
        } catch (_: Exception) {
            null
        }.also { words = it }
        // Without a word list, assume it does and let it try.
        return set == null || w.split(' ').all { it in set }
    }
}
