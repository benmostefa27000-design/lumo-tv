@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lumo.tv.ui

import androidx.compose.foundation.gestures.animateScrollBy

import androidx.compose.foundation.gestures.detectHorizontalDragGestures

import androidx.compose.ui.input.pointer.pointerInput

import androidx.compose.ui.draw.clip
import kotlinx.coroutines.launch

import androidx.compose.ui.focus.focusProperties

import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key

import androidx.compose.animation.togetherWith

import androidx.compose.ui.graphics.Brush

import androidx.compose.ui.draw.blur

import androidx.compose.foundation.shape.RoundedCornerShape

import androidx.compose.ui.focus.onFocusChanged

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.lumo.tv.AppModel
import com.lumo.tv.Screen
import com.lumo.tv.data.Progress
import com.lumo.tv.data.Series
import com.lumo.tv.data.Vod
import com.lumo.tv.data.VodInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Listes de l'accueil, calculées une fois en arrière-plan (et gardées au retour sur l'accueil). */
private class HomeData(
    val src: List<Vod>, val srcSer: List<Series>, val vodOk: Set<String>, val serOk: Set<String>,
    val vods: List<Vod>, val recentVods: List<Vod>, val recentSeries: List<Series>,
    val vodsById: Map<String, Vod>, val seriesById: Map<String, Series>
)
private var homeCache: HomeData? = null

private fun buildHome(m: AppModel, allV: List<Vod>, allS: List<Series>, vodCats: List<com.lumo.tv.data.Category>, vodOk: Set<String>, serOk: Set<String>): HomeData {
    val vods = allV.filter { it.catId in vodOk }
    val series = allS.filter { it.catId in serOk }
    // Grande affiche et « Nouveautés » : films français en priorité
    val fr = Regex("(^|[^a-z])(fr|vf|vff|vfq|french|france|fran[cç]ais)([^a-z]|$)", RegexOption.IGNORE_CASE)
    val frCats = vodCats.filter { fr.containsMatchIn(it.name) }.map { it.id }.toSet()
    val frenchRecent = vods.filter { it.catId in frCats || it.name.trim().startsWith("FR", ignoreCase = true) }
        .sortedByDescending { it.added }.take(200).let { m.dedupeFilms(it) }.take(60)
    val recentVods = frenchRecent.ifEmpty { vods.sortedByDescending { it.added }.take(200).let { m.dedupeFilms(it) }.take(60) }
    val recentSeries = series.sortedByDescending { it.modified }.take(40)
    return HomeData(allV, allS, vodOk, serOk, vods, recentVods, recentSeries, allV.associateBy { it.id }, allS.associateBy { it.id })
}

