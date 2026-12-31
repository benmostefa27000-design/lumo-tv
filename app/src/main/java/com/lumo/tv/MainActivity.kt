package com.lumo.tv

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import com.lumo.tv.ui.LumoApp
import com.lumo.tv.ui.SafeStartScreen
import kotlinx.coroutines.launch

private const val PIP_ACTION = "com.lumo.tv.PIP_CONTROL"

class MainActivity : ComponentActivity() {
    lateinit var model: AppModel
    companion object { @Volatile private var shared: AppModel? = null }
    private val ready get() = ::model.isInitialized

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Crash.install(applicationContext)
        // Mode secours : l'appli a planté au démarrage précédent → on montre l'erreur AVANT de charger le reste
        val report = Crash.pending(applicationContext)
        if (Boot.crashedLast && report != null) {
            setContent { SafeStartScreen(report, onContinue = { Crash.clear(applicationContext); Boot.markOk(applicationContext); startNormal() }, onRepair = { repair() }) }
            return
        }
        startNormal()
    }

    /** « Réparer » : annule les téléchargements en attente et vide le cache du catalogue (rien de personnel n'est effacé). */
    private fun repair(): String {
        val done = mutableListOf<String>()
        try { androidx.work.WorkManager.getInstance(applicationContext).cancelAllWork(); done += "téléchargements en attente annulés" } catch (_: Throwable) { }
        try {
            cacheDir.listFiles()?.filter { it.name != "images" }?.forEach { it.deleteRecursively() }; java.io.File(filesDir, "xtream").deleteRecursively()
            done += "cache du catalogue vidé"
        } catch (_: Throwable) { }
        return if (done.isEmpty()) "Rien à réparer" else done.joinToString(", ").replaceFirstChar { it.uppercase() }
    }

    private fun startNormal() {
        Downloads.init(applicationContext)
        // Un seul AppModel pour toute la vie de l'appli : avant, chaque réouverture en créait un nouveau
        // sans arrêter l'ancien (boucles de synchro, connexions…) → les fils s'accumulaient jusqu'au plantage
        // « OutOfMemoryError: pthread_create ».
        val existing = shared
        model = existing ?: AppModel(applicationContext).also { shared = it }
        // Réouverture : on ne relance pas une vidéo laissée en cours
        if (existing != null) try { if (existing.stack.size > 1) existing.stack.removeAll { it is Screen.Player } } catch (_: Exception) { }
        // Images : moins de mémoire sur TV (Fire Stick = peu de RAM), cache disque pour ne pas retélécharger
        if (existing == null) try {
            val tv = model.isTv
            coil.Coil.setImageLoader(
                coil.ImageLoader.Builder(applicationContext)
                    .allowRgb565(tv)
                    .crossfade(!tv)
                    .memoryCache { coil.memory.MemoryCache.Builder(applicationContext).maxSizePercent(if (tv) 0.15 else 0.25).build() }
                    .diskCache { coil.disk.DiskCache.Builder().directory(cacheDir.resolve("images")).maxSizeBytes(200L * 1024 * 1024).build() }
                    .build()
            )
        } catch (_: Exception) { }
        handleIntent(intent)
        setContent { LumoApp(model) }
        // Boutons du mini-lecteur
        val f = android.content.IntentFilter(PIP_ACTION)
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(pipReceiver, f, android.content.Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(pipReceiver, f)
        model.onPipStateChanged = {
            if (android.os.Build.VERSION.SDK_INT >= 26 && model.pip) try { setPictureInPictureParams(pipParams()) } catch (_: Exception) { }
        }
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        // Démarrage réussi après 12 s : on sort du mode surveillance
        h.postDelayed({ Boot.markOk(applicationContext) }, 12_000)
        // Reprise des téléchargements en attente (WorkManager lancé à la main, sans risque pour l'ouverture)
        h.postDelayed({ try { androidx.work.WorkManager.getInstance(applicationContext) } catch (_: Throwable) { } }, 5_000)
    }

    private val pipReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: Intent) {
            if (::model.isInitialized) i.getStringExtra("a")?.let { model.pipEvents.tryEmit(it) }
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(pipReceiver) } catch (_: Exception) { }
        super.onDestroy()
    }

    private fun pipAction(code: Int, a: String, icon: Int, label: String): android.app.RemoteAction? {
        if (android.os.Build.VERSION.SDK_INT < 26) return null
        val pi = android.app.PendingIntent.getBroadcast(
            this, code, Intent(PIP_ACTION).setPackage(packageName).putExtra("a", a),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )
        return android.app.RemoteAction(android.graphics.drawable.Icon.createWithResource(this, icon), label, label, pi)
    }

    @android.annotation.TargetApi(26)
    private fun pipParams(): android.app.PictureInPictureParams {
        val actions = listOfNotNull(
            if (model.pipCanStep) pipAction(1, "prev", android.R.drawable.ic_media_previous, "Précédent") else null,
            if (model.pipPlaying) pipAction(2, "toggle", android.R.drawable.ic_media_pause, "Pause")
            else pipAction(2, "toggle", android.R.drawable.ic_media_play, "Lecture"),
            if (model.pipCanStep) pipAction(3, "next", android.R.drawable.ic_media_next, "Suivant") else null
        )
        return android.app.PictureInPictureParams.Builder()
            .setAspectRatio(android.util.Rational(16, 9))
            .setActions(actions)
            .build()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (ready) handleIntent(intent)
    }

    /** QR code de la TV scanné avec le téléphone : lumo://pair?code=XXXXXX, ou rappel touché. */
    // Touche Recherche / micro de certaines télécommandes → recherche vocale
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (ready && keyCode == android.view.KeyEvent.KEYCODE_SEARCH) { model.openSearch(voice = true); return true }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleIntent(i: Intent?) {
        // « Cherche … dans Lumo » (Assistant Google / recherche Android)
        if (i?.action == Intent.ACTION_SEARCH || i?.action == "android.media.action.MEDIA_PLAY_FROM_SEARCH") {
            val q = i.getStringExtra(android.app.SearchManager.QUERY)?.trim().orEmpty()
            lifecycleScope.launch {
                repeat(40) { if (model.vods.isEmpty() && model.live.isEmpty()) kotlinx.coroutines.delay(500) }
                if (q.isNotBlank()) model.openSearch(query = q) else model.openSearch(voice = true)
            }
            return
        }
        if (i?.action == "com.lumo.tv.OPEN_SERIES") {
            val id = i.getStringExtra("series") ?: return
            lifecycleScope.launch {
                repeat(40) { if (model.series.isEmpty() || model.current == Screen.Login) kotlinx.coroutines.delay(500) }
                model.openSeriesById(id)
            }
            return
        }
        if (i?.action == "com.lumo.tv.PLAY_LIVE") {
            val id = i.getStringExtra("stream") ?: return
            lifecycleScope.launch {
                // Attendre que les chaînes soient chargées
                repeat(40) { if (model.live.isEmpty()) kotlinx.coroutines.delay(500) }
                model.playLiveById(id)
            }
            return
        }
        val data = i?.data ?: return
        // Rangée « À suivre » de l'écran d'accueil Google TV
        if (data.scheme == "lumo" && data.host == "play") {
            lifecycleScope.launch {
                repeat(40) { if (model.vods.isEmpty() || model.current == Screen.Login) kotlinx.coroutines.delay(500) }
                model.playFromLink(data.getQueryParameter("kind").orEmpty(), data.getQueryParameter("id").orEmpty(), data.getQueryParameter("parent").orEmpty(),
                    data.getQueryParameter("title").orEmpty(), data.getQueryParameter("img").orEmpty(), data.getQueryParameter("ext").orEmpty())
            }
            return
        }
        if (data.scheme != "lumo" || data.host != "pair") return
        val code = data.getQueryParameter("code") ?: return
        lifecycleScope.launch {
            val err = model.sendPairing(code)
            model.showToast(err ?: "TV connectée ✓")
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Mini-lecteur quand on quitte l'appli pendant une vidéo (téléphone)
        if (ready && !model.isTv && model.current is Screen.Player && android.os.Build.VERSION.SDK_INT >= 26) {
            try {
                enterPictureInPictureMode(pipParams())
            } catch (_: Exception) { }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (ready) model.pip = isInPictureInPictureMode
    }

    override fun onStart() {
        super.onStart()
        if (ready) model.appStopped = false
    }

    override fun onStop() {
        super.onStop()
        if (ready) model.appStopped = true
    }

    override fun onResume() {
        super.onResume()
        if (ready) lifecycleScope.launch { model.syncNow() }
    }
}
