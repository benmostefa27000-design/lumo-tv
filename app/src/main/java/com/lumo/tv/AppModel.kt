package com.lumo.tv

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.lumo.tv.data.*
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import java.util.concurrent.TimeUnit

enum class Tab(val label: String) { Home("Accueil"), Live("TV en direct"), Movies("Films"), Series("Séries"), MyList("Ma liste"), Settings("Réglages") }

sealed interface Playable {
    data class Live(val list: List<LiveStream>, val index: Int) : Playable
    data class Movie(val vod: Vod, val fromStart: Boolean = false) : Playable
    data class Ep(val series: Series, val episodes: List<Episode>, val index: Int, val fromStart: Boolean = false) : Playable
    data class Replay(val stream: LiveStream, val entry: EpgEntry) : Playable
}

sealed interface Screen {
    data object Login : Screen
    data object Profiles : Screen
    data class ProfileEdit(val profile: Profile?) : Screen
    data object Main : Screen
    data class MovieDetail(val vod: Vod) : Screen
    data class SeriesDetail(val series: Series) : Screen
    data class ChannelGuide(val stream: LiveStream, val list: List<LiveStream>) : Screen
    data class Player(val item: Playable) : Screen
    data object Search : Screen
    /** Films et épisodes téléchargés sur le téléphone. */
    data object Downloads : Screen
    /** Guide TV en grille (chaînes × heures) pour une liste de chaînes. */
    data class TvGuide(val list: List<LiveStream>, val title: String) : Screen
    data object Sport : Screen
    /** Multivision : plusieurs chaînes à l'écran. */
    data object Multiview : Screen
    data object Categories : Screen
    data object Sources : Screen
    data object DeletedCategories : Screen
    data object PairPhone : Screen
    data object PinCheck : Screen
    data class Remote(val deviceId: String, val name: String) : Screen
}

data class TvDevice(val id: String, val name: String)

data class UpdateInfo(val version: Int, val url: String)