@Composable
fun HomeScreen(m: AppModel) {
    if (m.loading && m.vods.isEmpty()) { Loading("Chargement du catalogue…"); return }
    if (m.loadError != null && m.vods.isEmpty()) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(m.loadError ?: "", color = C.Sub)
            Spacer(Modifier.height(16.dp))
            LumoButton("Réessayer") { m.loadCatalog(true) }
        }
        return
    }
    val cardW = if (m.isTv) 140.dp else 108.dp
    val vodOk = m.allowedCatIds("vod")
    val serOk = m.allowedCatIds("series")
    // Gros calculs sur tout le catalogue (tri, regroupements) : en arrière-plan, jamais sur l'écran (sinon la TV rame)
    val hd by produceState(initialValue = homeCache?.takeIf { it.src === m.vods && it.srcSer === m.series && it.vodOk == vodOk && it.serOk == serOk }, m.vods, m.series, vodOk, serOk, m.vodCats) {
        val srcV = m.vods; val srcS = m.series; val cats = m.vodCats
        // Déjà à jour ? (sinon on garde l'ancien affichage pendant le recalcul : pas d'écran vide)
        if (value?.let { it.src === srcV && it.srcSer === srcS && it.vodOk == vodOk && it.serOk == serOk } == true) return@produceState
        value = withContext(Dispatchers.Default) { buildHome(m, srcV, srcS, cats, vodOk, serOk) }.also { homeCache = it }
    }
    val h = hd ?: run { Loading("Chargement…"); return }
    val vods = h.vods
    val recentVods = h.recentVods
    val recentSeries = h.recentSeries
    val vodsById = h.vodsById
    val seriesById = h.seriesById
    val favLive = run { m.store.version; m.store.favs(m.pid, "live") }
    val liveOk = m.allowedCatIds("live")
    val sortMode = m.liveSort
    val myChannels = remember(m.live, favLive, liveOk, sortMode) { m.sortLive(m.live.filter { it.id in favLive && it.catId in liveOk }, sortMode) }
    // Un seul élément par film (même titre) et par série (dernier épisode regardé)
    // Seulement ce qui existe dans la source en cours (une reprise d'une autre source ne marcherait pas ici)
    val progress = m.progressList().filter { !it.finished }
        .filter { p -> if (m.vods.isEmpty()) true else if (p.kind == "ep") p.parentId in seriesById else p.itemId in vodsById }
        // Une seule fois par film même s'il a été regardé dans plusieurs langues/versions
        .distinctBy { (if (it.kind == "ep") "s" else "v") + m.filmKey(it.title).substringBefore("|").ifBlank { it.parentId + it.itemId } }
        .take(30)
    val favVod = run { m.store.version; m.store.favs(m.pid, "vod") }
    val favSer = run { m.store.version; m.store.favs(m.pid, "series") }
    // Si l'affiche d'un film ne se charge pas, on passe au film suivant
    // Film en vedette : défile tout seul toutes les 8 s en fondu enchaîné (les films sans image sont sautés)
    val heroList = remember(recentVods) { recentVods.filter { it.icon.isNotBlank() }.ifEmpty { recentVods }.take(10) }
    val badHero = remember(heroList) { mutableStateListOf<String>() }
    val heroOk = heroList.filter { it.id !in badHero }.ifEmpty { heroList }
    var heroIdx by remember(heroList) { mutableIntStateOf(0) }
    var heroFocused by remember { mutableStateOf(false) }
    // TV : l'image de fond suit l'affiche sélectionnée dans les rangées (après une courte pause, pour rester fluide)
    var rowsActive by remember { mutableStateOf(false) }
    var rowFocusRaw by remember { mutableStateOf<Any?>(null) }
    var rowFocus by remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(rowFocusRaw) { if (rowFocusRaw != null) { kotlinx.coroutines.delay(220); rowFocus = rowFocusRaw } }
    val onRow: (Any) -> Unit = { o -> if (m.isTv) rowFocusRaw = o }
    fun Modifier.tvTrack(o: Any?): Modifier = if (!m.isTv || o == null) this else this.onFocusChanged { if (it.hasFocus) onRow(o) }
    // Lu seulement dans le bandeau : le changement d'affiche (toutes les 8 s) ne redessine pas tout l'accueil
    fun heroNow() = heroOk.getOrNull(heroIdx % heroOk.size.coerceAtLeast(1))
    var heroDir by remember { mutableIntStateOf(1) }
    var heroTick by remember { mutableIntStateOf(0) }
    // Le minuteur repart de zéro après un glissement au doigt
    LaunchedEffect(heroList, heroFocused, heroTick) {
        while (heroOk.size > 1 && !heroFocused) {
            kotlinx.coroutines.delay(8000)
            // Bande-annonce en cours : on la laisse finir avant de passer au film suivant
            while (m.heroTrailerOn) kotlinx.coroutines.delay(1000)
            heroDir = 1
            heroIdx = (heroIdx + 1) % heroOk.size.coerceAtLeast(1)
        }
    }

    // Après « Retirer » (ou « Annuler ») dans Reprendre la lecture : on reste dans la rangée, sur l'affiche voisine
    val progFr = remember(progress.size) { List(progress.size) { androidx.compose.ui.focus.FocusRequester() } }
    var progAsk by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(m.removeAsk, progress.size) {
        val i = progAsk ?: return@LaunchedEffect
        if (m.removeAsk != null) return@LaunchedEffect
        kotlinx.coroutines.delay(150)
        progAsk = null
        progFr.getOrNull(i.coerceAtMost(progFr.lastIndex))?.let { try { it.requestFocus() } catch (_: Exception) { } }
    }
    // Top 10 : films tendance de la semaine sur TMDB, retrouvés dans ton catalogue (version française en priorité)
    val tmdbKey = com.lumo.tv.data.TmdbArt.key
    val top10 by produceState(initialValue = emptyList<Vod>(), vods, tmdbKey) {
        if (tmdbKey.isBlank() || vods.isEmpty()) return@produceState
        kotlinx.coroutines.delay(4000)  // l'accueil s'affiche d'abord
        val trending = withContext(Dispatchers.IO) { com.lumo.tv.data.TmdbArt.trendingTitles() }
        value = m.matchTitles(trending).filter { it.catId in vodOk }.take(10)
    }
    // « Parce que tu as regardé … » : conseils TMDB à partir du dernier film regardé, trouvés dans ton catalogue
    val lastFilm = progress.firstOrNull { it.kind == "vod" }
    val recos by produceState(initialValue = "" to emptyList<Vod>(), lastFilm?.title, vods, tmdbKey) {
        val t = lastFilm?.title ?: return@produceState
        if (tmdbKey.isBlank() || vods.isEmpty()) return@produceState
        kotlinx.coroutines.delay(6000)
        val titles = withContext(Dispatchers.IO) { com.lumo.tv.data.TmdbArt.recommendTitles(t) }
        val found = m.matchTitles(titles).filter { it.catId in vodOk && m.filmKey(it.name) != m.filmKey(t) }.take(20)
        value = com.lumo.tv.data.TmdbArt.split(t).first to found
    }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val listScope = rememberCoroutineScope()
    // TV : pas de « défilement pivot » automatique d'Android TV (la page ne bouge que si l'élément sélectionné sort de l'écran)
    // TV : le bandeau du haut ne bouge pas ; une rangée sélectionnée vient se placer au milieu de l'écran
    val heroFocusNow = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val spec = remember { centeredSpec { heroFocusNow.get() } }
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides (if (m.isTv) spec else MinimalBringIntoView)) {
    val focusMgr = androidx.compose.ui.platform.LocalFocusManager.current
    val belowHeroFr = remember { androidx.compose.ui.focus.FocusRequester() }
    Box(Modifier.fillMaxSize()) {
    val stage = m.isTv && heroOk.isNotEmpty()
    val shH = screenHeightDp()
    val rowsTop by androidx.compose.animation.core.animateDpAsState(if (rowsActive) shH * 0.5f else shH * 0.74f, androidx.compose.animation.core.spring(dampingRatio = 0.82f, stiffness = 380f), label = "rowsTop")
    if (stage) heroNow()?.let { hero ->
        Box(Modifier.onFocusChanged { heroFocused = it.hasFocus; heroFocusNow.set(it.hasFocus); if (it.hasFocus) listScope.launch { listState.animateScrollToItem(0) } }) {
            FireHero(m, hero, heroOk.size, heroIdx % heroOk.size.coerceAtLeast(1),
                onStep = { d -> heroIdx = ((heroIdx + d) % heroOk.size + heroOk.size) % heroOk.size },
                downTo = null,  // ▼ naturel vers les rangées (une affiche sortie de l'écran faisait planter)
                onNoImage = { if (hero.id !in badHero) badHero.add(hero.id) },
                alt = if (rowsActive) rowFocus else null, full = true, showButtons = !rowsActive)
        }
    }
    LazyColumn(
        Modifier.fillMaxSize().then(if (stage) Modifier.padding(top = rowsTop).onFocusChanged { rowsActive = it.hasFocus } else Modifier).then(if (!m.isTv) Modifier else Modifier.onPreviewKeyEvent { e ->
            // TV : ▼ toujours possible. Si la télécommande ne trouve rien en dessous (rangée pas encore affichée),
            // on fait défiler la page puis on réessaie.
            if (e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown || e.key != androidx.compose.ui.input.key.Key.DirectionDown) return@onPreviewKeyEvent false
            // Depuis Lecture / Plus d'infos : on descend directement sur la 1re affiche de la rangée suivante
            if (heroFocusNow.get()) {
                heroFocusNow.set(false)
                val target = progFr.firstOrNull()
                val ok = target != null && try { target.requestFocus(); true } catch (_: Exception) { false }
                if (ok) { listScope.launch { kotlinx.coroutines.delay(30); listState.animateScrollToItem(0) }; return@onPreviewKeyEvent true }
                if (focusMgr.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)) return@onPreviewKeyEvent true
                listScope.launch {
                    listState.scrollToItem(0)
                    kotlinx.coroutines.delay(120)
                    if (!focusMgr.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)) m.showToast("▼ : rien trouvé sous l'affiche (dis-le-moi)")
                }
                return@onPreviewKeyEvent true
            }
            if (!focusMgr.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)) {
                listScope.launch {
                    listState.animateScrollBy(420f)
                    kotlinx.coroutines.delay(60)
                    focusMgr.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
                }
            }
            true
        }),
        state = listState, contentPadding = PaddingValues(bottom = 32.dp)
    ) {
        // Haut de l'accueil classique : grande affiche du film en fondu enchaîné (retour à la version d'avant l'effet iPad)
        // TV : bandeau façon Fire TV (image à droite, texte et boutons à gauche)
        if (heroOk.isNotEmpty() && !m.isTv) item {
            val hero = heroNow() ?: return@item
            // Téléphone : défile tout seul, et on peut aussi faire glisser avec le doigt (gauche = suivant, droite = précédent)
            var dragX by remember { mutableFloatStateOf(0f) }
            Box(Modifier.onFocusChanged { heroFocused = it.hasFocus }.pointerInput(heroOk.size) {
                detectHorizontalDragGestures(
                    onDragStart = { dragX = 0f },
                    onDragEnd = {
                        val n = heroOk.size
                        if (n > 1 && kotlin.math.abs(dragX) > 60f) {
                            heroDir = if (dragX < 0) 1 else -1
                            heroIdx = ((heroIdx + heroDir) % n + n) % n
                            heroTick++
                        }
                        dragX = 0f
                    },
                    onDragCancel = { dragX = 0f }
                ) { change, dx -> change.consume(); dragX += dx }
            }) {
                androidx.compose.animation.AnimatedContent(targetState = hero, label = "hero", transitionSpec = {
                    val d = heroDir
                    (androidx.compose.animation.slideInHorizontally(androidx.compose.animation.core.tween(450)) { w -> d * w / 3 } +
                        androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(450))) togetherWith
                        (androidx.compose.animation.slideOutHorizontally(androidx.compose.animation.core.tween(450)) { w -> -d * w / 3 } +
                            androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(350)))
                }) { v ->
                    if (C.cine && !isPhoneLandscape(m.isTv)) {
                        val rank = top10.indexOfFirst { it.id == v.id }
                        CineHero(m, v, rank) { if (v.id !in badHero) badHero.add(v.id) }
                    } else Hero(m, v) { if (v.id !in badHero) badHero.add(v.id) }
                }
                // Petits points : quel film est affiché
                if (heroOk.size > 1) Row(
                    Modifier.align(Alignment.BottomEnd).padding(end = LocalPad.current, bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    heroOk.forEachIndexed { i, _ ->
                        val on = i == heroIdx % heroOk.size
                        Box(Modifier.height(4.dp).width(if (on) 16.dp else 6.dp).background(if (on) C.Red else Color(0x66FFFFFF), RoundedCornerShape(2.dp)))
                    }
                }
            }
        }
        if (progress.isNotEmpty()) item {
            val cine = C.cine && !m.isTv
            RowSection(if (cine) "Reprendre" else "Reprendre la lecture") {
                itemsIndexed(progress, key = { _, it -> it.key }) { i, p ->
                    if (cine && C.aurora) AuroraProgressCard(m, p, vodsById, seriesById, onAskRemove = { progAsk = i })
                    else if (cine) CineProgressCard(m, p, vodsById, seriesById, onAskRemove = { progAsk = i })
                    else Box(Modifier.tvTrack(if (p.kind == "vod") vodsById[p.itemId] else seriesById[p.parentId])) { ProgressCard(m, p, cardW, vodsById, seriesById, requester = progFr.getOrNull(i), onAskRemove = { progAsk = i }) }
                }
            }
        }
        if (myChannels.isNotEmpty()) item(key = "mych") {
            RowSection("Mes chaînes") {
                items(myChannels, key = { "ch" + it.id }) { c -> ChannelCard(m, c, myChannels) }
            }
        }
        val myList = favVod.mapNotNull { vodsById[it] }.map { Triple(it.id, it.name, it.icon) to it } +
            favSer.mapNotNull { seriesById[it] }.map { Triple(it.id, it.name, it.cover) to it }
        if (myList.isNotEmpty()) item(key = "mylist") { FlowOrRow(m, "Ma liste", "fav", myList.map { it.second }, cardW, onRow) }
        val anim = run { m.store.version; m.store.anim3d } && !m.isTv  // TV : pas de carrousel 3D (plus léger, plus fluide)
        if (anim && recentVods.size >= 3) item(key = "flow") {
            val flow = remember(recentVods) {
                recentVods.take(25).map { v ->
                    FlowItem(v.id, v.name, v.icon, listOfNotNull(com.lumo.tv.data.TmdbArt.split(v.name).second.ifBlank { null }, "Film", v.rating.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ %.1f".format(it) }).joinToString(" · "))
                }
            }
            // TV : sans le titre/points sous les affiches (ils se mélangeaient avec la rangée suivante)
            // Titre + année · note sous l'affiche du milieu, puis un vrai espace avant la rangée suivante
            Column(Modifier.padding(bottom = if (m.isTv) 28.dp else 0.dp)) {
                CoverFlow("Nouveautés", flow.map { it.copy(kind = "movie") }, m.isTv) { i -> m.go(Screen.MovieDetail(recentVods[i])) }
            }
        }
        if (recentVods.isNotEmpty() && !anim) item {
            RowSection(if (m.isTv) "Nouveautés" else "Films ajoutés récemment") {
                items(recentVods, key = { "rv" + it.id }) { v -> Box(Modifier.tvTrack(v)) { PosterCard(v.name, v.icon, cardW, kind = "movie") { m.go(Screen.MovieDetail(v)) } } }
            }
        }
        // Top 10 de la semaine (TMDB) parmi les films de ton abonnement, avec grands numéros
        if (top10.size >= 3) item(key = "top10") {
            RowSection("Top 10 de la semaine") {
                items(top10.size, key = { "t" + top10[it].id }) { i ->
                    val v = top10[i]
                    Box(Modifier.width(cardW * (if (m.isTv) 1.3f else 1.5f)).tvTrack(v), contentAlignment = Alignment.BottomStart) {
                        Text(
                            "${i + 1}", fontSize = if (m.isTv) 72.sp else 96.sp, fontWeight = FontWeight.Black, color = Color(0xFF2A2A2E),
                            style = androidx.compose.ui.text.TextStyle(drawStyle = androidx.compose.ui.graphics.drawscope.Stroke(width = 5f)),
                            lineHeight = if (m.isTv) 66.sp else 90.sp, modifier = Modifier.offset(x = (-4).dp, y = 14.dp)
                        )
                        Box(Modifier.align(Alignment.BottomEnd)) {
                            PosterCard(v.name, v.icon, cardW, kind = "movie") { m.go(Screen.MovieDetail(v)) }
                        }
                    }
                }
            }
        }
        if (!m.isTv && recos.second.size >= 3) item(key = "recos") { FlowOrRow(m, "Parce que tu as regardé ${recos.first}", "rc", recos.second, cardW, onRow) }
        if (recentSeries.isNotEmpty()) item(key = "rser") { FlowOrRow(m, "Séries mises à jour", "rs", recentSeries.take(25), cardW, onRow) }
        // Accueil allégé : après « Nouveautés », seulement les séries et les films mis à jour
        val moreVods = recentVods.drop(25).ifEmpty { recentVods }
        if (!m.isTv && moreVods.isNotEmpty()) item(key = "rvod") { FlowOrRow(m, "Films mis à jour", "rv", moreVods, cardW, onRow) }
    }
    }
    }
}

