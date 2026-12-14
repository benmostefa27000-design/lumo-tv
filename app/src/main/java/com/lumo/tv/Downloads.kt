package com.lumo.tv

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Téléchargements hors ligne (téléphone).
 * Qualités : "orig" (fichier d'origine), "light" (HEVC 720p ≈ 480 Mo/h, très bonne image), "xlight" (HEVC 540p ≈ 290 Mo/h).
 * Les versions légères sont d'abord téléchargées, puis recompressées sur le téléphone (Media3 Transformer).
 */
data class DlItem(
    val key: String,          // "vod_123" ou "ep_456" (même clé que la progression de lecture)
    val kind: String,         // "movie" | "episode"
    val itemId: String,       // id du film ou de l'épisode
    val title: String,        // titre du film / de la série
    val subtitle: String,     // "S1 É3 · Titre" pour un épisode
    val img: String,
    val ext: String,
    val url: String,          // adresse du flux d'origine
    val quality: String,
    val state: String = "queued",   // queued | downloading | compressing | done | error
    val progress: Float = 0f,
    val bytes: Long = 0,
    val path: String = "",
    val error: String = "",
    val note: String = "",
    // Épisode : de quoi relancer la lecture hors ligne
    val seriesId: String = "",
    val season: Int = 0,
    val num: Int = 0,
    val epTitle: String = "",
    val added: Long = System.currentTimeMillis(),
    val speed: Long = 0,      // octets/seconde pendant le téléchargement
    val total: Long = 0,      // taille totale attendue
    val etaSec: Long = 0,     // temps restant estimé pendant la compression
    val notBefore: Long = 0   // enregistrement : ne démarre qu'après cette heure (fin du programme + marge)
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key); put("kind", kind); put("itemId", itemId); put("title", title); put("subtitle", subtitle)
        put("img", img); put("ext", ext); put("url", url); put("quality", quality); put("state", state)
        put("progress", progress.toDouble()); put("bytes", bytes); put("path", path); put("error", error); put("note", note)
        put("seriesId", seriesId); put("season", season); put("num", num); put("epTitle", epTitle); put("added", added); put("total", total); put("notBefore", notBefore)
    }

    companion object {
        fun from(o: JSONObject) = DlItem(
            o.optString("key"), o.optString("kind"), o.optString("itemId"), o.optString("title"), o.optString("subtitle"),
            o.optString("img"), o.optString("ext"), o.optString("url"), o.optString("quality"), o.optString("state"),
            o.optDouble("progress", 0.0).toFloat(), o.optLong("bytes"), o.optString("path"), o.optString("error"), o.optString("note"),
            o.optString("seriesId"), o.optInt("season"), o.optInt("num"), o.optString("epTitle"), o.optLong("added"),
            total = o.optLong("total"), notBefore = o.optLong("notBefore")
        )
    }
}