class AppModel(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    /** Client réservé à la vidéo : aucune connexion gardée ouverte en réserve, pour que le fournisseur
     *  voie tout de suite que l'écran est libéré quand on arrête la lecture. */
    val mediaHttp: OkHttpClient = http.newBuilder()
        .dispatcher(okhttp3.Dispatcher())
        .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
        .build()

    /** Ferme net toutes les connexions vidéo encore ouvertes. */
    fun closeMediaConnections() {
        try { mediaHttp.dispatcher.cancelAll() } catch (_: Exception) { }
        try { mediaHttp.connectionPool.evictAll() } catch (_: Exception) { }
    }

    val store = Store(context)
    init { com.lumo.tv.data.TmdbArt.init(context, http); com.lumo.tv.data.TmdbArt.key = store.tmdbKey() }
    val sync = SyncClient(BuildConfig.SYNC_URL, http)
    /** Résumé du dernier plantage (déclaré AVANT les blocs init : sinon plantage en boucle au démarrage). */
    var crashText by mutableStateOf<String?>(null)

    val isTv: Boolean = run {
        val pm = context.packageManager
        val ui = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        ui == Configuration.UI_MODE_TYPE_TELEVISION ||
            pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            pm.hasSystemFeature("amazon.hardware.fire_tv") ||
            !pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
    }

    var client: XtreamClient? = null
        private set
    var auth by mutableStateOf<AuthInfo?>(null)

    // Catalogues
    var liveCats by mutableStateOf<List<Category>>(emptyList())
    var live by mutableStateOf<List<LiveStream>>(emptyList())
    var vodCats by mutableStateOf<List<Category>>(emptyList())
    var vods by mutableStateOf<List<Vod>>(emptyList())
    var seriesCats by mutableStateOf<List<Category>>(emptyList())
    var series by mutableStateOf<List<Series>>(emptyList())
    var loading by mutableStateOf(false)
    var loadError by mutableStateOf<String?>(null)

    // Navigation
    val stack = mutableStateListOf<Screen>()
    var tab by mutableStateOf(Tab.Home)
    val current: Screen get() = stack.lastOrNull() ?: Screen.Login

    var toast by mutableStateOf<String?>(null)
    var syncState by mutableStateOf(if (sync.enabled) "En attente" else "Désactivée")
    var update by mutableStateOf<UpdateInfo?>(null)

    /** Mini-lecteur (image dans l'image) et appli en arrière-plan. */
    var pip by mutableStateOf(false)

    // Mini-lecteur (PiP) : boutons ⏮ ⏯ ⏭ dans la petite fenêtre
    var pipPlaying = true
    var pipCanStep = false
    var onPipStateChanged: (() -> Unit)? = null
    val pipEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
    fun updatePip(playing: Boolean, canStep: Boolean) {
        if (playing == pipPlaying && canStep == pipCanStep) return
        pipPlaying = playing; pipCanStep = canStep
        onPipStateChanged?.invoke()
    }
    var appStopped by mutableStateOf(false)

    /** Ordres de télécommande reçus du téléphone (lecture/pause, chaîne…). */
    val remoteEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)

    init {
        val acc = store.account
        if (acc == null) {
            stack.add(Screen.Login)
        } else {
            client = XtreamClient(acc, http, context.filesDir)
            // Profil Enfants verrouillé : on reste dessus au redémarrage.
            val p = profile
            stack.add(if (p != null && p.kids && store.pin().isNotEmpty()) Screen.Main else Screen.Profiles)
            loadCatalog(false)
            if (prefsSyncKeyMissing()) { store.syncKey = acc.key(); store.syncSecret = acc.fullKey() }
            scope.launch(Dispatchers.IO) {
                try { val a = client?.auth(); withContext(Dispatchers.Main) { auth = a } } catch (_: Exception) { }
                syncNow()
                withContext(Dispatchers.Main) { ensureSourceRegistered(acc) }
            }
        }
        scope.launch(Dispatchers.IO) { try { java.io.File(context.cacheDir, "xtream").deleteRecursively() } catch (_: Exception) { } }  // ancien emplacement du catalogue
        startSyncLoop()
        startCommandListener()
        try { sendPendingCrash() } catch (_: Throwable) { try { Crash.clear(context) } catch (_: Throwable) { } }
        scope.launch { kotlinx.coroutines.delay(if (isTv) 25_000 else 8_000); checkUpdate(silent = true) }
    }

    // ---------- Navigation ----------

    fun go(s: Screen) { stack.add(s) }
    fun back(): Boolean {
        if (stack.size <= 1) return false
        stack.removeAt(stack.lastIndex)
        return true
    }
    fun reset(s: Screen) { stack.clear(); stack.add(s) }

    fun showToast(msg: String) {
        toast = msg
        scope.launch { delay(3500); if (toast == msg) toast = null }
    }

    // ---------- Compte ----------

    suspend fun login(acc: Account): String? = withContext(Dispatchers.IO) {
        try {
            val c = XtreamClient(acc, http, context.filesDir)
            val a = c.auth()
            if (!a.ok) return@withContext a.message
            withContext(Dispatchers.Main) {
                if (store.syncKey.isBlank() || store.account == null) {
                    if (prefsSyncKeyMissing()) { store.syncKey = acc.key(); store.syncSecret = acc.fullKey() }
                }
                store.account = acc
                client = c
                auth = a
            }
            syncNow()
            withContext(Dispatchers.Main) { ensureSourceRegistered(acc) }
            withContext(Dispatchers.Main) {
                if (store.profiles().isEmpty()) {
                    commit(store.saveProfile(Profile("p_${System.currentTimeMillis()}", "Profil 1", 0xFF2F6FD6, false, 0)))
                }
                reset(Screen.Profiles)
                loadCatalog(true)
            }
            null
        } catch (e: Exception) {
            "Connexion impossible : ${e.message ?: "erreur réseau"}"
        }
    }

    private fun prefsSyncKeyMissing(): Boolean =
        context.getSharedPreferences("lumo", Context.MODE_PRIVATE).getString("syncKey", null).isNullOrBlank()

    // ---------- Sources (plusieurs abonnements, une à la fois) ----------

    val sources: List<Source> get() { store.version; return store.sources() }
    val activeSourceKey: String get() { store.version; return store.account?.key() ?: "" }

    /** La source en cours est ajoutée à la liste si elle n'y est pas encore. */
    fun ensureSourceRegistered(acc: Account) {
        // Les identifiants encore en clair dans la synchro sont re-chiffrés
        store.plainSources().forEach { commit(store.saveSource(it)) }
        if (store.sources().none { it.account.key() == acc.key() }) {
            val name = auth?.let { "Abonnement principal" } ?: "Abonnement"
            commit(store.saveSource(Source("s_" + acc.key().take(10), if (store.sources().isEmpty()) name else acc.server.substringAfter("//").substringBefore(":"), acc)))
        }
    }

    /** Ajoute une source après avoir vérifié qu'elle fonctionne. Renvoie un message d'erreur, ou null. */
    suspend fun addSource(name: String, acc: Account): String? = withContext(Dispatchers.IO) {
        try {
            val a = XtreamClient(acc, http, context.filesDir).auth()
            if (!a.ok) return@withContext a.message
            withContext(Dispatchers.Main) {
                commit(store.saveSource(Source("s_" + acc.key().take(10), name.ifBlank { acc.server.substringAfter("//").substringBefore(":") }, acc)))
            }
            null
        } catch (e: Exception) { "Connexion impossible : ${e.message ?: "erreur réseau"}" }
    }

    fun removeSource(src: Source) {
        if (src.account.key() == activeSourceKey) { showToast("C'est la source en cours : passe d'abord sur une autre"); return }
        commit(store.removeSource(src.id))
    }

    /** Passe sur une autre source : le catalogue est rechargé, profils/favoris/synchro restent. */
    suspend fun switchSource(src: Source): String? = withContext(Dispatchers.IO) {
        try {
            val c = XtreamClient(src.account, http, context.filesDir)
            val a = c.auth()
            if (!a.ok) return@withContext a.message
            withContext(Dispatchers.Main) {
                store.account = src.account
                client = c
                auth = a
                live = emptyList(); vods = emptyList(); series = emptyList()
                liveCats = emptyList(); vodCats = emptyList(); seriesCats = emptyList()
                nowPlaying.clear()
                tab = Tab.Home
                reset(Screen.Main)
                loadCatalog(true)
                showToast("Source : ${src.name}")
            }
            null
        } catch (e: Exception) { "Connexion impossible : ${e.message ?: "erreur réseau"}" }
    }

    // ---------- Export M3U (Fermata Auto, VLC…) : seulement les catégories gardées ----------

    /** Liste M3U de la source en cours, limitée aux catégories gardées (le filtre permanent s'applique déjà au catalogue). */
    fun buildM3u(includeVod: Boolean, onlyAuto: Boolean = false): String {
        val acc = store.account ?: return ""
        val c = client ?: return ""
        fun q(v: String) = v.replace("\"", "'").replace("\n", " ")
        val enc = { v: String -> java.net.URLEncoder.encode(v, "UTF-8") }
        val epg = "${acc.server}/xmltv.php?username=${enc(acc.user)}&password=${enc(acc.pass)}"
        val sb = StringBuilder("#EXTM3U url-tvg=\"$epg\" x-tvg-url=\"$epg\"\n")
        val fmt = if (store.liveFormat == "m3u8") "m3u8" else "ts"
        fun liveLine(s: LiveStream, group: String) {
            sb.append("#EXTINF:-1 tvg-id=\"${q(s.epgId)}\" tvg-name=\"${q(s.name)}\" tvg-logo=\"${q(s.icon)}\" group-title=\"${q(group)}\"")
            if (s.archive) sb.append(" catchup=\"xc\" catchup-days=\"${s.archiveDays}\"")
            sb.append(",").append(s.name).append("\n").append(c.liveUrl(s.id, fmt)).append("\n")
        }
        if (onlyAuto) {
            val autoIds = store.favs(pid, "auto")
            sortLive(live.filter { it.id in autoIds }, "tnt").forEach { liveLine(it, "Voiture") }
            return sb.toString()
        }
        val liveCatIds = allowedCatIds("live")
        val favIds = store.favs(pid, "live")
        live.filter { it.id in favIds && it.catId in liveCatIds }.sortedBy { it.num }.forEach { liveLine(it, "★ Favoris") }
        val byCat = live.groupBy { it.catId }
        visibleCats("live").forEach { cat -> byCat[cat.id].orEmpty().sortedBy { it.num }.forEach { liveLine(it, cat.name) } }
        if (includeVod) {
            val vByCat = vods.groupBy { it.catId }
            visibleCats("vod").forEach { cat ->
                vByCat[cat.id].orEmpty().forEach { v ->
                    sb.append("#EXTINF:-1 tvg-name=\"${q(v.name)}\" tvg-logo=\"${q(v.icon)}\" group-title=\"Films · ${q(cat.name)}\",").append(v.name).append("\n")
                        .append(c.vodUrl(v.id, v.ext.ifBlank { "mp4" })).append("\n")
                }
            }
        }
        return sb.toString()
    }

    /** Enregistre la liste dans Téléchargements (Lumo.m3u). Renvoie un message pour l'utilisateur. */
    suspend fun saveM3u(includeVod: Boolean, onlyAuto: Boolean = false): String = withContext(Dispatchers.IO) {
        val text = buildM3u(includeVod, onlyAuto)
        if (text.isBlank()) return@withContext "Aucune source chargée"
        val name = if (onlyAuto) "Lumo-Voiture.m3u" else "Lumo.m3u"
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val r = context.contentResolver
                val col = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
                // Remplace l'ancien fichier s'il existe
                r.delete(col, "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(name))
                val v = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "audio/x-mpegurl")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = r.insert(col, v) ?: return@withContext "Impossible d'enregistrer le fichier"
                r.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                "Enregistré dans Téléchargements/$name"
            } else {
                val dir = context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: return@withContext "Impossible d'enregistrer le fichier"
                java.io.File(dir, name).writeText(text)
                "Enregistré dans ${dir.absolutePath}/$name"
            }
        } catch (e: Exception) { "Erreur : ${e.message}" }
    }

    /** Envoie la liste à une autre appli (Fermata, VLC, fichiers…). */
    suspend fun shareM3u(includeVod: Boolean, onlyAuto: Boolean = false) {
        val text = buildM3u(includeVod, onlyAuto)
        if (text.isBlank()) { showToast("Aucune source chargée"); return }
        val f = withContext(Dispatchers.IO) {
            val dir = java.io.File(context.cacheDir, "exports").apply { mkdirs() }
            java.io.File(dir, if (onlyAuto) "Lumo-Voiture.m3u" else "Lumo.m3u").apply { writeText(text) }
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "com.lumo.tv.files", f)
        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "audio/x-mpegurl"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(android.content.Intent.createChooser(send, "Envoyer la liste M3U").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun logout() {
        store.clearAll()
        client = null
        auth = null
        live = emptyList(); vods = emptyList(); series = emptyList()
        liveCats = emptyList(); vodCats = emptyList(); seriesCats = emptyList()
        reset(Screen.Login)
    }

    // ---------- Catalogue ----------

    private var teamsLoop = false

    /** Une bande-annonce joue sur l'accueil : le défilement automatique des affiches attend. */
    var heroTrailerOn by mutableStateOf(false)

    /** Chaînes de la multivision (4 au plus). */
    val multiview = androidx.compose.runtime.mutableStateListOf<LiveStream>()
    fun openMultiview(add: LiveStream? = null) {
        if (add != null && multiview.none { it.id == add.id } && multiview.size < 4) multiview.add(add)
        if (current is Screen.Player) back()
        go(Screen.Multiview)
    }

    fun loadCatalog(force: Boolean) {
        val c = client ?: return
        loading = true
        loadError = null
        scope.launch {
            try {
                // 1) Démarrage instantané : catalogue déjà enregistré (même s'il a plus de 6 h), chaînes d'abord
                // 2) Puis mise à jour en arrière-plan si besoin, sans bloquer l'écran
                suspend fun pass(f: Boolean) = withContext(Dispatchers.IO) {
                    val lc = c.liveCategories(f)
                    val vc = c.vodCategories(f)
                    val sc = c.seriesCategories(f)
                    withContext(Dispatchers.Main) { liveCats = sortCats(lc); vodCats = sortCats(vc); seriesCats = sortCats(sc) }
                    // Films, séries et chaînes lus en même temps (plusieurs cœurs) : l'accueil s'affiche dès que les films sont prêts
                    kotlinx.coroutines.coroutineScope {
                        launch { val v = c.vods(f); withContext(Dispatchers.Main) { vods = v } }
                        launch { val s = c.series(f); withContext(Dispatchers.Main) { series = s }; checkNewEpisodes(s) }
                        launch { val l = c.liveStreams(f); withContext(Dispatchers.Main) { live = l } }
                    }
                }
                c.staleSeen = false
                c.preferCache = !force
                try { pass(force) } finally { c.preferCache = false }
                loading = false
                warmSearch()
                if (!teamsLoop) {
                    teamsLoop = true
                    scope.launch(Dispatchers.IO) {
                        kotlinx.coroutines.delay(20_000)
                        while (true) { try { checkTeams() } catch (_: Throwable) { }; kotlinx.coroutines.delay(6 * 3600_000L) }
                    }
                }
                if (c.staleSeen) {
                    c.staleSeen = false
                    try { pass(false); warmSearch() } catch (_: Exception) { }
                }
            } catch (e: OutOfMemoryError) {
                loadError = "Catalogue trop lourd pour cet appareil. Supprime des catégories depuis le téléphone (Réglages › Gérer les catégories)."
            } catch (e: Exception) {
                loadError = "Chargement impossible : ${e.message ?: "erreur réseau"}"
            } finally {
                loading = false
            }
        }
    }

    // ---------- Ordre des catégories : français, puis arabe, puis le reste ----------

    private val frCat = Regex("(^|[^a-z])(fr|vf|vff|vfq|vostfr|french|france|fran[cç]ais)([^a-z]|$)", RegexOption.IGNORE_CASE)
    private val arCat = Regex("(^|[^a-z])(ar|arab|arabe|arabic|maghreb|algerie|algérie|maroc|morocco|tunisie|tunisia|egypt|egypte|liban|lebanon|syrie|irak|iraq|khaleej|gulf|saudi|ksa|qatar|osn|mbc|bein)([^a-z]|$)|[\u0600-\u06FF]", RegexOption.IGNORE_CASE)

    fun sortCats(list: List<Category>): List<Category> = list.sortedBy { c ->
        when {
            frCat.containsMatchIn(c.name) -> 0
            arCat.containsMatchIn(c.name) -> 1
            else -> 2
        }
    }

    // ---------- Ordre des chaînes ----------

    /** Numérotation TNT (depuis le 6 juin 2025), puis quelques chaînes Canal+ et payantes. */
    private val tntOrder: Map<String, Int> = mapOf(
        "tf1" to 1, "france2" to 2, "france3" to 3, "france4" to 4, "france5" to 5, "m6" to 6, "arte" to 7,
        "lcp" to 8, "publicsenat" to 8, "lcppublicsenat" to 8, "lachaineparlementaire" to 8, "w9" to 9, "tmc" to 10,
        "tfx" to 11, "gulli" to 12, "bfmtv" to 13, "bfm" to 13, "cnews" to 14, "lci" to 15, "franceinfo" to 16,
        "cstar" to 17, "t18" to 18, "novo19" to 19, "tf1seriesfilms" to 20, "tf1series" to 20, "tf1seriefilms" to 20,
        "lequipe" to 21, "lequipe21" to 21, "6ter" to 22, "rmcstory" to 23, "rmcdecouverte" to 24, "cherie25" to 25,
        "canal+" to 26, "canalplus" to 26, "canal+cinema" to 27, "canal+cinemas" to 27, "canal+sport" to 28, "canal+foot" to 29,
        "canal+series" to 30, "canal+docs" to 31, "canal+kids" to 32, "c8" to 33, "nrj12" to 34, "parispremiere" to 35
    )

    fun tntRank(s: LiveStream): Int {
        val n = client?.normName(s.name) ?: return 999
        tntOrder[n]?.let { return it }
        if (n.startsWith("france3")) return 3
        return 999
    }

    val liveSort: String get() { store.version; return store.liveSort() }
    fun setLiveSort(mode: String) { commit(store.setLiveSort(mode)) }
    val tmdbKey: String get() { store.version; return store.tmdbKey() }
    fun setTmdbKey(k: String) { commit(store.setTmdbKey(k)) }

    // Clé de tri calculée une seule fois par chaîne (avant : recalculée à chaque comparaison → lent sur TV)
    fun sortLive(list: List<LiveStream>, mode: String): List<LiveStream> = when (mode) {
        "az" -> list.map { it to norm(it.name.substringAfter('|').trim()) }.sortedBy { it.second }.map { it.first }
        "num" -> list.sortedBy { if (it.num > 0) it.num else Int.MAX_VALUE }
        "watched" -> {
            val w = store.watchCounts(pid)
            list.map { Triple(it, w[it.id] ?: 0, tntRank(it)) }
                .sortedWith(compareByDescending<Triple<LiveStream, Int, Int>> { it.second }.thenBy { it.third }).map { it.first }
        }
        else -> list.map { it to tntRank(it) }.sortedBy { it.second }.map { it.first }
    }

    // ---------- Profil courant ----------

    val profile: Profile?
        get() {
            store.version
            val list = store.profiles()
            return list.firstOrNull { it.id == store.profileId } ?: list.firstOrNull()
        }

    val pid: String get() = profile?.id ?: "default"

    fun selectProfile(p: Profile) {
        store.profileId = p.id
        tab = Tab.Home
        reset(Screen.Main)
    }

    // ---------- Données synchronisées ----------

    fun commit(c: Change) {
        val sk = store.syncKey.ifBlank { return }
        if (!sync.enabled) return
        scope.launch(Dispatchers.IO) {
            try { sync.apply(sk, c) } catch (_: Exception) { }
        }
    }

    // ---------- Téléchargements (téléphone) ----------
    fun dlForVod(v: Vod): DlItem? {
        val c = client ?: return null
        return DlItem("vod_${v.id}", "movie", v.id, v.name, "", v.icon, v.ext, c.vodUrl(v.id, v.ext), "orig")
    }
    fun dlForEp(s: Series, e: Episode): DlItem? {
        val c = client ?: return null
        val t = com.lumo.tv.data.cleanEpisodeTitle(e.title, s.name)
        return DlItem("ep_${e.id}", "episode", e.id, s.name, "S${e.season} É${e.num}" + (if (t.isNotBlank()) " · $t" else ""),
            e.img.ifBlank { s.cover }, e.ext, c.episodeUrl(e.id, e.ext), "orig", seriesId = s.id, season = e.season, num = e.num, epTitle = e.title)
    }

    fun isFav(kind: String, id: String): Boolean { store.version; return id in store.favs(pid, kind) }
    fun toggleFav(kind: String, id: String) { commit(store.toggleFav(pid, kind, id)) }

    /** Dernière catégorie ouverte (et position dans la liste) par onglet : on y revient après une fiche ou une lecture. */
    val lastCat = mutableMapOf<String, String>()
    /** TV : où entre la sélection quand on appuie sur ▼ depuis les onglets du haut (fourni par l'écran affiché). */
    var tvEntry: androidx.compose.ui.focus.FocusRequester? = null
    val lastPos = mutableMapOf<String, Pair<Int, Int>>()
    val filmListCache = mutableMapOf<String, Pair<List<Vod>, List<Vod>>>()
    /** Moment où l'aperçu vidéo du Direct (TV) a été coupé : le lecteur attend que la connexion soit libérée. */
    @Volatile var previewReleasedAt = 0L

    // ---------- Liste « Voiture » (chaînes légères pour Fermata Auto / Android Auto) ----------

    private val qualityTag = Regex("""(?i)\b(4k|uhd|fhd|hd|sd|lq|hq|hevc|h\.?26[45]|raw|50fps|60fps|backup|vip)\b|[ᴬ-ᵡ]+|\(.*?\)|\[.*?]""")

    /** Nom de base d'une chaîne, sans préfixe pays ni qualité : « FR| TF1 HD RAW » → « tf1 ». */
    private fun baseName(n: String) = n.substringAfter("|", n).replace(qualityTag, " ")
        .lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "")

    /** 0 = le plus léger (LQ/SD) … 5 = le plus lourd (4K/UHD, RAW). */
    private fun qualityRank(n: String): Int {
        val u = n.uppercase()
        var r = when {
            Regex("\\b(LQ|SD)\\b").containsMatchIn(u) -> 0
            Regex("\\b(4K|UHD)\\b").containsMatchIn(u) -> 4
            Regex("\\bFHD\\b").containsMatchIn(u) -> 3
            Regex("\\bHD\\b").containsMatchIn(u) -> 2
            else -> 1
        }
        if (u.contains("RAW") || n.contains("ᴿᴬᵂ")) r += 1
        return r
    }

    // ---------- Versions d'un même film (VF, VOSTFR, 4K…) regroupées ----------

    private val versionTag = Regex("""(?i)\b(vostfr|vost|vff|vfq|vfi|vf|multi|truefrench|french|subfrench|4k|uhd|fhd|hd|sd|hdr|hdr10|dv|3d|imax|hevc|x265|1080p|720p|2160p)\b""")

    /** Clé d'un film : titre nettoyé + année (« FR - Malfaisante (2026) » et « VOSTFR - Malfaisante 4K (2026) » → même clé). */
    private val filmKeys = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun filmKey(name: String): String = filmKeys.getOrPut(name) {
        val (n, y) = com.lumo.tv.data.TmdbArt.split(name)
        val base = java.text.Normalizer.normalize(n.replace(versionTag, " ").lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "").replace(Regex("[^\\p{L}\\p{N}]+"), "")
        "$base|$y"
    }

    // Calculé en arrière-plan une fois le catalogue chargé (des milliers de films : jamais sur l'écran)
    private var versionsMapState by mutableStateOf<Map<String, List<Vod>>>(emptyMap())
    private fun prepareVersions(list: List<Vod>) {
        scope.launch(Dispatchers.Default) {
            val map = try { list.groupBy { filmKey(it.name) }.filterValues { it.size > 1 } } catch (_: Exception) { emptyMap() }
            withContext(Dispatchers.Main) { versionsMapState = map }
        }
    }

    /** Toutes les versions disponibles d'un film (lui compris). */
    fun versionsOf(v: Vod): List<Vod> = versionsMapState[filmKey(v.name)] ?: listOf(v)

    /** Versions d'un seul film, trouvées tout de suite : on ne compare que les titres qui contiennent son mot le plus long. */
    private val versionsFound = java.util.concurrent.ConcurrentHashMap<String, List<Vod>>()
    suspend fun findVersions(v: Vod): List<Vod> = withContext(Dispatchers.Default) {
        val key = filmKey(v.name)
        versionsFound[key]?.let { return@withContext it }
        versionsMapState[key]?.let { return@withContext it }
        val word = com.lumo.tv.data.TmdbArt.split(v.name).first.split(Regex("[^\\p{L}\\p{N}]+")).maxByOrNull { it.length }.orEmpty()
        val list = if (word.length < 2) listOf(v) else vods.filter { it.name.contains(word, ignoreCase = true) && filmKey(it.name) == key }.ifEmpty { listOf(v) }
        versionsFound[key] = list
        list
    }

    /** Retrouve dans le catalogue des films donnés par leur titre TMDB (version française en priorité). */
    private var titleIndex: Pair<List<Vod>, Map<String, Vod>>? = null
    suspend fun matchTitles(titles: List<Pair<String, String>>): List<Vod> = withContext(Dispatchers.Default) {
        val cur = vods
        val idx = titleIndex?.takeIf { it.first === cur }?.second ?: run {
            val map = HashMap<String, Vod>()
            val ok = allowedCatIds("vod")
            cur.asSequence().filter { it.catId in ok }.sortedBy { if (it.name.trim().startsWith("FR", true)) 0 else 1 }.forEach { v ->
                val b = filmKey(v.name).substringBefore("|")
                if (b.isNotBlank() && b !in map) map[b] = v
            }
            titleIndex = cur to map
            map
        }
        titles.mapNotNull { (t, o) -> idx[filmKey(t).substringBefore("|")] ?: idx[filmKey(o).substringBefore("|")] }.distinctBy { it.id }
    }

    // ---------- Sport : matchs du jour trouvés dans le guide ----------

    data class SportEvent(val stream: LiveStream, val entry: EpgEntry)
    private val sportChan = Regex("(?i)(sport|bein|canal\\+? ?(sport|foot)|rmc|eurosport|equipe|équipe|dazn|foot|ssc|alkass|kass|ad sport|abu ?dhabi|on time|arryadia|eleven|golf|automoto|infosport)")
    private val sportProg = Regex("(?i)(ligue ?[12]|ligue des champions|champions league|europa|conference league|premier league|liga\\b|serie a|bundesliga|coupe (de france|du monde|d'europe|d'afrique)|can 20|football|\\bfoot\\b|\\bmatch\\b|rugby|top 14|six nations|tennis|roland|wimbledon|formule ?1|\\bf1\\b|grand prix|motogp|\\bnba\\b|basket|handball|boxe|\\bufc\\b|\\bmma\\b|cyclisme|tour de france|\\bjo\\b|jeux olympiques|botola|كرة|الدوري|مباراة)")
    private var sportCache: Pair<Long, List<SportEvent>>? = null

    /** Matchs en cours et à venir (24 h) sur les chaînes sport de ton abonnement, un seul par match. */
    suspend fun sportEvents(): List<SportEvent> = withContext(Dispatchers.IO) {
        sportCache?.takeIf { System.currentTimeMillis() - it.first < 15 * 60_000 }?.let { return@withContext it.second }
        val c = client ?: return@withContext emptyList()
        val allowed = allowedCatIds("live")
        val cats = liveCats.filter { it.id in allowed }.associateBy { it.id }
        val chans = live.filter { it.catId in allowed && (sportChan.containsMatchIn(it.name) || sportChan.containsMatchIn(cats[it.catId]?.name.orEmpty())) }
            .sortedBy { qualityRank(it.name) }.distinctBy { baseName(it.name) }.take(120)
        val now = System.currentTimeMillis()
        val out = mutableListOf<SportEvent>()
        for (st in chans) {
            val l = try { c.guideOnly(st) } catch (_: Throwable) { emptyList() }
            l.filter { it.end > now && it.start < now + 24 * 3600_000L && sportProg.containsMatchIn(it.title) }
                .forEach { out.add(SportEvent(st, it)) }
        }
        val res = out.sortedBy { it.entry.start }.distinctBy { it.entry.title.lowercase().trim() + it.entry.start / 600_000 }
        sportCache = System.currentTimeMillis() to res
        res
    }

    // ---------- Nouveaux épisodes des séries suivies (Ma liste + séries en cours) ----------

    private val newEpPrefs by lazy { context.getSharedPreferences("new_episodes", Context.MODE_PRIVATE) }
    /** Séries avec de nouveaux épisodes pas encore ouvertes : badge « NOUVEAU ». */
    var newEpisodes by mutableStateOf<Set<String>>(emptySet())

    private fun checkNewEpisodes(list: List<Series>) {
        try {
            val followed = store.favs(pid, "series") + store.progress(pid).filter { it.kind == "ep" }.map { it.parentId }
            val ed = newEpPrefs.edit()
            val fresh = newEpPrefs.getStringSet("badge", emptySet())!!.toMutableSet()
            for (s in list) {
                if (s.id !in followed || s.modified <= 0) continue
                val prev = newEpPrefs.getLong("m_" + s.id, 0L)
                if (prev == 0L) { ed.putLong("m_" + s.id, s.modified); continue }
                if (s.modified > prev) {
                    ed.putLong("m_" + s.id, s.modified)
                    if (fresh.add(s.id) && !isTv) NewEpisodes.notify(context, s.id, s.name)
                }
            }
            ed.putStringSet("badge", fresh).apply()
            scope.launch(Dispatchers.Main) { newEpisodes = fresh }
        } catch (_: Exception) { }
    }

    /** Fiche de la série ouverte : le badge « NOUVEAU » disparaît. */
    fun seenSeries(id: String) {
        if (id !in newEpisodes) return
        val f = newEpisodes - id
        newEpisodes = f
        newEpPrefs.edit().putStringSet("badge", f).apply()
    }

    fun openSeriesById(id: String) {
        val s = series.firstOrNull { it.id == id } ?: return
        if (stack.isEmpty() || current == Screen.Login || current == Screen.Profiles) return
        go(Screen.SeriesDetail(s))
    }

    /** Une seule affiche par film dans les listes. */
    fun dedupeFilms(list: List<Vod>): List<Vod> = list.distinctBy { filmKey(it.name) }

    /** Nom court d'une version : « FR · 4K », « VOSTFR », « EN »… (catégorie si rien ne les distingue). */
    fun versionLabel(v: Vod, all: List<Vod>): String {
        val lang = Regex("""^\s*([A-Za-z]{2,4})\s*[-|:]""").find(v.name)?.groupValues?.get(1)?.uppercase()
        val tags = versionTag.findAll(v.name).map { it.value.uppercase() }.filter { it != lang }.distinct().toList()
        var label = (listOfNotNull(lang) + tags).joinToString(" · ").ifBlank { "Version" }
        val same = all.count { o -> o !== v && (Regex("""^\s*([A-Za-z]{2,4})\s*[-|:]""").find(o.name)?.groupValues?.get(1)?.uppercase().let { l ->
            (listOfNotNull(l) + versionTag.findAll(o.name).map { it.value.uppercase() }.filter { it != l }.distinct()).joinToString(" · ").ifBlank { "Version" } } == label) }
        if (same > 0) {
            // Même langue en double : on précise avec la qualité de la catégorie (UHD, FHD…), sinon son nom court
            val cat = vodCats.firstOrNull { it.id == v.catId }?.name.orEmpty()
            val q = Regex("""(?i)\b(4k|uhd|fhd|hd|sd|3d|hdr|vip)\b""").find(cat)?.value?.uppercase()
            // Pas de qualité dans le nom de la catégorie : c'est la version normale (HD), à côté d'une version UHD/4K
            label += " · " + (q ?: "Standard")
        }
        return label
    }

    /** Qualité automatique : versions plus légères de la même chaîne (la plus proche d'abord, ex. 4K → FHD → HD → SD). */
    fun lighterVariants(s: LiveStream): List<LiveStream> {
        val b = baseName(s.name)
        if (b.isBlank()) return emptyList()
        val r = qualityRank(s.name)
        return live.filter { it.id != s.id && baseName(it.name) == b && qualityRank(it.name) < r }
            .sortedWith(compareByDescending<LiveStream> { qualityRank(it.name) }.thenBy { if (it.catId == s.catId) 0 else 1 })
    }

    /**
     * Toutes les autres versions de la même chaîne (bascule auto quand elle coupe) :
     * d'abord la même qualité (chaîne de secours, autre catégorie), puis plus légère, puis plus lourde.
     */
    fun alternates(s: LiveStream): List<LiveStream> {
        val b = baseName(s.name)
        if (b.isBlank()) return emptyList()
        val r = qualityRank(s.name)
        val ok = allowedCatIds("live")
        return live.filter { it.id != s.id && it.catId in ok && baseName(it.name) == b }
            .sortedWith(compareBy<LiveStream> { val q = qualityRank(it.name); when { q == r -> 0; q < r -> 1 + (r - q); else -> 100 + q } }
                .thenBy { if (it.catId == s.catId) 0 else 1 })
    }

    /** Ajoute à « Voiture » la version la plus légère de chaque chaîne favorite. Renvoie le nombre ajouté. */
    fun fillAutoFromFavs(): Int {
        val favIds = store.favs(pid, "live")
        if (favIds.isEmpty()) return 0
        val byBase = live.groupBy { baseName(it.name) }
        val picks = live.filter { it.id in favIds }.mapNotNull { f ->
            byBase[baseName(f.name)]?.minByOrNull { qualityRank(it.name) * 10 + (if (it.catId == f.catId) 0 else 1) }?.id
        }.toSet() - store.favs(pid, "auto")
        if (picks.isNotEmpty()) commit(store.addFavs(pid, "auto", picks))
        return picks.size
    }

    fun deleted(kind: String): Set<String> { store.version; return store.deletedCats(kind) }
    fun setDeleted(kind: String, ids: Set<String>) { commit(store.setDeletedCats(kind, ids)) }

    val kidsMode: Boolean get() = profile?.kids == true

    private val kidsPattern = Regex("(kid|enfant|jeunesse|junior|animation|anime|dessin|cartoon|famille|family|disney|pixar|toon|nick|gulli|tiji|piwi|baby)", RegexOption.IGNORE_CASE)

    fun visibleCats(kind: String): List<Category> {
        val del = deleted(kind)
        val cats = when (kind) { "live" -> liveCats; "vod" -> vodCats; else -> seriesCats }
        return cats.filter { it.id !in del && (!kidsMode || kidsPattern.containsMatchIn(it.name)) }
    }

    fun allowedCatIds(kind: String): Set<String> = visibleCats(kind).map { it.id }.toSet()

    /** Changer de profil : en profil Enfants, il faut le code parental. */
    fun openProfiles() {
        if (kidsMode && store.pin().isNotEmpty()) go(Screen.PinCheck) else reset(Screen.Profiles)
    }

    fun progressList(): List<Progress> { store.version; return store.progress(pid) }
    // Même film quelle que soit la version (FR, VOSTFR, AR, 4K…) : titre nettoyé, sans langue ni qualité
    private fun normTitle(t: String) = filmKey(t).substringBefore("|").ifBlank { t.lowercase() }

    /** Même film présent deux fois chez le fournisseur (ids différents) : on prend la reprise la plus récente. */
    fun progressFor(key: String): Progress? {
        store.version
        val direct = store.progressFor(pid, key)
        if (!key.startsWith("vod_")) return direct
        val id = key.removePrefix("vod_")
        val title = direct?.title ?: vods.firstOrNull { it.id == id }?.name ?: return direct
        val t = normTitle(title)
        return store.progress(pid).firstOrNull { it.kind == "vod" && normTitle(it.title) == t } ?: direct
    }

    fun saveProgress(p: Progress) {
        commit(store.saveProgress(pid, p))
        if (isTv) scope.launch(Dispatchers.IO) { WatchNext.sync(context, store.progress(pid)) }
        if (p.kind == "vod") {
            val t = normTitle(p.title)
            store.progress(pid).filter { it.kind == "vod" && it.key != p.key && normTitle(it.title) == t }
                .forEach { commit(store.removeProgress(pid, it.key)) }
        }
    }
    fun removeProgress(key: String) { commit(store.removeProgress(pid, key)) }

    /** « Reprendre la lecture » : élément dont on demande la suppression (appui long). */
    var removeAsk by mutableStateOf<Progress?>(null)
    fun askRemoveProgress(p: Progress) { removeAsk = p }

    /** Retire un film (toutes ses versions) ou une série (épisodes en cours) de « Reprendre la lecture ». */
    fun removeFromContinue(p: Progress) {
        val t = normTitle(p.title)
        store.progress(pid).filter { o ->
            !o.finished && if (p.kind == "ep") o.kind == "ep" && o.parentId == p.parentId
            else o.kind == "vod" && normTitle(o.title) == t
        }.forEach { commit(store.removeProgress(pid, it.key)) }
        if (p.kind != "ep") commit(store.removeProgress(pid, p.key))
        showToast("Retiré de « Reprendre la lecture »")
    }

    suspend fun syncNow() {
        val sk = store.syncKey.ifBlank { return }
        if (!sync.enabled) return
        withContext(Dispatchers.IO) {
            try {
                val remote = sync.getObject("lumo/$sk") ?: JSONObject()
                val push = withContext(Dispatchers.Main) { store.merge(remote) }
                push.forEach { sync.apply(sk, it) }
                val devName = (if (isTv) "TV " else "") + android.os.Build.MODEL
                sync.put("lumo/$sk/devices/${store.deviceId}", JSONObject().put("name", devName).put("tv", isTv).put("ts", System.currentTimeMillis()))
                store.lastSync = System.currentTimeMillis()
                withContext(Dispatchers.Main) { syncState = "OK" }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { syncState = "Hors ligne" }
            }
        }
    }

    private fun startSyncLoop() {
        if (!sync.enabled) return
        scope.launch {
            while (isActive) {
                syncNow()
                delay(20_000)
            }
        }
    }

    // ---------- Connexion TV par code ----------

    fun newPairCode(): String {
        val chars = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        return (1..6).map { chars.random() }.joinToString("")
    }

    suspend fun waitForPairing(code: String): Boolean = withContext(Dispatchers.IO) {
        if (!sync.enabled) return@withContext false
        val start = System.currentTimeMillis()
        while (isActive && System.currentTimeMillis() - start < 10 * 60 * 1000) {
            val got = try { sync.takePairing(code) } catch (_: Exception) { null }
            if (got != null) {
                val (acc, sk, secret) = got
                if (sk.isNotBlank()) store.syncKey = sk
                if (secret.isNotBlank()) store.syncSecret = secret
                val err = login(acc)
                return@withContext err == null
            }
            delay(3000)
        }
        false
    }

    suspend fun sendPairing(code: String): String? = withContext(Dispatchers.IO) {
        val acc = store.account ?: return@withContext "Pas de compte sur ce téléphone"
        if (!sync.enabled) return@withContext "Synchro désactivée"
        val clean = code.uppercase().filter { it.isLetterOrDigit() }
        if (clean.length != 6) return@withContext "Le code fait 6 caractères"
        try { sync.publishPairing(clean, acc, store.syncKey, store.syncSecret); null } catch (e: Exception) { "Envoi impossible : ${e.message}" }
    }

    // ---------- Programme en cours (guide) ----------

    val nowPlaying = androidx.compose.runtime.mutableStateMapOf<String, String>()
    private val nowPending = HashSet<String>()

    fun loadNow(streamId: String) {
        val c = client ?: return
        if (nowPlaying.containsKey(streamId) || !nowPending.add(streamId)) return
        scope.launch(Dispatchers.IO) {
            val title = try {
                val now = System.currentTimeMillis()
                val st = live.firstOrNull { it.id == streamId }
                val list = if (st != null) c.epgFor(st, full = false) else c.shortEpg(streamId, 2)
                list.firstOrNull { it.start <= now && it.end > now }?.title ?: list.firstOrNull { it.end > now }?.title ?: ""
            } catch (_: Exception) { "" }
            withContext(Dispatchers.Main) { nowPlaying[streamId] = title; nowPending.remove(streamId) }
        }
    }

    // ---------- Recherche ----------

    private val accents = Regex("\\p{Mn}+")

    fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(accents, "")

    // ---------- Enregistrement d'un programme (téléphone, chaînes avec rattrapage) ----------
    /**
     * Le programme est récupéré dans le rattrapage du fournisseur après sa fin (+ 3 min) : aucune connexion en plus
     * pendant que tu regardes, et la qualité est celle d'origine. Il arrive dans « Téléchargements ».
     */
    fun recordProgram(s: LiveStream, e: EpgEntry, quiet: Boolean = false) {
        if (isTv) { if (!quiet) showToast("Les enregistrements se lancent depuis le téléphone"); return }
        if (!s.archive) { showToast("Cette chaîne n'a pas de rattrapage : enregistrement impossible"); return }
        val c = client ?: return
        val id = "rec" + (s.id + "_" + e.start).hashCode().toLong().and(0xffffffffL)
        if (Downloads.get("vod_$id") != null) { if (!quiet) showToast("Déjà enregistré ou prévu : voir Téléchargements"); return }
        val day = java.text.SimpleDateFormat("EEE d MMM · HH:mm", java.util.Locale.FRANCE).format(java.util.Date(e.start))
        val item = DlItem("vod_$id", "movie", id, e.title.ifBlank { s.name }, "${s.name} · $day", s.icon, "ts",
            c.timeshiftUrl(s.id, e), "orig", notBefore = if (e.end > System.currentTimeMillis()) e.end + 3 * 60_000L else 0L)
        Downloads.enqueue(item, store.dlWifiOnly)
        if (!quiet) showToast(if (item.notBefore > 0) "Enregistrement prévu : récupéré à la fin du programme" else "Enregistrement lancé")
    }

    // ---------- Mes équipes : alerte (et enregistrement) de leurs matchs ----------
    data class TeamMatch(val team: String, val hit: ProgHit)
    var teamMatches by mutableStateOf<List<TeamMatch>>(emptyList())

    /** Cherche les matchs des équipes suivies dans le guide (48 h) et programme les rappels / enregistrements. */
    suspend fun checkTeams() {
        val teams = store.teams
        if (teams.isEmpty()) { teamMatches = emptyList(); return }
        val now = System.currentTimeMillis()
        val found = mutableListOf<TeamMatch>()
        for (t in teams) {
            val hits = try { searchPrograms(t) } catch (_: Throwable) { emptyList() }
            hits.filter { it.entry.end > now && isTeamMatch(t, it) }.forEach { found.add(TeamMatch(t, it)) }
        }
        val list = found.distinctBy { it.hit.entry.title.lowercase().trim() + it.hit.entry.start / 600_000 }.sortedBy { it.hit.entry.start }
        withContext(Dispatchers.Main) { teamMatches = list }
        // Ménage : rappels / enregistrements posés à tort par l'ancienne détection (émissions, journaux…)
        val valid = list.map { it.hit.stream.id + "_" + it.hit.entry.start }.toSet()
        val wrong = store.teamsSeen.filter { k -> k !in valid && (k.substringAfterLast('_').toLongOrNull() ?: 0L) > now }
        if (wrong.isNotEmpty()) withContext(Dispatchers.Main) {
            val rl = store.reminders().toMutableList()
            for (k in wrong) {
                val sid = k.substringBeforeLast('_'); val st = k.substringAfterLast('_').toLongOrNull() ?: continue
                rl.removeAll { it.optString("stream") == sid && it.optLong("start") == st }
                Reminders.cancel(context, (sid + st).hashCode())
                val recId = "rec" + (sid + "_" + st).hashCode().toLong().and(0xffffffffL)
                if (Downloads.get("vod_$recId")?.state == "scheduled") Downloads.remove("vod_$recId")
            }
            store.saveReminders(rl)
            store.teamsSeen = store.teamsSeen - wrong.toSet()
        }
        // Rappels (et enregistrements) une seule fois par match
        val seen = store.teamsSeen.toMutableSet()
        var changed = false
        for (tm in list) {
            val e = tm.hit.entry; val st = tm.hit.stream
            val k = st.id + "_" + e.start
            if (k in seen || e.start <= now) continue
            seen += k; changed = true
            withContext(Dispatchers.Main) {
                if (!hasReminder(st.id, e.start)) {
                    val l = store.reminders().toMutableList()
                    l.add(JSONObject().put("stream", st.id).put("start", e.start).put("title", e.title).put("channel", st.name))
                    store.saveReminders(l)
                    Reminders.schedule(context, (st.id + e.start).hashCode(), st.id, st.name, "⚽ ${tm.team} : ${e.title}", e.start)
                }
                if (store.teamsRecord && !isTv && st.archive) recordProgram(st, e, quiet = true)
            }
        }
        if (changed) store.teamsSeen = seen.filter { it.substringAfterLast('_').toLongOrNull()?.let { s -> s > now - 7 * 24 * 3600_000L } ?: false }.toSet()
    }

    // Émissions qui citent une équipe sans être un match
    private val notAMatch = Regex("(?i)(journal|\\bjt\\b|info|actu|magazine|mag\\b|resume|résumé|best of|replay|debat|débat|plateau|emission|émission|talk|bonjour|matinale|meteo|météo|documentaire|reportage|avant[- ]match|apres[- ]match|après[- ]match|tirage|conference|conférence)")

    /**
     * Vrai match de l'équipe : le titre est une affiche « Algérie - Nigeria », « Maroc / Algérie », « Algérie vs … »,
     * dans un contexte sportif (titre/description sportifs ou chaîne de sport) — jamais un journal, une émission
     * ou le simple nom de la chaîne (« Canal Algérie »).
     */
    private fun isTeamMatch(team: String, h: ProgHit): Boolean {
        val n = norm(team).trim()
        val t = norm(h.entry.title)
        // Uniquement les chaînes de sport (beIN Sports, Canal+ Sport, RMC Sport, Eurosport, L'Équipe…)
        if (!sportChan.containsMatchIn(h.stream.name)) return false
        // Le mot exact : « algérie » oui, « algérienne » non
        if (n.isBlank() || !Regex("(^|[^a-z0-9])${Regex.escape(n)}([^a-z0-9]|$)").containsMatchIn(t)) return false
        if (notAMatch.containsMatchIn(t)) return false
        val chan = norm(baseName(h.stream.name)).trim()
        if (chan.isNotBlank() && t.contains(chan)) return false
        val sep = "(\\s*(-|–|—|/)\\s*|\\s+(vs\\.?|v\\.?|contre|x|×)\\s+)"
        val esc = Regex.escape(n)
        val versus = Regex("$esc$sep[a-z0-9]|[a-z0-9)]$sep$esc").containsMatchIn(t)
        return versus
    }

    // ---------- Recherche dans le programme TV ----------
    data class ProgHit(val stream: LiveStream, val entry: EpgEntry)

    /** Programmes (déjà passés avec rattrapage, en cours, ou dans les 2 jours) dont le titre contient le texte cherché. */
    suspend fun searchPrograms(q: String): List<ProgHit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext emptyList()
        val nq = norm(q).trim()
        if (nq.length < 3) return@withContext emptyList()
        val allowed = allowedCatIds("live")
        // Une version par chaîne (de préférence HD, plus fiable que la 4K)
        val chans = live.filter { it.catId in allowed }
            .sortedBy { kotlin.math.abs(qualityRank(it.name) - 2) }.distinctBy { baseName(it.name) }
        val now = System.currentTimeMillis()
        val out = mutableListOf<ProgHit>()
        for (st in chans) {
            val l = try { c.guideOnly(st) } catch (_: Throwable) { emptyList() }
            for (e in l) {
                if (e.start >= now + 48 * 3600_000L) continue
                val past = e.end <= now
                if (past && (!st.archive || e.end < now - 3 * 24 * 3600_000L)) continue
                if (norm(e.title).contains(nq)) out.add(ProgHit(st, e))
            }
            if (out.size > 400) break
        }
        out.distinctBy { baseName(it.stream.name) + "|" + it.entry.start / 60_000 }
            .sortedWith(compareBy<ProgHit>({ when { it.entry.start <= now && it.entry.end > now -> 0; it.entry.start > now -> 1; else -> 2 } },
                { if (it.entry.start > now) it.entry.start else -it.entry.start }))
            .take(60)
    }

    data class SearchResults(val vods: List<Vod> = emptyList(), val series: List<Series> = emptyList(), val live: List<LiveStream> = emptyList())

    private class SearchIndex(val src: List<Any>, val vods: List<Pair<String, Vod>>, val series: List<Pair<String, Series>>, val live: List<Pair<String, LiveStream>>)
    @Volatile private var index: SearchIndex? = null

    /** Recherche hors du fil principal, sur des titres normalisés une seule fois. */
    suspend fun search(query: String): SearchResults {
        val v = vods; val s = series; val l = live
        val av = allowedCatIds("vod"); val aser = allowedCatIds("series"); val al = allowedCatIds("live")
        return withContext(Dispatchers.Default) {
            val q = norm(query.trim())
            if (q.length < 2) return@withContext SearchResults()
            var idx = index
            if (idx == null || idx.src[0] !== v || idx.src[1] !== s || idx.src[2] !== l) {
                idx = SearchIndex(listOf(v, s, l), v.map { norm(it.name) to it }, s.map { norm(it.name) to it }, l.map { norm(it.name) to it })
                index = idx
            }
            SearchResults(
                vods = idx.vods.asSequence().filter { it.second.catId in av && it.first.contains(q) }.map { it.second }.take(60).toList(),
                series = idx.series.asSequence().filter { it.second.catId in aser && it.first.contains(q) }.map { it.second }.take(60).toList(),
                live = idx.live.asSequence().filter { it.second.catId in al && it.first.contains(q) }.map { it.second }.take(30).toList()
            )
        }
    }

    /** Prépare l'index de recherche en avance, dès que le catalogue est chargé. */
    fun warmSearch() { if (!isTv) scope.launch { search("zz") } }

    /** Envoie le rapport du dernier plantage (aucune donnée perso : appareil, version, erreur). */
    /** Résumé du dernier plantage, affiché au démarrage (à prendre en photo). */

    private fun sendPendingCrash() {
        val txt = Crash.pending(context) ?: return
        crashText = try {
            val lines = txt.lines()
            val head = lines.take(2)
            val err = lines.drop(2).filter { it.isNotBlank() }
            val key = err.filter { l -> !l.trimStart().startsWith("at ") || l.contains("com.lumo") }.take(14)
            (head + "" + key).joinToString("\n").take(1800)
        } catch (_: Exception) { txt.take(1500) }
        if (!sync.enabled) { Crash.clear(context); return }
        scope.launch(Dispatchers.IO) {
            try {
                sync.put("crash/${store.deviceId}-${System.currentTimeMillis()}", JSONObject().put("report", txt))
                Crash.clear(context)
            } catch (_: Exception) { }
        }
    }

    // ---------- Regarder sur la TV / télécommande ----------

    suspend fun activeTvs(): List<TvDevice> = withContext(Dispatchers.IO) {
        val acc = store.account ?: return@withContext emptyList()
        if (!sync.enabled) return@withContext emptyList()
        try {
            val o = sync.getObject("lumo/${store.syncKey}/devices") ?: return@withContext emptyList()
            val now = System.currentTimeMillis()
            o.keys().asSequence().mapNotNull { id ->
                val d = o.optJSONObject(id) ?: return@mapNotNull null
                if (id == store.deviceId || !d.optBoolean("tv") || now - d.optLong("ts") > 3 * 60_000) null
                else TvDevice(id, d.optString("name").ifBlank { "TV" })
            }.toList()
        } catch (_: Exception) { emptyList() }
    }

    suspend fun sendCommand(tvId: String, cmd: JSONObject): Boolean = withContext(Dispatchers.IO) {
        val acc = store.account ?: return@withContext false
        try {
            sync.put("lumo/${store.syncKey}/cmd/$tvId", cmd.put("ts", System.currentTimeMillis()).put("profile", pid))
            true
        } catch (_: Exception) { false }
    }

    /** Arrête la lecture sur les autres écrans (TV/Fire restés allumés en arrière-plan). */
    suspend fun stopOtherScreens(): Int {
        val acc = store.account ?: return 0
        if (!sync.enabled) return 0
        val ids = withContext(Dispatchers.IO) {
            try {
                val o = sync.getObject("lumo/${store.syncKey}/devices") ?: return@withContext emptyList<String>()
                val now = System.currentTimeMillis()
                o.keys().asSequence().filter { id ->
                    val d = o.optJSONObject(id)
                    id != store.deviceId && d != null && now - d.optLong("ts") < 2 * 86_400_000L
                }.toList()
            } catch (_: Exception) { emptyList() }
        }
        var n = 0
        for (id in ids) if (sendCommand(id, JSONObject().put("type", "remote").put("action", "stop"))) n++
        return n
    }

    /** Sur la TV : écoute en continu les ordres envoyés par le téléphone. */
    private fun startCommandListener() {
        if (!sync.enabled) return
        scope.launch(Dispatchers.IO) {
            val streamHttp = http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
            var lastTs = System.currentTimeMillis()
            while (isActive) {
                val acc = store.account
                if (acc == null) { delay(5000); continue }
                val path = "lumo/${store.syncKey}/cmd/${store.deviceId}"
                try {
                    val req = Request.Builder().url("${BuildConfig.SYNC_URL}/$path.json").header("Accept", "text/event-stream").build()
                    streamHttp.newCall(req).execute().use { r ->
                        val src = r.body?.source() ?: return@use
                        var event = ""
                        while (isActive && !src.exhausted()) {
                            val line = src.readUtf8Line() ?: break
                            if (line.startsWith("event:")) event = line.substringAfter(":").trim()
                            else if (line.startsWith("data:") && (event == "put" || event == "patch")) {
                                val data = line.substringAfter(":").trim()
                                val o = try { JSONObject(data) } catch (_: Exception) { null } ?: continue
                                val cmd = o.optJSONObject("data") ?: continue
                                val ts = cmd.optLong("ts")
                                if (ts <= lastTs - 60_000 || ts == lastTs) continue
                                lastTs = ts
                                try { sync.delete(path) } catch (_: Exception) { }
                                withContext(Dispatchers.Main) { handleCommand(cmd) }
                            }
                        }
                    }
                } catch (_: Exception) { }
                delay(3000)
            }
        }
    }

    private fun handleCommand(c: JSONObject) {
        val type = c.optString("type")
        // Le téléphone n'accepte que l'ordre « arrêter la lecture » (envoyé depuis la TV)
        if (!isTv && !(type == "remote" && c.optString("action") == "stop")) return
        if (type.startsWith("play_")) c.optString("profile").takeIf { it.isNotBlank() }?.let { p ->
            if (store.profiles().any { it.id == p } && !(kidsMode && store.pin().isNotEmpty())) store.profileId = p
        }
        when (c.optString("type")) {
            "play_vod" -> {
                val v = vods.firstOrNull { it.id == c.optString("id") }
                    ?: Vod(c.optString("id"), c.optString("title"), c.optString("img"), "", "", c.optString("ext", "mp4"), 0)
                openPlayer(Playable.Movie(v))
            }
            "play_live" -> {
                val s = live.firstOrNull { it.id == c.optString("id") } ?: return
                val list = live.filter { it.catId == s.catId }
                openPlayer(Playable.Live(list, list.indexOf(s).coerceAtLeast(0)))
            }
            "play_ep" -> {
                val sid = c.optString("series"); val eid = c.optString("id")
                scope.launch {
                    val info = withContext(Dispatchers.IO) { try { client?.seriesInfo(sid) } catch (_: Exception) { null } } ?: return@launch
                    val ser = series.firstOrNull { it.id == sid } ?: Series(sid, c.optString("title"), c.optString("img"), "", "", "", "", 0)
                    for ((_, eps) in info.episodes) {
                        val idx = eps.indexOfFirst { it.id == eid }
                        if (idx >= 0) { openPlayer(Playable.Ep(ser, eps, idx)); break }
                    }
                }
            }
            // Recherche dictée sur le téléphone (micro de la télécommande Lumo) → affichée sur la TV
            "search" -> c.optString("q").takeIf { it.isNotBlank() }?.let { openSearch(query = it) }
            "remote" -> {
                when (val a = c.optString("action")) {
                    "volup" -> volume(android.media.AudioManager.ADJUST_RAISE)
                    "voldown" -> volume(android.media.AudioManager.ADJUST_LOWER)
                    "mute" -> volume(android.media.AudioManager.ADJUST_TOGGLE_MUTE)
                    "stop" -> if (current is Screen.Player) back()
                    else -> remoteEvents.tryEmit(a)
                }
            }
        }
    }

    // ---------- Recherche vocale ----------
    /** Ouvrir la recherche en lançant tout de suite le micro (bouton micro / touche Recherche de la télécommande). */
    var searchVoice by mutableStateOf(false)
    /** Texte à chercher en arrivant sur la recherche (dicté sur le téléphone, ou demandé à l'Assistant Google). */
    var searchPrefill by mutableStateOf<String?>(null)
    fun openSearch(voice: Boolean = false, query: String? = null) {
        searchVoice = voice && query == null
        searchPrefill = query
        if (current !is Screen.Search) {
            if (stack.isEmpty() || current == Screen.Login || current == Screen.Profiles) return
            go(Screen.Search)
        }
    }

    /** Lien depuis la rangée « À suivre » de Google TV : reprendre le film / l'épisode. */
    fun playFromLink(kind: String, id: String, parent: String, title: String, img: String, ext: String) {
        when (kind) {
            "vod" -> {
                val v = vods.firstOrNull { it.id == id } ?: Vod(id, title, img, "", "", ext.ifBlank { "mp4" }, 0)
                openPlayer(Playable.Movie(v), toast = false)
            }
            "ep" -> scope.launch {
                val info = withContext(Dispatchers.IO) { try { client?.seriesInfo(parent) } catch (_: Exception) { null } } ?: return@launch
                val ser = series.firstOrNull { it.id == parent } ?: Series(parent, title, img, "", "", "", "", 0)
                for ((_, eps) in info.episodes) {
                    val idx = eps.indexOfFirst { it.id == id }
                    if (idx >= 0) { openPlayer(Playable.Ep(ser, eps, idx), toast = false); break }
                }
            }
        }
    }

    private fun openPlayer(p: Playable, toast: Boolean = true) {
        if (current is Screen.Player) stack.removeAt(stack.lastIndex)
        if (stack.isEmpty() || current == Screen.Login || current == Screen.Profiles) { tab = Tab.Home; reset(Screen.Main) }
        go(Screen.Player(p))
        if (toast) showToast("Lancé depuis le téléphone")
    }

    private fun volume(dir: Int) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, dir, android.media.AudioManager.FLAG_SHOW_UI)
    }

    fun playLiveById(id: String) {
        val s = live.firstOrNull { it.id == id } ?: return
        val list = live.filter { it.catId == s.catId }
        openPlayer(Playable.Live(list, list.indexOf(s).coerceAtLeast(0)))
    }

    // ---------- Rappels ----------

    fun hasReminder(streamId: String, start: Long): Boolean { store.version; return store.reminders().any { it.optString("stream") == streamId && it.optLong("start") == start } }

    fun toggleReminder(s: LiveStream, e: EpgEntry) {
        val list = store.reminders().toMutableList()
        val existing = list.firstOrNull { it.optString("stream") == s.id && it.optLong("start") == e.start }
        val id = (s.id + e.start).hashCode()
        if (existing != null) {
            list.remove(existing)
            Reminders.cancel(context, id)
            showToast("Rappel retiré")
        } else {
            list.add(JSONObject().put("stream", s.id).put("start", e.start).put("title", e.title).put("channel", s.name))
            Reminders.schedule(context, id, s.id, s.name, e.title, e.start)
            showToast("Rappel 5 min avant le début")
        }
        store.saveReminders(list)
    }

    // ---------- Mises à jour ----------

    fun checkUpdate(silent: Boolean) {
        val repo = BuildConfig.GITHUB_REPO
        if (repo.isBlank()) { if (!silent) showToast("Mises à jour non configurées"); return }
        scope.launch(Dispatchers.IO) {
            try {
                val req = Request.Builder().url("https://api.github.com/repos/$repo/releases/latest")
                    .header("Accept", "application/vnd.github+json").build()
                val body = http.newCall(req).execute().use { it.body?.string() ?: "" }
                val o = JSONObject(body)
                val tag = o.optString("tag_name").removePrefix("v")
                val v = tag.toIntOrNull() ?: 0
                val assets = o.optJSONArray("assets")
                var url = ""
                if (assets != null) for (n in 0 until assets.length()) {
                    val a = assets.optJSONObject(n) ?: continue
                    if (a.optString("name").endsWith(".apk")) url = a.optString("browser_download_url")
                }
                withContext(Dispatchers.Main) {
                    if (v > BuildConfig.VERSION_CODE && url.isNotBlank()) update = UpdateInfo(v, url)
                    else if (!silent) showToast("Tu as la dernière version")
                }
            } catch (e: Exception) {
                if (!silent) withContext(Dispatchers.Main) { showToast("Vérification impossible") }
            }
        }
    }

    var updateProgress by mutableStateOf<String?>(null)

    fun installUpdate(u: UpdateInfo) {
        updateProgress = "Téléchargement…"
        scope.launch(Dispatchers.IO) {
            try {
                val dir = File(context.cacheDir, "updates").apply { mkdirs() }
                val f = File(dir, "lumo.apk")
                http.newCall(Request.Builder().url(u.url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw Exception("HTTP ${r.code}")
                    r.body!!.byteStream().use { input -> f.outputStream().use { input.copyTo(it) } }
                }
                val uri = FileProvider.getUriForFile(context, "com.lumo.tv.files", f)
                val i = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                withContext(Dispatchers.Main) { updateProgress = null; context.startActivity(i) }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { updateProgress = null; showToast("Mise à jour impossible : ${e.message}") }
            }
        }
    }
}