/** Rangée d'affiches en défilement 3D (effet iPad) quand les animations sont activées, sinon rangée classique. */
@Composable
private fun FlowOrRow(m: AppModel, title: String, keyPrefix: String, objs: List<Any>, cardW: androidx.compose.ui.unit.Dp, onRow: ((Any) -> Unit)? = null) {
    // Effet iPad gardé seulement pour « Nouveautés » et les profils : ici, rangée classique
    if (false) {
        val flow = remember(objs) {
            objs.map { o ->
                when (o) {
                    is Vod -> FlowItem(o.id, o.name, o.icon, listOfNotNull("Film", o.rating.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ %.1f".format(it) }).joinToString(" · "), "movie")
                    is Series -> FlowItem(o.id, o.name, o.cover, "Série", "tv")
                    else -> FlowItem("", "", "", "")
                }
            }
        }
        CoverFlow(title, flow, m.isTv, startIndex = 1) { i -> openItem(m, objs[i]) }
    } else {
        RowSection(title) {
            items(objs.size, key = { i -> keyPrefix + i }) { i ->
                val o0 = objs[i]
                Box(if (onRow != null && m.isTv) Modifier.onFocusChanged { if (it.hasFocus) onRow(o0) } else Modifier) {
                when (val o = o0) {
                    is Vod -> PosterCard(o.name, o.icon, cardW, kind = "movie") { m.go(Screen.MovieDetail(o)) }
                    is Series -> PosterCard(o.name, o.cover, cardW, badge = if (o.id in m.newEpisodes) "NOUVEAU" else null, kind = "tv") { m.go(Screen.SeriesDetail(o)) }
                }
                }
            }
        }
    }
}

/**
 * Haut de l'accueil : « Nouveautés » en défilement 3D (effet iPad), qui défile tout seul.
 * Derrière : la grande image du film au centre, en fondu ; dessous : titre et boutons.
 */
@Composable
private fun HeroFlow(m: AppModel, films: List<Vod>, onFocusTop: () -> Unit = {}) {
    var cur by remember(films) { mutableIntStateOf(1.coerceAtMost(films.lastIndex)) }
    val v = films[cur.coerceIn(0, films.lastIndex)]
    val land = isPhoneLandscape(m.isTv)
    // Résumés (chargés au fur et à mesure, gardés en mémoire)
    val plots = remember { mutableStateMapOf<String, String>() }
    LaunchedEffect(v.id) {
        if (!plots.containsKey(v.id)) {
            val p = withContext(Dispatchers.IO) { try { m.client?.vodInfo(v.id)?.plot } catch (_: Exception) { null } }?.trim().orEmpty()
            // Pas de résumé chez le fournisseur → résumé en français de TMDB
            plots[v.id] = p.ifBlank { withContext(Dispatchers.IO) { com.lumo.tv.data.TmdbArt.overview("movie", v.name) } }
        }
    }
    val flow = remember(films) {
        films.map { f -> FlowItem(f.id, f.name, f.icon, "", "movie") }
    }
    Box(Modifier.fillMaxWidth().onFocusChanged { if (it.hasFocus && m.isTv) onFocusTop() }) {
        // Fond : grande image du film au centre, floutée et assombrie, en fondu enchaîné
        androidx.compose.animation.Crossfade(targetState = v, animationSpec = androidx.compose.animation.core.tween(1200), label = "heroBg", modifier = Modifier.matchParentSize()) { f ->
            val art = rememberTmdbArt("movie", f.name)
            val bg = art?.backdrop?.ifBlank { null } ?: art?.poster?.ifBlank { null } ?: f.icon
            Box(Modifier.fillMaxSize()) {
                // Fond flouté : image chargée en petit (elle est floue de toute façon) → fondu plus léger et fluide
                if (bg.isNotBlank()) AsyncImage(
                    model = coil.request.ImageRequest.Builder(androidx.compose.ui.platform.LocalContext.current).data(bg).size(480, 270).build(),
                    contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().then(if (android.os.Build.VERSION.SDK_INT >= 31) Modifier.blur(12.dp) else Modifier).graphicsLayer { alpha = 0.55f }
                )
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0x99000000), Color(0x55000000), Color.Black))))
            }
        }
        // TV : tout centré en colonne (affiches, puis titre/résumé/boutons). Téléphone horizontal : côte à côte.
        val wide = land && !m.isTv
        // Titre + résumé + boutons du film du milieu
        val playFr = remember { androidx.compose.ui.focus.FocusRequester() }
        val flowFr = remember { androidx.compose.ui.focus.FocusRequester() }
        var infoFocused by remember { mutableStateOf(false) }
        var target by remember { mutableIntStateOf(-1) }
        var targetKey by remember { mutableIntStateOf(0) }
        fun step(d: Int) { target = ((cur + d) % films.size + films.size) % films.size; targetKey++ }
        @Composable fun Info(center: Boolean) {
            Column(
                modifier = Modifier.onFocusChanged { infoFocused = it.hasFocus },
                horizontalAlignment = if (center) Alignment.CenterHorizontally else Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                androidx.compose.animation.AnimatedContent(targetState = v, label = "heroTitle", transitionSpec = {
                    androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(500)) togetherWith androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(300))
                }) { f ->
                    val ta = if (center) androidx.compose.ui.text.style.TextAlign.Center else androidx.compose.ui.text.style.TextAlign.Start
                    Column(horizontalAlignment = if (center) Alignment.CenterHorizontally else Alignment.Start) {
                        Text(f.name, color = Color.White, fontSize = if (wide || m.isTv) 22.sp else 24.sp, fontWeight = FontWeight.Black, maxLines = if (m.isTv) 1 else 2, lineHeight = if (wide || m.isTv) 26.sp else 28.sp, overflow = TextOverflow.Ellipsis, textAlign = ta)
                        f.rating.toDoubleOrNull()?.takeIf { it > 0 }?.let { Text("Film · ★ %.1f".format(it), color = C.Sub, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
                        // Résumé du film du milieu
                        plots[f.id]?.takeIf { it.isNotBlank() }?.let {
                            Text(
                                it, color = Color(0xFFD0D0D0), fontSize = 13.sp, lineHeight = 18.sp,
                                maxLines = if (wide) 4 else 3, overflow = TextOverflow.Ellipsis, textAlign = ta,
                                modifier = Modifier.widthIn(max = if (m.isTv) 760.dp else 640.dp).padding(top = if (m.isTv) 4.dp else 8.dp)
                            )
                        }
                    }
                }
                // Les boutons passent à la ligne s'il manque de place (ils restent toujours atteignables)
                FlowRowCompat(spacing = 10.dp, center = center) {
                    // TV : ▲ depuis les boutons → retour sur les affiches
                    LumoButton("Lecture", requester = playFr, modifier = if (m.isTv) Modifier.focusProperties { up = flowFr } else Modifier
                    , icon = { Icon(Icons.Default.PlayArrow, null, tint = Color.Black) }) {
                        m.go(Screen.Player(com.lumo.tv.Playable.Movie(v)))
                    }
                    LumoButton("Plus d'infos", primary = false, modifier = if (m.isTv) Modifier.focusProperties { up = flowFr } else Modifier
                    , icon = { Icon(Icons.Default.Info, null, tint = Color.White) }) {
                        m.go(Screen.MovieDetail(v))
                    }
                }
            }
        }
        if (wide) {
            // TV et téléphone à l'horizontale : affiches à gauche, titre/résumé/boutons à droite (tout tient à l'écran)
            // Taille calculée pour que tout le haut tienne dans l'écran (sinon la page défile quand on va sur les boutons)
            val sh = screenHeightDp()
            val avail = sh - (if (m.isTv) 190.dp else 110.dp)
            val cw = minOf(if (m.isTv) 150.dp else 105.dp, avail / (1.45f + 0.15f) / 1.5f - 20.dp)
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(0.6f)) {
                    CoverFlow(
                        title = null, items = flow, isTv = m.isTv, startIndex = cur,
                        width = cw, reflection = 0.15f,
                        autoMs = 5000, showCaption = false, onCurrent = { cur = it }, centerScale = 1.45f,
                        // TV : ▼ des onglets → affiches (◀ ▶ pour défiler) ; ▼ encore → Lecture / Plus d'infos
                        focusRequester = if (m.isTv) flowFr else null, downTo = if (m.isTv) playFr else null,
                        paused = infoFocused, target = target, targetKey = targetKey
                    ) { i -> m.go(Screen.MovieDetail(films[i])) }
                }
                Box(Modifier.weight(0.4f).padding(end = LocalPad.current, start = 4.dp)) { Info(center = false) }
            }
        } else Column(Modifier.fillMaxWidth().padding(top = if (m.isTv) 0.dp else 6.dp)) {
            // TV : taille des affiches calculée pour que tout (affiches + texte + boutons) tienne dans l'écran
            val tvW = if (m.isTv) ((screenHeightDp() - 272.dp) / 1.5f / 1.5f).coerceIn(80.dp, 160.dp) else 165.dp
            CoverFlow(
                title = null, items = flow, isTv = m.isTv, startIndex = cur,
                width = tvW, reflection = if (m.isTv) 0f else 0.3f, compact = m.isTv,
                autoMs = 5000, showCaption = false, onCurrent = { cur = it }, centerScale = 1.5f,
                // TV : ▼ des onglets → affiches (◀ ▶ défilent) ; ▼ → Lecture / Plus d'infos ; ▼ → rangées
                focusRequester = if (m.isTv) flowFr else null, downTo = if (m.isTv) playFr else null,
                paused = infoFocused
            ) { i -> m.go(Screen.MovieDetail(films[i])) }
            Box(Modifier.fillMaxWidth().padding(horizontal = LocalPad.current), contentAlignment = Alignment.Center) { Info(center = true) }
            Spacer(Modifier.height(6.dp))
        }
    }
}