object Downloads {
    const val CHANNEL = "downloads"
    private const val FILE = "downloads.json"
    private lateinit var app: Context
    val lock = Mutex()   // un seul téléchargement à la fois (les fournisseurs IPTV limitent les connexions)
    val http: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).followRedirects(true).build()
    }

    /** Liste observée par l'interface (mise à jour depuis le travail en arrière-plan). */
    var items by mutableStateOf<List<DlItem>>(emptyList())
        private set

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        items = try {
            val f = File(app.filesDir, FILE)
            if (f.exists()) JSONArray(f.readText()).let { a -> (0 until a.length()).map { DlItem.from(a.getJSONObject(it)) } } else emptyList()
        } catch (_: Exception) { emptyList() }
        // Une appli fermée en plein travail : ces éléments reprendront (WorkManager les relance)
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = app.getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(NotificationChannel(CHANNEL, "Téléchargements", NotificationManager.IMPORTANCE_LOW))
        }
    }

    fun dir(): File = (app.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(app.filesDir, "movies")).also { it.mkdirs() }

    @Synchronized
    private fun save() {
        try {
            val a = JSONArray(); items.forEach { a.put(it.toJson()) }
            File(app.filesDir, FILE).writeText(a.toString())
        } catch (_: Exception) { }
    }

    @Synchronized
    fun update(key: String, f: (DlItem) -> DlItem) {
        items = items.map { if (it.key == key) f(it) else it }
        save()
    }

    fun get(key: String) = items.firstOrNull { it.key == key }

    /** Fichier local prêt à lire pour cette clé (null s'il n'existe pas). */
    fun localPath(key: String): String? = get(key)?.takeIf { it.state == "done" && it.path.isNotBlank() && File(it.path).exists() }?.path

    fun usedBytes(): Long = items.filter { it.state == "done" }.sumOf { it.bytes }

    fun freeBytes(): Long = try { dir().usableSpace } catch (_: Exception) { 0L }

    /** Ajoute à la file et lance le travail. */
    fun enqueue(item: DlItem, wifiOnly: Boolean) {
        val wait = item.notBefore - System.currentTimeMillis()
        synchronized(this) {
            items = items.filterNot { it.key == item.key } + item.copy(state = if (wait > 0) "scheduled" else "queued", progress = 0f, error = "")
            save()
        }
        val b = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf("key" to item.key))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
            .addTag("lumo-dl")
        // Enregistrement programmé : attente jusqu'à la fin du programme (un travail « accéléré » ne peut pas attendre)
        if (wait > 0) b.setInitialDelay(wait, TimeUnit.MILLISECONDS)
        else b.setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        val req = b.build()
        WorkManager.getInstance(app).enqueueUniqueWork("dl_" + item.key, ExistingWorkPolicy.REPLACE, req)
    }

    /** Annule (si en cours) et supprime le fichier. */
    fun remove(key: String) {
        WorkManager.getInstance(app).cancelUniqueWork("dl_$key")
        val it = get(key)
        it?.path?.takeIf { p -> p.isNotBlank() }?.let { p -> File(p).delete() }
        File(dir(), "$key.part").delete(); File(dir(), "$key.part.map").delete(); File(dir(), "$key.src").delete(); File(dir(), "$key.tmp.mp4").delete()
        synchronized(this) { items = items.filterNot { x -> x.key == key }; save() }
    }

    fun retry(key: String, wifiOnly: Boolean) { get(key)?.let { enqueue(it, wifiOnly) } }

    /** Taille du fichier d'origine (en-tête HTTP), ou -1 si le serveur ne la donne pas. */
    suspend fun remoteSize(url: String): Long = withContext(Dispatchers.IO) {
        try {
            http.newCall(Request.Builder().url(url).head().build()).execute().use { r ->
                r.header("Content-Length")?.toLongOrNull()?.takeIf { r.isSuccessful } ?: -1L
            }.let { s ->
                if (s > 0) s else http.newCall(Request.Builder().url(url).header("Range", "bytes=0-0").build()).execute().use { r ->
                    r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L
                }.let { s2 ->
                    if (s2 > 0) s2 else http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                        // On lit juste l'en-tête puis on ferme (rien n'est téléchargé)
                        (r.body?.contentLength() ?: -1L).takeIf { r.isSuccessful && it > 0 } ?: -1L
                    }
                }
            }
        } catch (_: Exception) { -1L }
    }

    /** Durée en secondes depuis le texte « 01:52:00 » (ou « 112 » minutes). */
    fun durationSecs(d: String?): Int {
        if (d.isNullOrBlank()) return 0
        val p = d.split(":").mapNotNull { it.trim().toIntOrNull() }
        return when { p.size >= 3 -> p[0] * 3600 + p[1] * 60 + p[2]; p.size == 2 -> p[0] * 3600 + p[1] * 60; p.size == 1 -> p[0] * 60; else -> 0 }
    }

    // Débits visés (vidéo + son). En H.265 (HEVC), ~2× plus efficace que H.264 : très bonne image à poids réduit
    const val LIGHT_BPS = 950_000 + 128_000    // 720p : ≈ 780 Mo pour un film de 1 h 40
    const val XLIGHT_BPS = 550_000 + 96_000    // 540p : ≈ 470 Mo pour 1 h 40

    /** Estimation de taille pour une qualité (octets, -1 si inconnu). */
    fun estimate(quality: String, origBytes: Long, secs: Int): Long {
        if (quality == "orig") return origBytes
        val bps = if (quality == "light") LIGHT_BPS else XLIGHT_BPS
        // Sans durée connue : estimation à partir de la taille d'origine (≈ 40 % / 20 %)
        val est = if (secs > 0) secs.toLong() * bps / 8 else if (origBytes > 0) (origBytes * (if (quality == "light") 0.3 else 0.18)).toLong() else -1L
        return when {
            est <= 0 -> -1L
            origBytes in 1..est -> origBytes   // déjà plus léger que la cible : on garde l'original
            else -> est
        }
    }

    fun human(b: Long): String = when {
        b <= 0 -> "taille inconnue"
        b >= 1_000_000_000L -> "%.1f Go".format(b / 1e9).replace('.', ',')
        else -> "${(b / 1_000_000L).coerceAtLeast(1)} Mo"
    }

    fun speedText(bps: Long): String = when {
        bps <= 0 -> "…"
        bps >= 1_000_000 -> "%.1f Mo/s".format(bps / 1e6).replace('.', ',')
        else -> "${(bps / 1000).coerceAtLeast(1)} Ko/s"
    }

    fun secsText(sec: Long): String = when { sec < 60 -> "reste < 1 min"; sec < 3600 -> "reste ${sec / 60} min"; else -> "reste ${sec / 3600} h ${"%02d".format((sec % 3600) / 60)}" }

    /** « reste 12 min » d'après la vitesse actuelle. */
    fun etaText(d: DlItem): String {
        if (d.speed <= 0 || d.total <= 0) return ""
        val sec = (d.total - d.bytes).coerceAtLeast(0) / d.speed
        return when { sec < 60 -> "reste < 1 min"; sec < 3600 -> "reste ${sec / 60} min"; else -> "reste ${sec / 3600} h ${"%02d".format((sec % 3600) / 60)}" }
    }

    fun qualityName(q: String) = when (q) { "light" -> "Haute qualité (720p)"; "xlight" -> "Compact (540p)"; else -> "Original" }
}

