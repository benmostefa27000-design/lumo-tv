package com.lumo.tv.ui

import androidx.compose.ui.focus.onFocusChanged

import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.lumo.tv.AppModel
import com.lumo.tv.Playable
import com.lumo.tv.Screen
import com.lumo.tv.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collectLatest

// ---------------- Films / Séries par catégorie ----------------

@Composable
fun VodBrowser(m: AppModel, series: Boolean) {
    val kind = if (series) "series" else "vod"
    val cats = m.visibleCats(kind)
    val empty = if (series) m.series.isEmpty() else m.vods.isEmpty()
    if (empty) { if (m.loading) Loading() else Empty("Rien à afficher"); return }
    // On revient sur la dernière catégorie ouverte (au retour d'une fiche film/série)
    var sel by remember(kind) { mutableStateOf(m.lastCat[kind]?.takeIf { id -> cats.any { it.id == id } } ?: cats.firstOrNull()?.id ?: "") }
    if (cats.isNotEmpty() && cats.none { it.id == sel }) sel = cats.first().id
    LaunchedEffect(sel) { m.lastCat[kind] = sel }
    val cardW = if (m.isTv) 140.dp else 108.dp

    // TV : en-tête « cinéma » qui suit l'affiche sélectionnée (nom, image, note)
    // (lu uniquement dans VodHeader : bouger la sélection ne redessine que l'en-tête, pas toute la grille)
    val hdrState = remember(kind) { mutableStateOf<Triple<String, String, String>?>(null) }
    var hdr by hdrState
    val content: @Composable (Modifier) -> Unit = { mod ->
        if (series) {
            val list = key(sel, m.series) {
                val cat = sel; val all = m.series
                produceState(initialValue = emptyList<com.lumo.tv.data.Series>(), cat, all) {
                    value = withContext(Dispatchers.Default) { all.filter { it.catId == cat } }
                }.value
            }
            LaunchedEffect(list) { if (m.isTv && hdr == null) list.firstOrNull()?.let { hdr = Triple(it.name, it.cover, it.rating) } }
            val gs = rememberSavedGrid(m, "series|$sel")
            LazyVerticalGrid(GridCells.Adaptive(cardW), mod, state = gs, contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(list, key = { it.id }) { s ->
                    Box(Modifier.onFocusChanged { if (it.hasFocus) hdr = Triple(s.name, s.cover, s.rating) }) {
                        PosterCard(s.name, s.cover, cardW, badge = if (s.id in m.newEpisodes) "NOUVEAU" else null, kind = "tv") { m.go(Screen.SeriesDetail(s)) }
                    }
                }
            }
        } else {
            // Calcul en arrière-plan (grosses catégories) : l'écran ne se fige pas
            // (gardée en mémoire : au retour d'une fiche, la liste et la position sont là tout de suite)
            // key(sel) : chaque catégorie a sa propre liste (sinon l'ancienne restait affichée)
            val list = key(sel, m.vods) {
                val cat = sel; val vods = m.vods
                produceState(initialValue = m.filmListCache[cat]?.takeIf { it.first === vods }?.second ?: emptyList(), cat, vods) {
                    if (value.isNotEmpty()) return@produceState
                    val l = withContext(Dispatchers.Default) { m.dedupeFilms(vods.filter { it.catId == cat }.sortedByDescending { it.added }) }
                    m.filmListCache[cat] = vods to l
                    value = l
                }.value
            }
            LaunchedEffect(list) { if (m.isTv && hdr == null) list.firstOrNull()?.let { hdr = Triple(it.name, it.icon, it.rating) } }
            val gs = rememberSavedGrid(m, "vod|$sel")
            LazyVerticalGrid(GridCells.Adaptive(cardW), mod, state = gs, contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(list, key = { it.id }) { v ->
                    Box(Modifier.onFocusChanged { if (it.hasFocus) hdr = Triple(v.name, v.icon, v.rating) }) {
                        PosterCard(v.name, v.icon, cardW, kind = "movie") { m.go(Screen.MovieDetail(v)) }
                    }
                }
            }
        }
    }

    if (m.isTv) {
        // Nouveau visuel TV : image + titre de l'affiche sélectionnée en haut, catégories en pilules, affiches dessous
        Box(Modifier.fillMaxSize()) {
            val sh = screenHeightDp()
            VodHeader(hdrState, series, sh * 0.40f)
            Column(Modifier.fillMaxSize().padding(top = sh * 0.40f)) {
                LazyRow(contentPadding = PaddingValues(horizontal = 44.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(cats, key = { it.id }) { c ->
                        // ▼ depuis les onglets du haut → la catégorie en cours
                        val fr = remember { androidx.compose.ui.focus.FocusRequester() }
                        if (sel == c.id) DisposableEffect(fr) { m.tvEntry = fr; onDispose { if (m.tvEntry === fr) m.tvEntry = null } }
                        Chip(c.name, sel == c.id, requester = fr) { sel = c.id; hdr = null }
                    }
                }
                content(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 32.dp))
            }
        }
    } else if (false) {
        Row(Modifier.fillMaxSize().padding(start = 40.dp, end = 28.dp, top = 8.dp)) {
            LazyColumn(Modifier.width(250.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                items(cats, key = { it.id }) { c ->
                    FocusBox(modifier = Modifier.fillMaxWidth(), scale = 1.03f, onClick = { sel = c.id }) { f ->
                        Text(
                            c.name,
                            color = if (sel == c.id || f) Color.White else C.Sub,
                            fontWeight = if (sel == c.id) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth().background(if (sel == c.id) Color(0x1FFFFFFF) else Color.Transparent).padding(horizontal = 14.dp, vertical = 11.dp)
                        )
                    }
                }
            }
            content(Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        // Téléphone : les catégories en bas, près du pouce
        Column(Modifier.fillMaxSize()) {
            content(Modifier.weight(1f))
            LazyRow(Modifier.fillMaxWidth().background(Color(0xFF0E0E0E)), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(cats, key = { it.id }) { c -> Chip(c.name, sel == c.id) { sel = c.id } }
            }
        }
    }
}

/** En-tête « cinéma » des Films/Séries sur TV. Attend que la sélection se pose (défilement rapide = pas de rechargement d'image à chaque appui). */
@Composable
private fun VodHeader(src: State<Triple<String, String, String>?>, series: Boolean, height: androidx.compose.ui.unit.Dp) {
    var shown by remember { mutableStateOf(src.value) }
    LaunchedEffect(Unit) {
        snapshotFlow { src.value }.collectLatest { v ->
            if (shown != null && v != null) kotlinx.coroutines.delay(350)
            shown = v
        }
    }
    val h = shown
    Box(Modifier.fillMaxWidth().height(height)) {
        if (h != null) {
            androidx.compose.animation.Crossfade(targetState = h, animationSpec = androidx.compose.animation.core.tween(300), label = "vodHdr") { x ->
                val art = rememberTmdbArt(if (series) "tv" else "movie", x.first)
                val img = art?.backdrop?.ifBlank { null } ?: x.second
                if (img.isNotBlank()) AsyncImage(model = img, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
        }
        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.horizontalGradient(0f to Color(0xF2000000), 0.45f to Color(0xA6000000), 0.85f to Color.Transparent)))
        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(0.35f to Color.Transparent, 1f to C.Bg)))
        if (h != null) Column(Modifier.align(Alignment.BottomStart).padding(start = LocalPad.current, bottom = 18.dp).fillMaxWidth(0.55f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CinemaTitle(h.first, 30.sp, maxLines = 1)
            MetaLine(
                listOfNotNull(
                    com.lumo.tv.data.TmdbArt.split(h.first).second.ifBlank { null },
                    if (series) "Série" else "Film",
                    h.third.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ %.1f".format(it) }
                ),
                versionBadges(h.first)
            )
        }
    }
}

// ---------------- Ma liste ----------------

@Composable
fun MyListScreen(m: AppModel) {
    val favV = run { m.store.version; m.store.favs(m.pid, "vod") }
    val favS = run { m.store.version; m.store.favs(m.pid, "series") }
    val vods = m.vods.filter { it.id in favV }
    val series = m.series.filter { it.id in favS }
    val cardW = if (m.isTv) 140.dp else 108.dp
    val dlCount = if (m.isTv) 0 else com.lumo.tv.Downloads.items.size
    if (dlCount > 0) Row(
        Modifier.fillMaxWidth().padding(horizontal = LocalPad.current, vertical = 10.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
            .background(Color(0xFF17171A)).clickable { m.go(Screen.Downloads) }.padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("⬇  Téléchargements", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Text("$dlCount  ›", color = C.Sub, fontSize = 15.sp)
    }
    if (vods.isEmpty() && series.isEmpty()) { Empty("Ta liste est vide. Ajoute des films et des séries avec le bouton « Ma liste ».") ; return }
    LazyVerticalGrid(GridCells.Adaptive(cardW), Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = LocalPad.current, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(vods, key = { "v" + it.id }) { v -> PosterCard(v.name, v.icon, cardW, badge = "FILM", kind = "movie") { m.go(Screen.MovieDetail(v)) } }
        items(series, key = { "s" + it.id }) { s -> PosterCard(s.name, s.cover, cardW, badge = if (s.id in m.newEpisodes) "NOUVEAU" else "SÉRIE", kind = "tv") { m.go(Screen.SeriesDetail(s)) } }
    }
}

// ---------------- Fiche film ----------------

@Composable
fun MovieDetailScreen(m: AppModel, v0: Vod) {
    // Plusieurs versions du même film (VF, VOSTFR, 4K…) : on choisit avant de lancer
    // Versions trouvées en une fraction de seconde (sans attendre le calcul de tout le catalogue)
    val versions by produceState(initialValue = m.versionsOf(v0), v0.id) { value = m.findVersions(v0) }
    var v by remember(v0.id) { mutableStateOf(v0) }
    var info by remember(v.id) { mutableStateOf<VodInfo?>(null) }
    LaunchedEffect(v.id) { info = withContext(Dispatchers.IO) { try { m.client?.vodInfo(v.id) } catch (_: Exception) { null } } }
    val prog = m.progressFor("vod_${v.id}")
    val fav = m.isFav("vod", v.id)
    val pad = if (m.isTv) 56.dp else 18.dp
    Box(Modifier.fillMaxSize()) {
        val tart = rememberTmdbArt("movie", v.name)
        val img = tart?.backdrop?.ifBlank { null } ?: info?.backdrop?.ifBlank { null } ?: v.icon
        if (img.isNotBlank()) AsyncImage(model = img, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(leftFade()))
        Box(Modifier.fillMaxSize().background(bottomFade()))
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = pad, vertical = if (m.isTv) 56.dp else 24.dp).widthIn(max = 700.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!m.isTv) Spacer(Modifier.height(if (isPhoneLandscape(m.isTv)) 24.dp else 140.dp))
            TitleArt(v.name, "movie", if (m.isTv) 42.sp else 28.sp, if (m.isTv) 120.dp else 90.dp)
            MetaLine(
                listOfNotNull(
                    info?.year?.ifBlank { null } ?: com.lumo.tv.data.TmdbArt.split(v.name).second.ifBlank { null },
                    prettyDuration(info?.duration),
                    info?.genre?.ifBlank { null }?.split(",")?.take(2)?.joinToString(", ") { it.trim() },
                    (info?.rating?.ifBlank { null } ?: v.rating.ifBlank { null })?.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ %.1f".format(it) }
                ),
                if (versions.size > 1) emptyList() else versionBadges(v.name),
                fontSize = 15.sp
            )
            if (prog != null && !prog.finished && prog.dur > 0) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.width(200.dp).height(4.dp).background(Color(0x55FFFFFF))) { Box(Modifier.fillMaxHeight().fillMaxWidth(prog.fraction).background(C.Red)) }
                    Text("reste ${((prog.dur - prog.pos) / 60000).coerceAtLeast(1)} min", color = C.Sub, fontSize = 14.sp)
                }
            }
            if (versions.size > 1) {
                Text("Versions", color = C.Sub, fontSize = 13.sp)
                FlowRowCompat(spacing = 8.dp, center = false) {
                    versions.forEach { o -> Chip(m.versionLabel(o, versions), v.id == o.id) { v = o } }
                }
            }
            FlowRowCompat(spacing = 10.dp, center = false) {
                val resume = prog != null && !prog.finished && prog.pos > 30_000
                val fr = rememberAutoFocus(m.isTv)
                LumoButton(if (resume) "Reprendre" else "Lecture", requester = fr, icon = { Icon(Icons.Default.PlayArrow, null, tint = Color.Black) }) {
                    m.go(Screen.Player(Playable.Movie(v)))
                }
                if (resume) LumoButton("Depuis le début", primary = false) { m.go(Screen.Player(Playable.Movie(v, fromStart = true))) }
                LumoButton(if (fav) "Dans ma liste" else "Ma liste", primary = false, icon = { Icon(if (fav) Icons.Default.Check else Icons.Default.Add, null, tint = Color.White) }) {
                    m.toggleFav("vod", v.id)
                }
                TrailerButton("movie", v.name, info?.trailer)
                DownloadMovieButton(m, v, info?.duration)
                if (!m.isTv) SendToTvButton(m) {
                    org.json.JSONObject().put("type", "play_vod").put("id", v.id).put("title", v.name).put("img", v.icon).put("ext", v.ext)
                }
            }
            info?.plot?.takeIf { it.isNotBlank() }?.let { Text(it, color = Color.White, fontSize = 16.sp, lineHeight = 23.sp) }
            info?.cast?.takeIf { it.isNotBlank() }?.let { Text("Avec : $it", color = C.Sub, fontSize = 14.sp) }
            info?.director?.takeIf { it.isNotBlank() }?.let { Text("Réalisation : $it", color = C.Sub, fontSize = 14.sp) }
            if (info == null) Text("Chargement des infos…", color = C.Dim, fontSize = 13.sp)
            // La saga : les autres films de la même série de films, s'ils sont dans ton abonnement
            val tk = com.lumo.tv.data.TmdbArt.key
            val saga by produceState(initialValue = "" to emptyList<Vod>(), v0.id, tk) {
                if (tk.isBlank()) return@produceState
                val (name, titles) = withContext(Dispatchers.IO) { com.lumo.tv.data.TmdbArt.collectionTitles(v0.name) }
                val found = m.matchTitles(titles)
                if (found.size >= 2) value = name to found
            }
            if (saga.second.size >= 2) {
                Text(saga.first.ifBlank { "La saga" }, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 6.dp)) {
                    items(saga.second, key = { it.id }) { f ->
                        PosterCard(f.name, f.icon, if (m.isTv) 120.dp else 96.dp, badge = if (m.filmKey(f.name) == m.filmKey(v.name)) "EN COURS" else null, kind = "movie") {
                            if (m.filmKey(f.name) != m.filmKey(v.name)) m.go(Screen.MovieDetail(f))
                        }
                    }
                }
            }
        }
    }
}