fun openItem(m: AppModel, obj: Any) {
    when (obj) {
        is Vod -> m.go(Screen.MovieDetail(obj))
        is Series -> m.go(Screen.SeriesDetail(obj))
    }
}

@Composable
private fun ProgressCard(m: AppModel, p: Progress, w: androidx.compose.ui.unit.Dp, vods: Map<String, Vod>, series: Map<String, Series>,
                         requester: androidx.compose.ui.focus.FocusRequester? = null, onAskRemove: () -> Unit = {}) {
    PosterCard(p.title, p.img, w, progress = p.fraction, badge = p.subtitle.ifBlank { null }, kind = if (p.kind == "vod") "movie" else "tv",
        requester = requester, onLongClick = { onAskRemove(); m.askRemoveProgress(p) }) {
        if (p.kind == "vod") {
            val v = vods[p.itemId] ?: Vod(p.itemId, p.title, p.img, "", "", p.ext, 0)
            m.go(Screen.MovieDetail(v))
        } else {
            val s = series[p.parentId] ?: Series(p.parentId, p.title, p.img, "", "", "", "", 0)
            m.go(Screen.SeriesDetail(s))
        }
    }
}

@Composable
fun RowSection(title: String, content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    val m = LocalPad.current
    Column(Modifier.padding(top = 18.dp)) {
        SectionTitle(title, Modifier.padding(start = m, bottom = 10.dp))
        LazyRow(
            contentPadding = PaddingValues(horizontal = m, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            content = content
        )
    }
}

val LocalPad = staticCompositionLocalOf { 16.dp }

@Composable
private fun Hero(m: AppModel, v: Vod, onNoImage: () -> Unit = {}) {
    var info by remember(v.id) { mutableStateOf<VodInfo?>(null) }
    var infoDone by remember(v.id) { mutableStateOf(false) }
    LaunchedEffect(v.id) {
        info = withContext(Dispatchers.IO) { try { m.client?.vodInfo(v.id) } catch (_: Exception) { null } }
        infoDone = true
    }
    val land = isPhoneLandscape(m.isTv)
    val sh = screenHeightDp()
    val h = if (m.isTv) 400.dp else if (land) sh * 0.68f else sh * 0.66f
    val anim = m.store.anim3d
    val kb = if (anim) {
        val t = androidx.compose.animation.core.rememberInfiniteTransition(label = "heroZoom")
        t.animateFloat(
            initialValue = 1f, targetValue = 1.08f,
            animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                androidx.compose.animation.core.tween<Float>(20_000), androidx.compose.animation.core.RepeatMode.Reverse
            ),
            label = "heroZoom"
        ).value
    } else 1f
    Box(Modifier.fillMaxWidth().height(h).clipToBounds()) {
        // Images à essayer dans l'ordre : grande image, affiche ; si aucune ne marche → film suivant
        val tart = rememberTmdbArt("movie", v.name)
        val imgs = listOfNotNull(tart?.backdrop?.ifBlank { null }, info?.backdrop?.ifBlank { null }, v.icon.ifBlank { null }).distinct()
        var ci by remember(v.id, imgs.size) { mutableIntStateOf(0) }
        val img = imgs.getOrNull(ci)
        var allFailed by remember(v.id, imgs.size) { mutableStateOf(false) }
        LaunchedEffect(infoDone, allFailed, imgs.size) { if (infoDone && (allFailed || imgs.isEmpty())) onNoImage() }
        if (img != null) AsyncImage(
            model = img, contentDescription = null, contentScale = ContentScale.Crop,
            onError = { if (ci + 1 < imgs.size) ci++ else allFailed = true },
            modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = kb; scaleY = kb }
        )
        // Téléphone en portrait : l'image reste bien visible (seulement un dégradé en bas pour le texte)
        if (land || m.isTv) Box(Modifier.fillMaxSize().background(leftFade()))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 0.75f to C.Bg.copy(alpha = 0.75f), 1f to C.Bg)))
        Column(
            Modifier.align(Alignment.BottomStart).padding(start = LocalPad.current, end = LocalPad.current, bottom = 20.dp).widthIn(max = 620.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Nouveau visuel : titre fin et espacé, infos avec badges
            TitleArt(v.name, "movie", if (m.isTv) 40.sp else 30.sp, if (m.isTv) 110.dp else 86.dp)
            MetaLine(
                listOfNotNull(
                    info?.year?.ifBlank { null } ?: com.lumo.tv.data.TmdbArt.split(v.name).second.ifBlank { null },
                    prettyDuration(info?.duration),
                    info?.genre?.ifBlank { null }?.split(",")?.firstOrNull()?.trim(),
                    v.rating.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ %.1f".format(it) }
                ),
                versionBadges(v.name), fontSize = 13.sp
            )
            var plot by remember(v.id) { mutableStateOf("") }
            LaunchedEffect(info, infoDone) {
                plot = info?.plot?.trim().orEmpty().ifBlank { if (infoDone) withContext(Dispatchers.IO) { com.lumo.tv.data.TmdbArt.overview("movie", v.name) } else "" }
            }
            if (plot.isNotBlank()) Text(plot, color = Color(0xFFDADADA), fontSize = 14.sp, lineHeight = 20.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LumoButton("Lecture", icon = { Icon(Icons.Default.PlayArrow, null, tint = Color.Black) }) {
                    m.go(Screen.Player(com.lumo.tv.Playable.Movie(v)))
                }
                LumoButton("Plus d'infos", primary = false, icon = { Icon(Icons.Default.Info, null, tint = Color.White) }) {
                    m.go(Screen.MovieDetail(v))
                }
            }
        }
    }
}