/** Travail en arrière-plan : télécharge, puis recompresse si besoin. */
class DownloadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    private val nid get() = 4000 + (inputData.getString("key") ?: "").hashCode().and(0xFFF)

    private fun info(title: String, text: String, pct: Int): ForegroundInfo {
        val n = NotificationCompat.Builder(applicationContext, Downloads.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title).setContentText(text)
            .setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(100, pct.coerceIn(0, 100), pct < 0)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(nid, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(nid, n)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = info("Lumo", "Téléchargement…", -1)

    override suspend fun doWork(): Result {
        Downloads.init(applicationContext)
        val first = inputData.getString("key") ?: return Result.failure()
        return Downloads.lock.withLock {
            // Déjà fait par un autre travail (qui enchaîne la file) ?
            if (Downloads.get(first)?.state == "done") return@withLock Result.success()
            // Garde le Wi-Fi et le processeur éveillés pendant le travail (sinon Android ralentit tout écran éteint)
            val ctx = applicationContext
            val wifi = try {
                @Suppress("DEPRECATION")
                (ctx.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
                    .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lumo:dl").apply { setReferenceCounted(false); acquire() }
            } catch (_: Exception) { null }
            val wake = try {
                (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                    .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "lumo:dl").apply { setReferenceCounted(false); acquire(8 * 3600_000L) }
            } catch (_: Exception) { null }
            try { pipeline(first) } finally {
                try { wifi?.release() } catch (_: Exception) { }
                try { wake?.release() } catch (_: Exception) { }
            }
        }
    }

    /**
     * Chaîne de travail : les téléchargements s'enchaînent d'un côté, les compressions de l'autre, EN MÊME TEMPS
     * (la compression d'un film tourne pendant que le suivant se télécharge).
     */
    private suspend fun pipeline(first: String): Result {
        var firstFailed: Exception? = null
        kotlinx.coroutines.coroutineScope {
            val toCompress = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val compressor = launch { for (k in toCompress) compressOne(k) }
            var key: String? = first
            val seen = HashSet<String>()
            while (key != null && !isStopped) {
                seen.add(key)
                try {
                    if (downloadOne(key)) toCompress.send(key)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Exception) { if (key == first) firstFailed = e }
                key = Downloads.items.firstOrNull { it.state == "queued" && it.key !in seen }?.key
                    // Un élément resté « à compresser » (appli fermée en route) : on le reprend aussi
                    ?: Downloads.items.firstOrNull { it.state == "waitcompress" && it.key !in seen }?.key
            }
            toCompress.close()
            compressor.join()
        }
        if (isStopped) throw kotlinx.coroutines.CancellationException("stop")
        val e = firstFailed ?: return Result.success()
        return if (runAttemptCount < 3 && e !is HttpError) Result.retry() else Result.failure()
    }

    private fun labelOf(d: DlItem) = if (d.kind == "episode") "${d.title} · ${d.subtitle}" else d.title

    /** Étape 1 : télécharge. Renvoie true s'il faut ensuite compresser. */
    private suspend fun downloadOne(key: String): Boolean {
        val item0 = Downloads.get(key) ?: return false
        val label = labelOf(item0)
        try { setForeground(info(label, "Téléchargement…", 0)) } catch (_: Exception) { }
        val dir = Downloads.dir()
        val src = File(dir, "$key.src")
        try {
            if (!src.exists()) {
                val part = File(dir, "$key.part")
                download(item0.url, part, alive = { Downloads.get(key) != null }) { done, total, speed ->
                    val p = if (total > 0) done.toFloat() / total else 0f
                    Downloads.update(key) { it.copy(state = "downloading", progress = p, bytes = done, speed = speed, total = total) }
                    try { setForegroundAsync(info(label, "Téléchargement · ${(p * 100).toInt()} % · ${Downloads.speedText(speed)}", (p * 100).toInt())) } catch (_: Exception) { }
                }
                part.renameTo(src)
            }
            if (item0.quality == "orig") {
                val finalFile = File(dir, "$key.${item0.ext.ifBlank { "mp4" }}")
                src.renameTo(finalFile)
                Downloads.update(key) { it.copy(state = "done", progress = 1f, path = finalFile.absolutePath, bytes = finalFile.length(), speed = 0, error = "", note = "") }
                return false
            }
            Downloads.update(key) { it.copy(state = "waitcompress", progress = 0f, speed = 0) }
            return true
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Removed) {
            listOf("$key.part", "$key.part.map", "$key.src", "$key.tmp.mp4").forEach { File(dir, it).delete() }
            return false
        } catch (e: Exception) {
            val msg = when {
                e.message?.contains("ENOSPC") == true || e.message?.contains("No space") == true -> "Plus de place sur le téléphone"
                e is HttpError -> "Le serveur a refusé (${e.code}). Arrête la lecture en cours et réessaie."
                else -> "Connexion interrompue"
            }
            Downloads.update(key) { it.copy(state = "error", error = msg, speed = 0) }
            throw e
        }
    }

    /** Étape 2 : recompression HEVC (si elle échoue, on garde l'original avec une note). */
    private suspend fun compressOne(key: String) {
        val item0 = Downloads.get(key) ?: return
        val label = labelOf(item0)
        val dir = Downloads.dir()
        val src = File(dir, "$key.src")
        if (!src.exists()) return
        val q = item0.quality
        val height = if (q == "light") 720 else 540
        val bps = if (q == "light") Downloads.LIGHT_BPS else Downloads.XLIGHT_BPS
        val finalFile = File(dir, "$key.mp4")
        val tmp = File(dir, "$key.tmp.mp4")
        try {
            Downloads.update(key) { it.copy(state = "compressing", progress = 0f, etaSec = 0) }
            val ok = try {
                val t0 = System.currentTimeMillis()
                transcode(src, tmp, height, bps - 128_000, alive = { Downloads.get(key) != null }) { p ->
                    val el = (System.currentTimeMillis() - t0) / 1000
                    val eta = if (p > 0.02f) (el * (1 - p) / p).toLong() else 0L
                    Downloads.update(key) { it.copy(state = "compressing", progress = p, etaSec = eta) }
                    val txt = "Compression · ${(p * 100).toInt()} %" + (if (eta > 0) " · ${Downloads.secsText(eta)}" else "")
                    try { setForegroundAsync(info(label, txt, (p * 100).toInt())) } catch (_: Exception) { }
                }
                true
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException || e is Removed) throw e; false }
            var note = ""
            val path: String
            if (ok && tmp.length() in 1 until src.length()) {
                src.delete(); tmp.renameTo(finalFile); path = finalFile.absolutePath
            } else {
                // Compression impossible (son AC3/DTS non lisible par le téléphone, etc.) ou inutile : on garde l'original
                tmp.delete()
                val orig = File(dir, "$key.${item0.ext.ifBlank { "mkv" }}")
                src.renameTo(orig); path = orig.absolutePath
                note = if (ok) "Déjà léger : gardé tel quel" else "Compression impossible sur ce téléphone : gardé en qualité d'origine"
            }
            Downloads.update(key) { it.copy(state = "done", progress = 1f, path = path, bytes = File(path).length(), note = note, error = "", etaSec = 0) }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Removed) {
            listOf("$key.src", "$key.tmp.mp4").forEach { File(dir, it).delete() }
        }
    }

    class HttpError(val code: Int) : Exception("HTTP $code")

    class Removed : Exception("removed")

    /**
     * Téléchargement rapide : le fichier est découpé en morceaux de 8 Mo récupérés sur plusieurs connexions en parallèle
     * (les serveurs IPTV brident souvent chaque connexion). Si le serveur refuse les connexions en plus, on continue avec
     * celles qui marchent (au minimum une). Reprise possible : les morceaux finis sont notés dans un fichier « .map ».
     */
    private suspend fun download(url: String, part: File, alive: () -> Boolean, onProgress: (Long, Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        val total = rangeTotal(url)
        if (total <= 0) { single(url, part, alive, onProgress); return@withContext }
        val chunk = 8L * 1024 * 1024
        val n = ((total + chunk - 1) / chunk).toInt()
        val mapFile = File(part.path + ".map")
        val doneSet = java.util.Collections.synchronizedSet(HashSet<Int>())
        if (part.exists() && part.length() == total && mapFile.exists()) mapFile.readLines().mapNotNullTo(doneSet) { it.trim().toIntOrNull() }
        else { mapFile.delete(); java.io.RandomAccessFile(part, "rw").use { it.setLength(total) } }
        val queue = java.util.concurrent.ConcurrentLinkedQueue((0 until n).filter { it !in doneSet })
        val got = java.util.concurrent.atomic.AtomicLong(doneSet.sumOf { i -> minOf(chunk, total - i * chunk) })
        val active = java.util.concurrent.atomic.AtomicInteger(0)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val fatal = java.util.concurrent.atomic.AtomicReference<Exception?>(null)
        java.io.RandomAccessFile(part, "rw").use { raf ->
            val ch = raf.channel
            kotlinx.coroutines.coroutineScope {
                // Suivi de la vitesse (moyenne glissante) et de l'avancement
                launch {
                    var lastB = got.get(); var lastT = System.currentTimeMillis(); var spd = 0.0
                    while (running.get()) {
                        kotlinx.coroutines.delay(1000)
                        val now = System.currentTimeMillis(); val b = got.get()
                        val inst = (b - lastB) * 1000.0 / (now - lastT).coerceAtLeast(1)
                        spd = if (spd == 0.0) inst else spd * 0.7 + inst * 0.3
                        lastB = b; lastT = now
                        onProgress(b, total, spd.toLong())
                    }
                }
                val workers = (0 until 4).map { w ->
                    launch {
                        kotlinx.coroutines.delay(w * 400L)   // démarrage décalé : on voit vite si le serveur refuse
                        active.incrementAndGet()
                        var fails = 0
                        try {
                            while (fatal.get() == null) {
                                val idx = queue.poll() ?: break
                                val start = idx * chunk; val end = minOf(total, start + chunk) - 1
                                var wrote = 0L
                                try {
                                    val req = Request.Builder().url(url).header("Range", "bytes=$start-$end").build()
                                    Downloads.http.newCall(req).execute().use { r ->
                                        if (r.code != 206) throw HttpError(r.code)
                                        val inp = r.body?.byteStream() ?: throw HttpError(r.code)
                                        val buf = ByteArray(128 * 1024)
                                        var pos = start
                                        while (true) {
                                            if (isStopped) throw kotlinx.coroutines.CancellationException("stop")
                                            if (!alive()) throw Removed()
                                            val k = inp.read(buf); if (k < 0) break
                                            ch.write(java.nio.ByteBuffer.wrap(buf, 0, k), pos)
                                            pos += k; wrote += k; got.addAndGet(k.toLong())
                                        }
                                        if (pos != end + 1) throw java.io.IOException("morceau incomplet")
                                    }
                                    doneSet.add(idx)
                                    synchronized(mapFile) { mapFile.appendText("$idx\n") }
                                    fails = 0
                                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                                } catch (e: Removed) { fatal.set(e); throw kotlinx.coroutines.CancellationException("removed")
                                } catch (e: Exception) {
                                    got.addAndGet(-wrote); queue.add(idx)
                                    // Connexion en trop refusée : on laisse les autres continuer
                                    if (active.get() > 1) break
                                    if (++fails >= 6) { fatal.set(e); break }
                                    kotlinx.coroutines.delay(2000L * fails)
                                }
                            }
                        } finally { active.decrementAndGet() }
                    }
                }
                workers.forEach { it.join() }
                running.set(false)
            }
        }
        if (isStopped) throw kotlinx.coroutines.CancellationException("stop")
        fatal.get()?.let { throw it }
        if (doneSet.size < n) throw java.io.IOException("téléchargement incomplet")
        mapFile.delete()
        onProgress(total, total, 0)
    }

    /** Taille totale si le serveur accepte les plages (réponse 206), sinon -1. */
    private fun rangeTotal(url: String): Long = try {
        Downloads.http.newCall(Request.Builder().url(url).header("Range", "bytes=0-0").build()).execute().use { r ->
            if (r.code == 206) r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L else -1L
        }
    } catch (_: Exception) { -1L }

    /** Repli : une seule connexion (serveur sans plages). */
    private fun single(url: String, part: File, alive: () -> Boolean, onProgress: (Long, Long, Long) -> Unit) {
        File(part.path + ".map").delete()
        val have = if (part.exists()) part.length() else 0L
        val req = Request.Builder().url(url).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
        Downloads.http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw HttpError(r.code)
            val resumed = r.code == 206
            val body = r.body ?: throw HttpError(r.code)
            val total = if (resumed) have + body.contentLength() else body.contentLength()
            var done = if (resumed) have else 0L
            FileOutputStream(part, resumed).use { out ->
                body.byteStream().use { inp ->
                    val buf = ByteArray(256 * 1024)
                    var last = System.currentTimeMillis(); var lastB = done
                    while (true) {
                        if (isStopped) throw kotlinx.coroutines.CancellationException("stop")
                        if (!alive()) throw Removed()
                        val k = inp.read(buf); if (k < 0) break
                        out.write(buf, 0, k); done += k
                        val now = System.currentTimeMillis()
                        if (now - last >= 1000) { onProgress(done, total, (done - lastB) * 1000 / (now - last)); last = now; lastB = done }
                    }
                }
            }
            onProgress(done, total, 0)
        }
    }

    /** Recompression H.265 (HEVC) + AAC à la hauteur demandée (le travail se fait sur le fil principal, comme Media3 le demande). */
    private suspend fun transcode(input: File, output: File, height: Int, videoBps: Int, alive: () -> Boolean, onProgress: (Float) -> Unit) = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine<Unit> { cont ->
            val ctx = applicationContext
            val h = Handler(Looper.getMainLooper())
            val enc = DefaultEncoderFactory.Builder(ctx)
                .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(videoBps).build())
                .setEnableFallback(true)
                .build()
            val t = Transformer.Builder(ctx)
                .setVideoMimeType(MimeTypes.VIDEO_H265)   // HEVC (repli automatique si le téléphone ne sait pas l'encoder)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(enc)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) { if (cont.isActive) cont.resume(Unit) }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        if (cont.isActive) cont.resumeWithException(exportException)
                    }
                })
                .build()
            val edited = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
                .setEffects(Effects(listOf(), listOf(Presentation.createForHeight(height))))
                .build()
            t.start(edited, output.absolutePath)
            val holder = ProgressHolder()
            val tick = object : Runnable {
                override fun run() {
                    if (!cont.isActive) return
                    if (!alive()) { try { t.cancel() } catch (_: Exception) { }; cont.resumeWithException(Removed()); return }
                    if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress / 100f)
                    h.postDelayed(this, 1000)
                }
            }
            h.post(tick)
            cont.invokeOnCancellation { h.post { h.removeCallbacks(tick); try { t.cancel() } catch (_: Exception) { } } }
        }
    }
}