// ---------------- Fiche série ----------------

@Composable
fun SeriesDetailScreen(m: AppModel, s: Series) {
    LaunchedEffect(s.id) { m.seenSeries(s.id) }
    var info by remember(s.id) { mutableStateOf<SeriesInfo?>(null) }
    val tart = rememberTmdbArt("tv", s.name)
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(s.id) {
        info = withContext(Dispatchers.IO) { try { m.client?.seriesInfo(s.id) } catch (_: Exception) { error = true; null } }
        // Titres et images manquants complétés depuis TVmaze (en arrière-plan)
        info?.let { base -> info = withContext(Dispatchers.IO) { try { com.lumo.tv.data.Tvmaze.enrich(m.http, s.name, s.cover, base, m.tmdbKey) } catch (_: Exception) { base } } }
    }
    val progress = m.progressList().filter { it.kind == "ep" && it.parentId == s.id }
    val last = progress.maxByOrNull { it.ts }
    val i = info
    var season by remember(i == null) { mutableStateOf(i?.episodes?.entries?.firstOrNull { e -> e.value.any { it.id == last?.itemId } }?.key ?: i?.seasons?.firstOrNull() ?: 1) }
    val fav = m.isFav("series", s.id)
    val pad = if (m.isTv) 56.dp else 16.dp

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            Box(Modifier.fillMaxWidth().height(if (m.isTv) 380.dp else if (isPhoneLandscape(m.isTv)) screenHeightDp() * 0.6f else 300.dp)) {
                val img = tart?.backdrop?.ifBlank { null } ?: i?.backdrop?.ifBlank { null } ?: s.cover
                if (img.isNotBlank()) AsyncImage(model = img, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().background(leftFade()))
                Box(Modifier.fillMaxSize().background(bottomFade()))
                Column(Modifier.align(Alignment.BottomStart).padding(horizontal = pad, vertical = 12.dp).widthIn(max = 700.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    TitleArt(s.name, "tv", if (m.isTv) 40.sp else 26.sp, if (m.isTv) 110.dp else 84.dp)
                    MetaLine(
                        listOfNotNull(
                            i?.year?.ifBlank { null } ?: s.year.ifBlank { null },
                            i?.seasons?.size?.takeIf { it > 0 }?.let { if (it > 1) "$it saisons" else "1 saison" },
                            i?.genre?.ifBlank { null }?.split(",")?.take(2)?.joinToString(", ") { it.trim() },
                            s.rating.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ %.1f".format(it) }
                        ),
                        versionBadges(s.name)
                    )
                    FlowRowCompat(spacing = 10.dp, center = false) {
                        val favFr = rememberAutoFocus(m.isTv)
                        if (i != null) {
                            val target = findResume(i, last)
                            if (target != null) {
                                val (eps, idx) = target
                                val ep = eps[idx]
                                LumoButton(if (last != null) "Reprendre S${ep.season} É${ep.num}" else "Lecture", icon = { Icon(Icons.Default.PlayArrow, null, tint = Color.Black) }) {
                                    m.go(Screen.Player(Playable.Ep(s, eps, idx)))
                                }
                                if (!m.isTv) SendToTvButton(m) {
                                    org.json.JSONObject().put("type", "play_ep").put("series", s.id).put("id", ep.id).put("title", s.name).put("img", s.cover)
                                }
                            }
                        }
                        LumoButton(if (fav) "Dans ma liste" else "Ma liste", primary = false, requester = favFr, icon = { Icon(if (fav) Icons.Default.Check else Icons.Default.Add, null, tint = Color.White) }) {
                            m.toggleFav("series", s.id)
                        }
                        TrailerButton("tv", s.name)
                    }
                }
            }
        }
        item {
            val plot = i?.plot?.ifBlank { null } ?: s.plot
            if (plot.isNotBlank()) Text(plot, color = C.Sub, fontSize = 15.sp, lineHeight = 21.sp, modifier = Modifier.padding(horizontal = pad, vertical = 8.dp).widthIn(max = 800.dp))
        }
        when {
            i == null && !error -> item { Box(Modifier.height(200.dp)) { Loading("Chargement des épisodes…") } }
            i == null -> item { Empty("Épisodes indisponibles") }
            else -> {
                item {
                    LazyRow(contentPadding = PaddingValues(horizontal = pad, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(i.seasons, key = { it }) { n -> Chip(if (n == 0) "Spécial" else "Saison $n", season == n) { season = n } }
                    }
                }
                val eps = i.episodes[season].orEmpty()
                if (!m.isTv && eps.isNotEmpty()) item {
                    Box(Modifier.padding(horizontal = pad, vertical = 4.dp)) { DownloadSeasonButton(m, s, eps, if (season == 0) "Spécial" else "Saison $season") }
                }
                itemsIndexed(eps, key = { _, e -> e.id }) { idx, e ->
                    val p = progress.firstOrNull { it.itemId == e.id }
                    FocusBox(modifier = Modifier.fillMaxWidth().padding(horizontal = pad, vertical = 4.dp), scale = 1.02f, onClick = {
                        m.go(Screen.Player(Playable.Ep(s, eps, idx)))
                    }) { f ->
                        Row(Modifier.fillMaxWidth().background(if (f) Color(0xFF2A2A2A) else Color.Transparent).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.width(if (m.isTv) 180.dp else 124.dp).aspectRatio(16f / 9f).background(C.Card2)) {
                                // Fond : grande image de la série (toujours visible tout de suite).
                                // Par-dessus : l'image de l'épisode, si elle finit par se charger (certains liens du fournisseur sont morts ou très lents).
                                val base = e.alt.ifBlank { (i?.backdrop ?: "").ifBlank { s.cover } }
                                if (base.isNotBlank()) AsyncImage(model = base, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                var epOk by remember(e.id, e.img) { mutableStateOf(true) }
                                if (e.img.isNotBlank() && e.img != base && epOk) AsyncImage(
                                    model = e.img, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                                    onError = { epOk = false },
                                    onSuccess = { st -> if (st.result.drawable.intrinsicWidth in 1..40) epOk = false }
                                )
                                if (p != null) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(Color(0x55FFFFFF))) {
                                    Box(Modifier.fillMaxHeight().fillMaxWidth(if (p.finished) 1f else p.fraction).background(C.Red))
                                }
                                // Épisode déjà vu : coche en haut à droite
                                if (p?.finished == true) Box(
                                    Modifier.align(Alignment.TopEnd).padding(4.dp).size(22.dp).background(Color(0xDD000000), androidx.compose.foundation.shape.RoundedCornerShape(50)),
                                    contentAlignment = Alignment.Center
                                ) { Text("✓", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("${e.num}. ${com.lumo.tv.data.cleanEpisodeTitle(e.title, s.name).ifBlank { "Épisode ${e.num}" }}", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val sub = listOfNotNull(
                                    e.durationSecs.takeIf { it > 0 }?.let { "${it / 60} min" },
                                    when { p == null -> null; p.finished -> "vu"; else -> "reste ${((p.dur - p.pos) / 60000).coerceAtLeast(1)} min" }
                                ).joinToString(" · ")
                                if (sub.isNotBlank()) Text(sub, color = C.Dim, fontSize = 12.sp)
                                if (m.isTv && e.plot.isNotBlank()) Text(e.plot, color = C.Sub, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            EpisodeDownloadIcon(m, s, e)
                        }
                    }
                }
            }
        }
    }
}

/** Épisode à lancer : la suite de celui en cours, sinon le tout premier. */
private fun findResume(info: SeriesInfo, last: Progress?): Pair<List<Episode>, Int>? {
    if (last != null) {
        for ((_, eps) in info.episodes) {
            val idx = eps.indexOfFirst { it.id == last.itemId }
            if (idx >= 0) {
                if (!last.finished) return eps to idx
                if (idx + 1 < eps.size) return eps to idx + 1
                val seasons = info.seasons
                val nextSeason = seasons.getOrNull(seasons.indexOf(eps[idx].season) + 1)
                val next = nextSeason?.let { info.episodes[it] }
                if (!next.isNullOrEmpty()) return next to 0
                return eps to idx
            }
        }
    }
    val first = info.seasons.firstOrNull { it > 0 } ?: info.seasons.firstOrNull() ?: return null
    val eps = info.episodes[first].orEmpty()
    return if (eps.isEmpty()) null else eps to 0
}


/** Position de défilement d'une grille, gardée quand on ouvre une fiche puis qu'on revient. */
@Composable
private fun rememberSavedGrid(m: AppModel, key: String): androidx.compose.foundation.lazy.grid.LazyGridState {
    val saved = m.lastPos[key]
    val st = remember(key) { androidx.compose.foundation.lazy.grid.LazyGridState(saved?.first ?: 0, saved?.second ?: 0) }
    DisposableEffect(key) { onDispose { m.lastPos[key] = st.firstVisibleItemIndex to st.firstVisibleItemScrollOffset } }
    return st
}