/** Téléphone « Ciné noir » : affiche géante, surtitre (rang du Top 10 ou « À la une »), titre XXL, Lecture pleine largeur. */
@Composable
private fun CineHero(m: AppModel, v: Vod, rank: Int, onNoImage: () -> Unit = {}) {
    var info by remember(v.id) { mutableStateOf<VodInfo?>(null) }
    var infoDone by remember(v.id) { mutableStateOf(false) }
    LaunchedEffect(v.id) {
        info = withContext(Dispatchers.IO) { try { m.client?.vodInfo(v.id) } catch (_: Exception) { null } }
        infoDone = true
    }
    val au = C.aurora
    val h = screenHeightDp() * (if (au) 0.64f else 0.72f)
    Box(
        Modifier.fillMaxWidth()
            .then(if (au) Modifier.padding(start = 12.dp, end = 12.dp, top = 64.dp) else Modifier)
            .height(h)
            .then(if (au) Modifier.clip(RoundedCornerShape(34.dp)) else Modifier)
            .clipToBounds().clickable { m.go(Screen.MovieDetail(v)) }
    ) {
        // Affiche (format portrait) en priorité : elle remplit l'écran du téléphone ; sinon la grande image
        val tart = rememberTmdbArt("movie", v.name)
        val imgs = listOfNotNull(tart?.poster?.ifBlank { null }, v.icon.ifBlank { null }, tart?.backdrop?.ifBlank { null }, info?.backdrop?.ifBlank { null }).distinct()
        var ci by remember(v.id, imgs.size) { mutableIntStateOf(0) }
        var allFailed by remember(v.id, imgs.size) { mutableStateOf(false) }
        LaunchedEffect(infoDone, allFailed, imgs.size) { if (infoDone && (allFailed || imgs.isEmpty())) onNoImage() }
        imgs.getOrNull(ci)?.let { img ->
            AsyncImage(model = img, contentDescription = null, contentScale = ContentScale.Crop, alignment = Alignment.TopCenter,
                onError = { if (ci + 1 < imgs.size) ci++ else allFailed = true }, modifier = Modifier.fillMaxSize())
        }
        HeroTrailer(m, v.name)
        // Un seul dégradé : léger en haut (logo lisible), noir profond en bas
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color(0x99000000), 0.16f to Color.Transparent, 0.48f to Color.Transparent, 0.78f to Color(0xD9000000), 1f to Color.Black)))
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (au) Row(
                Modifier.clip(RoundedCornerShape(50)).background(Color(0x24FFFFFF)).border(1.dp, Color(0x2EFFFFFF), RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(7.dp).background(C.AuB, androidx.compose.foundation.shape.CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(if (rank >= 0) "N°${rank + 1} du Top 10 de la semaine" else "À la une", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            } else Text(
                if (rank >= 0) "N°${rank + 1} DU TOP 10 DE LA SEMAINE" else "À LA UNE",
                color = Color(0xFFFF5A64), fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.5.sp
            )
            if (au) TitleArt(v.name, "movie", 46.sp, 110.dp) else TitleArt(v.name, "movie", 38.sp, 96.dp)
            Text(
                listOfNotNull(
                    info?.genre?.ifBlank { null }?.split(",")?.firstOrNull()?.trim(),
                    info?.year?.ifBlank { null } ?: com.lumo.tv.data.TmdbArt.split(v.name).second.ifBlank { null },
                    prettyDuration(info?.duration),
                    v.rating.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ %.1f".format(it) }
                ).joinToString("  ·  "),
                color = Color(0xFFBDBDBD), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).height(if (au) 54.dp else 50.dp).clip(RoundedCornerShape(50))
                        .then(if (au) Modifier.background(Brush.horizontalGradient(listOf(C.AuA, C.AuB))) else Modifier.background(Color.White))
                        .clickable { m.go(Screen.Player(com.lumo.tv.Playable.Movie(v))) },
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
                ) {
                    val onBtn = if (au) Color(0xFF1A0A05) else Color.Black
                    Icon(Icons.Default.PlayArrow, null, tint = onBtn, modifier = Modifier.size(26.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Lecture", color = onBtn, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
                val fav = m.isFav("vod", v.id)
                CineRound(if (fav) "✓" else "+", if (fav) "Retirer de Ma liste" else "Ajouter à Ma liste") { m.toggleFav("vod", v.id) }
                CineRound("i", "Plus d'infos") { m.go(Screen.MovieDetail(v)) }
            }
        }
    }
}

@Composable
private fun CineRound(label: String, desc: String, onClick: () -> Unit) {
    val au = C.aurora
    Box(
        Modifier.size(if (au) 54.dp else 50.dp).clip(androidx.compose.foundation.shape.CircleShape).background(if (au) Color(0x2EFFFFFF) else Color(0xFF232326))
            .border(1.dp, if (au) Color(0x3DFFFFFF) else Color(0xFF3A3A3E), androidx.compose.foundation.shape.CircleShape)
            .clickable(onClickLabel = desc, onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Text(label, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
}

/** Téléphone « Ciné noir » : « Reprendre » en vignettes paysage avec fine barre de progression rouge. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun CineProgressCard(m: AppModel, p: Progress, vods: Map<String, Vod>, series: Map<String, Series>, onAskRemove: () -> Unit) {
    val art = rememberTmdbArt(if (p.kind == "vod") "movie" else "tv", p.title)
    val img = art?.backdrop?.ifBlank { null } ?: p.img
    val open = {
        if (p.kind == "vod") m.go(Screen.MovieDetail(vods[p.itemId] ?: Vod(p.itemId, p.title, p.img, "", "", p.ext, 0)))
        else m.go(Screen.SeriesDetail(series[p.parentId] ?: Series(p.parentId, p.title, p.img, "", "", "", "", 0)))
    }
    Column(Modifier.width(210.dp).combinedClickable(onClick = { open() }, onLongClick = { onAskRemove(); m.askRemoveProgress(p) })) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)).background(Color(0xFF1A1A1D))) {
            if (img.isNotBlank()) AsyncImage(model = img, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            Box(Modifier.align(Alignment.Center).size(38.dp).background(Color(0x99000000), androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.PlayArrow, null, tint = Color.White, modifier = Modifier.size(22.dp))
            }
            Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color(0x55FFFFFF))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(p.fraction.coerceIn(0.02f, 1f)).background(C.Red))
            }
        }
        Text(com.lumo.tv.data.TmdbArt.split(p.title).first.ifBlank { p.title }, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
        if (p.subtitle.isNotBlank()) Text(p.subtitle, color = Color(0xFF9A9A9A), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Téléphone « Aurora » : « Reprendre » en vignettes arrondies, titre sur l'image, barre de progression dégradée. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun AuroraProgressCard(m: AppModel, p: Progress, vods: Map<String, Vod>, series: Map<String, Series>, onAskRemove: () -> Unit) {
    val art = rememberTmdbArt(if (p.kind == "vod") "movie" else "tv", p.title)
    val img = art?.backdrop?.ifBlank { null } ?: p.img
    val open = {
        if (p.kind == "vod") m.go(Screen.MovieDetail(vods[p.itemId] ?: Vod(p.itemId, p.title, p.img, "", "", p.ext, 0)))
        else m.go(Screen.SeriesDetail(series[p.parentId] ?: Series(p.parentId, p.title, p.img, "", "", "", "", 0)))
    }
    Box(
        Modifier.width(214.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(20.dp)).background(Color(0xFF16131F))
            .combinedClickable(onClick = { open() }, onLongClick = { onAskRemove(); m.askRemoveProgress(p) })
    ) {
        if (img.isNotBlank()) AsyncImage(model = img, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 1f to Color(0xD9000000))))
        Column(Modifier.align(Alignment.BottomStart).padding(start = 12.dp, end = 12.dp, bottom = 14.dp)) {
            Text(com.lumo.tv.data.TmdbArt.split(p.title).first.ifBlank { p.title }, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (p.subtitle.isNotBlank()) Text(p.subtitle, color = Color(0xD9FFFFFF), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color(0x47FFFFFF))) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(p.fraction.coerceIn(0.02f, 1f)).background(Brush.horizontalGradient(listOf(C.AuA, C.AuB))))
        }
    }
}

/** Accueil TV « cinéma » : image du film en plein écran, titre fin et espacé, badges, boutons en pilule. */
@Composable
private fun FireHero(m: AppModel, v: Vod, count: Int, index: Int, onStep: (Int) -> Unit, onDown: () -> Unit = {}, downTo: androidx.compose.ui.focus.FocusRequester? = null, onNoImage: () -> Unit,
                     alt: Any? = null, full: Boolean = false, showButtons: Boolean = true) {
    val infos = remember { mutableStateMapOf<String, VodInfo?>() }
    val plots = remember { mutableStateMapOf<String, String>() }
    // Ce qui est affiché : le film du bandeau, ou (TV) l'affiche sélectionnée dans les rangées
    val shown: Any = alt?.takeIf { it is Vod || it is Series } ?: v
    fun keyOf(o: Any) = when (o) { is Series -> "s" + o.id; is Vod -> "v" + o.id; else -> "" }
    LaunchedEffect(keyOf(shown)) {
        val k = keyOf(shown)
        if (!plots.containsKey(k)) when (val o = shown) {
            is Vod -> {
                val inf = withContext(Dispatchers.IO) { try { m.client?.vodInfo(o.id) } catch (_: Exception) { null } }
                infos[o.id] = inf
                plots[k] = inf?.plot?.trim().orEmpty().ifBlank { withContext(Dispatchers.IO) { com.lumo.tv.data.TmdbArt.overview("movie", o.name) } }
            }
            is Series -> plots[k] = o.plot.trim().ifBlank { withContext(Dispatchers.IO) { com.lumo.tv.data.TmdbArt.overview("tv", o.name) } }
        }
    }
    val bg = C.Bg
    val sh = screenHeightDp()
    // Hauteur : plein écran en mode TV « scène » (les rangées passent par-dessus le bas), sinon la 1re rangée dépasse en bas
    val h = if (full) sh else sh * 0.74f
    Box(Modifier.fillMaxWidth().height(h)) {
        androidx.compose.animation.Crossfade(targetState = shown, animationSpec = androidx.compose.animation.core.tween(if (full) 260 else 700), label = "cineImg", modifier = Modifier.fillMaxSize()) { f ->
            val fn = when (f) { is Series -> f.name; is Vod -> f.name; else -> "" }
            val fic = when (f) { is Series -> f.cover; is Vod -> f.icon; else -> "" }
            val art = rememberTmdbArt(if (f is Series) "tv" else "movie", fn)
            val imgs = listOfNotNull(art?.backdrop?.ifBlank { null }, (f as? Vod)?.let { infos[it.id]?.backdrop?.ifBlank { null } }, fic.ifBlank { null }).distinct()
            var ci by remember(keyOf(f), imgs.size) { mutableIntStateOf(0) }
            Box(Modifier.fillMaxSize()) {
                imgs.getOrNull(ci)?.let { img ->
                    AsyncImage(model = coil.request.ImageRequest.Builder(androidx.compose.ui.platform.LocalContext.current).data(img).size(1280, 720).build(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                        onError = { if (ci + 1 < imgs.size) ci++ else if (f === v) onNoImage() })
                }
            }
        }
        // Dégradés : sombre à gauche (texte lisible) et en bas (continuité avec les rangées)
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to bg.copy(alpha = 0.95f), 0.38f to bg.copy(alpha = 0.7f), 0.75f to Color.Transparent)))
        Box(Modifier.fillMaxSize().background(if (full) Brush.verticalGradient(0.3f to Color.Transparent, 0.6f to bg.copy(alpha = 0.8f), 1f to bg) else Brush.verticalGradient(0.5f to Color.Transparent, 1f to bg)))
        Column(
            if (full) Modifier.align(Alignment.TopStart).fillMaxWidth(0.55f).padding(start = LocalPad.current, top = 44.dp)
            else Modifier.align(Alignment.CenterStart).fillMaxWidth(0.5f).padding(start = LocalPad.current, top = 40.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            androidx.compose.animation.AnimatedContent(targetState = shown, label = "cineTxt", transitionSpec = {
                androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220)) togetherWith androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120))
            }) { f ->
                Column(verticalArrangement = Arrangement.spacedBy(if (full) 8.dp else 10.dp)) {
                    val fn = when (f) { is Series -> f.name; is Vod -> f.name; else -> "" }
                    TitleArt(fn, if (f is Series) "tv" else "movie", if (full) 34.sp else 40.sp, if (full) 84.dp else 110.dp)
                    when (f) {
                        is Vod -> {
                            val inf = infos[f.id]
                            MetaLine(
                                listOfNotNull(
                                    inf?.year?.ifBlank { null } ?: com.lumo.tv.data.TmdbArt.split(f.name).second.ifBlank { null },
                                    prettyDuration(inf?.duration),
                                    inf?.genre?.ifBlank { null }?.split(",")?.firstOrNull()?.trim(),
                                    f.rating.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ %.1f".format(it) }
                                ),
                                versionBadges(f.name)
                            )
                        }
                        is Series -> MetaLine(
                            listOfNotNull(f.year.ifBlank { null }, "Série", f.rating.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ %.1f".format(it) }),
                            versionBadges(f.name)
                        )
                    }
                    plots[keyOf(f)]?.takeIf { it.isNotBlank() }?.let {
                        Text(it, color = Color(0xFFD6D6D6), fontSize = if (full) 14.sp else 15.sp, lineHeight = if (full) 19.sp else 21.sp, maxLines = if (full && !showButtons) 2 else 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            // ▼ depuis les onglets du haut → « Lecture »
            val lectureFr = remember { androidx.compose.ui.focus.FocusRequester() }
            DisposableEffect(lectureFr) { m.tvEntry = lectureFr; onDispose { if (m.tvEntry === lectureFr) m.tvEntry = null } }
            // Boutons hors de l'animation : la sélection de la télécommande ne saute pas quand le film change
            val btnAlpha by androidx.compose.animation.core.animateFloatAsState(if (showButtons) 1f else 0f, label = "btn")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 6.dp).graphicsLayer { alpha = btnAlpha }.onPreviewKeyEvent { e ->
                if (e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown && e.key == androidx.compose.ui.input.key.Key.DirectionDown) onDown()
                false
            }) {
                LumoButton("Lecture", requester = lectureFr, modifier = Modifier.then(downTo?.let { d -> Modifier.focusProperties { down = d } } ?: Modifier).onPreviewKeyEvent { e ->
                    if (e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown && e.key == androidx.compose.ui.input.key.Key.DirectionLeft) { onStep(-1); true } else false
                }, icon = { Icon(Icons.Default.PlayArrow, null, tint = Color.Black) }) {
                    m.go(Screen.Player(com.lumo.tv.Playable.Movie(v)))
                }
                LumoButton("Plus d'infos", primary = false, modifier = Modifier.then(downTo?.let { d -> Modifier.focusProperties { down = d } } ?: Modifier).onPreviewKeyEvent { e ->
                    if (e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown && e.key == androidx.compose.ui.input.key.Key.DirectionRight) { onStep(1); true } else false
                }, icon = { Icon(Icons.Default.Info, null, tint = Color.White) }) {
                    m.go(Screen.MovieDetail(v))
                }
            }
        }
        if (count > 1 && showButtons) Row(
            Modifier.align(Alignment.BottomEnd).padding(end = 48.dp, bottom = if (full) sh * 0.28f else 90.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            repeat(count) { i ->
                val on = i == index
                Box(Modifier.height(4.dp).width(if (on) 16.dp else 6.dp).background(if (on) Color.White else Color(0x55FFFFFF), RoundedCornerShape(2.dp)))
            }
        }
    }
}

@Composable
private fun ChannelCard(m: AppModel, c: com.lumo.tv.data.LiveStream, list: List<com.lumo.tv.data.LiveStream>) {
    LaunchedEffect(c.id) { m.loadNow(c.id) }
    val w = if (m.isTv) 220.dp else 170.dp
    FocusBox(modifier = Modifier.width(w), onClick = { m.go(Screen.Player(com.lumo.tv.Playable.Live(list, list.indexOf(c).coerceAtLeast(0)))) }) { _ ->
        Column(Modifier.fillMaxWidth().background(C.Card).padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.fillMaxWidth().height(if (m.isTv) 90.dp else 70.dp).background(Color(0xFF1F1F1F)), contentAlignment = Alignment.Center) {
                Text(c.name.take(3), color = C.Dim)
                if (c.icon.isNotBlank()) AsyncImage(model = c.icon, contentDescription = c.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(8.dp))
            }
            Text(c.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(m.nowPlaying[c.id]?.ifBlank { null } ?: "En direct", color = C.Sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}


/** Défilement minimal : on ne fait défiler que si l'élément sélectionné dépasse de l'écran. */
private val MinimalBringIntoView = object : androidx.compose.foundation.gestures.BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val trailing = offset + size
        return when {
            offset >= 0f && trailing <= containerSize -> 0f
            offset < 0f && trailing > containerSize -> 0f
            kotlin.math.abs(offset) < kotlin.math.abs(trailing - containerSize) -> offset
            else -> trailing - containerSize
        }
    }
}

/** Rangée sélectionnée au milieu de l'écran ; rien ne bouge tant qu'on est dans le bandeau du haut. */
private fun centeredSpec(inHero: () -> Boolean) = object : androidx.compose.foundation.gestures.BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
        if (inHero()) 0f else offset + size / 2f - containerSize * 0.55f
}


/**
 * Bande-annonce muette sur la grande affiche (téléphone, en Wi-Fi seulement) : elle apparaît en fondu après 3 s,
 * joue 40 s puis laisse la place au film suivant. Petit bouton pour mettre le son.
 */
@Composable
private fun HeroTrailer(m: AppModel, name: String) {
    if (m.isTv || !run { m.store.version; m.store.heroTrailers }) return
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val wifi = remember {
        try { !(ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).isActiveNetworkMetered } catch (_: Exception) { false }
    }
    if (!wifi || com.lumo.tv.data.TmdbArt.key.isBlank()) return
    var key by remember(name) { mutableStateOf("") }
    var show by remember(name) { mutableStateOf(false) }
    var muted by remember(name) { mutableStateOf(true) }
    var web by remember { mutableStateOf<android.webkit.WebView?>(null) }
    LaunchedEffect(name) {
        kotlinx.coroutines.delay(3000)
        key = withContext(Dispatchers.IO) { com.lumo.tv.data.TmdbArt.trailer("movie", name) }
        if (key.isBlank()) return@LaunchedEffect
        show = true; m.heroTrailerOn = true
        kotlinx.coroutines.delay(40_000)
        show = false; m.heroTrailerOn = false
    }
    DisposableEffect(name) { onDispose { m.heroTrailerOn = false; try { web?.destroy() } catch (_: Exception) { } } }
    androidx.compose.animation.AnimatedVisibility(show, enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(900)),
        exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(500))) {
        Box(Modifier.fillMaxSize()) {
            androidx.compose.ui.viewinterop.AndroidView(factory = { c ->
                // La vidéo remplit la zone (recadrée au centre) ; elle ne capte pas les touchers (l'affiche reste cliquable)
                object : android.webkit.WebView(c) {
                    override fun dispatchTouchEvent(ev: android.view.MotionEvent?) = false
                }.apply {
                    setBackgroundColor(android.graphics.Color.BLACK)
                    settings.javaScriptEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    val html = """<html><body style="margin:0;background:#000;overflow:hidden">
<iframe id="v" src="https://www.youtube-nocookie.com/embed/$key?autoplay=1&mute=1&controls=0&loop=1&playlist=$key&playsinline=1&modestbranding=1&rel=0&iv_load_policy=3&enablejsapi=1"
 allow="autoplay; encrypted-media" frameborder="0"
 style="position:absolute;top:0;left:50%;height:100%;width:177.78vh;min-width:100%;transform:translateX(-50%);pointer-events:none"></iframe>
</body></html>"""
                    loadDataWithBaseURL("https://lumo.app/", html, "text/html", "utf-8", null)
                    web = this
                }
            }, modifier = Modifier.fillMaxSize())
            // Son : touche le petit bouton
            Box(Modifier.align(Alignment.TopEnd).padding(top = 70.dp, end = 14.dp).size(40.dp).clip(androidx.compose.foundation.shape.CircleShape)
                .background(Color(0x88000000)).clickable {
                    muted = !muted
                    val f = if (muted) "mute" else "unMute"
                    web?.evaluateJavascript("document.getElementById('v').contentWindow.postMessage('{\"event\":\"command\",\"func\":\"$f\",\"args\":\"\"}','*')", null)
                }, contentAlignment = Alignment.Center) {
                Text(if (muted) "🔇" else "🔊", fontSize = 18.sp)
            }
        }
    }
}
