package com.lumo.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.lumo.tv.AppModel
import com.lumo.tv.DlItem
import com.lumo.tv.Downloads
import com.lumo.tv.Playable
import com.lumo.tv.Screen
import com.lumo.tv.data.Episode
import com.lumo.tv.data.Series
import com.lumo.tv.data.Vod

private val Sheet = Color(0xFF17171A)
private val Line = Color(0xFF2C2C30)

/** Bouton « Télécharger » d'un film (téléphone). Montre l'état : %, compression, téléchargé. */
@Composable
fun DownloadMovieButton(m: AppModel, v: Vod, durationText: String?) {
    if (m.isTv) return
    val d = Downloads.items.firstOrNull { it.key == "vod_${v.id}" }
    var ask by remember { mutableStateOf(false) }
    val label = when (d?.state) {
        null -> "Télécharger"
        "queued" -> "En attente…"
        "downloading" -> "${(d.progress * 100).toInt()} % · ${Downloads.speedText(d.speed)}"
        "waitcompress" -> "Compression en attente"
        "compressing" -> "Compression ${(d.progress * 100).toInt()} %"
        "done" -> "Téléchargé ✓"
        else -> "Réessayer le téléchargement"
    }
    LumoButton(label, primary = false, icon = { Text("⬇", color = Color.White, fontSize = 16.sp) }) {
        when (d?.state) {
            null -> ask = true
            "error" -> Downloads.retry(d.key, m.store.dlWifiOnly)
            else -> m.go(Screen.Downloads)
        }
    }
    if (ask) {
        val base = m.dlForVod(v)
        if (base == null) ask = false
        else QualityDialog(m, listOf(base), Downloads.durationSecs(durationText), v.name) { ask = false }
    }
}

/** « Télécharger la saison » (téléphone). */
@Composable
fun DownloadSeasonButton(m: AppModel, s: Series, eps: List<Episode>, seasonLabel: String) {
    if (m.isTv || eps.isEmpty()) return
    var ask by remember { mutableStateOf(false) }
    val keys = eps.map { "ep_${it.id}" }.toSet()
    val have = Downloads.items.count { it.key in keys }
    LumoButton(if (have >= eps.size) "$seasonLabel téléchargée ✓" else "Télécharger la $seasonLabel".lowercase().replaceFirstChar { it.uppercase() }, primary = false,
        icon = { Text("⬇", color = Color.White, fontSize = 16.sp) }) {
        if (have >= eps.size) m.go(Screen.Downloads) else ask = true
    }
    if (ask) {
        val list = eps.filter { "ep_${it.id}" !in keys.filter { k -> Downloads.get(k) != null } }.mapNotNull { m.dlForEp(s, it) }
        QualityDialog(m, list, eps.filter { "ep_${it.id}" in list.map { d -> d.key } }.sumOf { it.durationSecs }, "${s.name} · $seasonLabel") { ask = false }
    }
}

/** Petite icône de téléchargement sur une ligne d'épisode (téléphone). */
@Composable
fun EpisodeDownloadIcon(m: AppModel, s: Series, e: Episode) {
    if (m.isTv) return
    val d = Downloads.items.firstOrNull { it.key == "ep_${e.id}" }
    var ask by remember { mutableStateOf(false) }
    Box(
        Modifier.size(40.dp).clip(CircleShape).clickable {
            when (d?.state) { null -> ask = true; "error" -> Downloads.retry(d.key, m.store.dlWifiOnly); else -> m.go(Screen.Downloads) }
        },
        contentAlignment = Alignment.Center
    ) {
        when (d?.state) {
            null -> Text("⬇", color = Color(0xFFBDBDBD), fontSize = 18.sp)
            "done" -> Text("✓", color = Color(0xFF4ADE80), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            "error" -> Text("!", color = C.Red, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            else -> Text("${(d.progress * 100).toInt()}%", color = Color.White, fontSize = 11.sp)
        }
    }
    if (ask) {
        val base = m.dlForEp(s, e)
        if (base == null) ask = false
        else QualityDialog(m, listOf(base), e.durationSecs, "${s.name} · S${e.season} É${e.num}") { ask = false }
    }
}

/** Choix de la qualité, avec la taille estimée de chaque option et la place libre. */
@Composable
private fun QualityDialog(m: AppModel, items: List<DlItem>, secs: Int, title: String, onDone: () -> Unit) {
    if (items.isEmpty()) { onDone(); return }
    // Taille d'origine : lue sur le serveur (1er élément) puis multipliée pour une saison
    val orig by produceState(initialValue = -2L, items.first().url) {
        val one = Downloads.remoteSize(items.first().url)
        value = if (one > 0) one * items.size else -1L
    }
    var q by remember { mutableStateOf("orig") }   // Original par défaut : prêt en quelques minutes
    var wifi by remember { mutableStateOf(m.store.dlWifiOnly) }
    val free = remember { Downloads.freeBytes() }
    val many = items.size > 1
    AlertDialog(
        onDismissRequest = onDone,
        containerColor = Sheet,
        title = {
            Column {
                Text("Télécharger", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(title + if (many) " · ${items.size} épisodes" else "", color = Color(0xFF9A9A9A), fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf(
                    Triple("orig", "Original", "Qualité maximale, prêt en quelques minutes"),
                    Triple("light", "Haute qualité · 720p", "Très bonne image, ≈ 480 Mo par heure"),
                    Triple("xlight", "Compact · 540p", "Bonne image, ≈ 290 Mo par heure")
                ).forEach { (id, name, hint) ->
                    val est = if (orig == -2L) -2L else Downloads.estimate(id, orig, secs)
                    val sel = q == id
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                            .background(if (sel) Color.White else Color(0xFF222226))
                            .border(1.dp, if (sel) Color.White else Line, RoundedCornerShape(14.dp))
                            .clickable { q = id }.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(name, color = if (sel) Color.Black else Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Text(hint, color = if (sel) Color(0xFF555555) else Color(0xFF9A9A9A), fontSize = 12.sp)
                        }
                        Text(
                            when { est == -2L -> "…"; est <= 0 -> "?"; else -> (if (many) "≈ " else "") + Downloads.human(est) },
                            color = if (sel) Color.Black else Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold
                        )
                    }
                }
                Text("Place libre : ${Downloads.human(free)}", color = Color(0xFF9A9A9A), fontSize = 12.sp)
                if (q != "orig") Text("Compressée en HEVC sur le téléphone après le téléchargement (ça peut prendre un moment, idéalement sur le chargeur).", color = Color(0xFF7A7A7A), fontSize = 11.sp, lineHeight = 15.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Seulement en Wi-Fi", color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Switch(checked = wifi, onCheckedChange = { wifi = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Red))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                m.store.dlWifiOnly = wifi
                items.forEach { Downloads.enqueue(it.copy(quality = q), wifi) }
                onDone()
            }) { Text("Télécharger", color = C.Red, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Annuler", color = Color(0xFFBDBDBD)) } }
    )
}

/** Écran « Téléchargements » : en cours, terminés, place utilisée. */
@Composable
fun DownloadsScreen(m: AppModel) {
    val list = Downloads.items.sortedWith(compareBy<DlItem> { if (it.state == "done") 1 else 0 }.thenByDescending { it.added })
    var del by remember { mutableStateOf<DlItem?>(null) }
    Column(Modifier.fillMaxSize().background(C.Bg)) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 8.dp)) {
            Text("Téléchargements", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Black)
            Text("${Downloads.human(Downloads.usedBytes()).replace("taille inconnue", "0 Mo")} utilisés · ${Downloads.human(Downloads.freeBytes())} libres",
                color = Color(0xFF9A9A9A), fontSize = 13.sp)
        }
        if (list.isEmpty()) {
            Empty("Rien de téléchargé pour l'instant. Ouvre un film ou une série et appuie sur « Télécharger » : tu pourras le regarder sans Internet.")
            return@Column
        }
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(list, key = { it.key }) { d -> DownloadRow(m, d, onDelete = { del = d }) }
            item { Spacer(Modifier.height(90.dp)) }
        }
    }
    del?.let { d ->
        AlertDialog(
            onDismissRequest = { del = null }, containerColor = Sheet,
            title = { Text(if (d.state == "done") "Supprimer le téléchargement ?" else "Annuler le téléchargement ?", color = Color.White) },
            text = { Text(d.title + if (d.subtitle.isNotBlank()) " · ${d.subtitle}" else "", color = Color(0xFFBDBDBD)) },
            confirmButton = { TextButton(onClick = { Downloads.remove(d.key); del = null }) { Text(if (d.state == "done") "Supprimer" else "Annuler le téléchargement", color = C.Red, fontWeight = FontWeight.Bold) } },
            dismissButton = { TextButton(onClick = { del = null }) { Text("Garder", color = Color(0xFFBDBDBD)) } }
        )
    }
}

@Composable
private fun DownloadRow(m: AppModel, d: DlItem, onDelete: () -> Unit) {
    val done = d.state == "done"
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF141416))
            .clickable(enabled = done) { play(m, d) }.padding(10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(Modifier.width(118.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)).background(Color(0xFF222226))) {
            if (d.img.isNotBlank()) AsyncImage(model = d.img, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            if (done) Box(Modifier.align(Alignment.Center).size(32.dp).background(Color(0x99000000), CircleShape), contentAlignment = Alignment.Center) {
                Text("▶", color = Color.White, fontSize = 14.sp)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(d.title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (d.subtitle.isNotBlank()) Text(d.subtitle, color = Color(0xFFBDBDBD), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val status = when (d.state) {
                "queued" -> "En attente" + if (m.store.dlWifiOnly) " (Wi-Fi)" else ""
                "scheduled" -> "⏺ Prévu · récupéré vers " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE).format(java.util.Date(d.notBefore))
                "downloading" -> "${(d.progress * 100).toInt()} % · ${Downloads.speedText(d.speed)}" + Downloads.etaText(d).let { if (it.isNotBlank()) " · $it" else "" }
                "waitcompress" -> "Téléchargé · compression en attente"
                "compressing" -> "Compression · ${(d.progress * 100).toInt()} %" + (if (d.etaSec > 0) " · ${Downloads.secsText(d.etaSec)}" else " · calcul du temps…")
                "done" -> "${Downloads.qualityName(d.quality)} · ${Downloads.human(d.bytes)}"
                else -> d.error.ifBlank { "Erreur" }
            }
            Text(status, color = if (d.state == "error") Color(0xFFFF6B6B) else Color(0xFF9A9A9A), fontSize = 12.sp, maxLines = 2)
            if (d.note.isNotBlank() && done) Text(d.note, color = Color(0xFF7A7A7A), fontSize = 11.sp, maxLines = 2)
            if (d.state == "downloading" || d.state == "compressing" || d.state == "waitcompress") Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0xFF2C2C30))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(d.progress.coerceIn(0.01f, 1f)).background(if (d.state == "compressing") Color(0xFFF0997B) else C.Red))
            }
            if (d.state == "error") Text("Réessayer", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clip(RoundedCornerShape(50)).clickable { Downloads.retry(d.key, m.store.dlWifiOnly) }.padding(vertical = 4.dp))
        }
        Box(Modifier.size(40.dp).clip(CircleShape).clickable { onDelete() }, contentAlignment = Alignment.Center) {
            Text(if (done) "🗑" else "✕", color = Color(0xFFBDBDBD), fontSize = 16.sp)
        }
    }
}

/** Lecture d'un téléchargement (le lecteur prend le fichier local tout seul). */
private fun play(m: AppModel, d: DlItem) {
    if (d.kind == "movie") {
        val v = m.vods.firstOrNull { it.id == d.itemId } ?: Vod(d.itemId, d.title, d.img, "", "", d.ext, 0)
        m.go(Screen.Player(Playable.Movie(v)))
    } else {
        val s = m.series.firstOrNull { it.id == d.seriesId } ?: Series(d.seriesId, d.title, d.img, "", "", "", "", 0)
        // Les épisodes téléchargés de la même série, dans l'ordre (l'épisode suivant s'enchaîne hors ligne)
        val eps = Downloads.items.filter { it.state == "done" && it.kind == "episode" && it.seriesId == d.seriesId }
            .sortedWith(compareBy({ it.season }, { it.num }))
            .map { Episode(it.itemId, it.season, it.num, it.epTitle, it.ext, it.img, "", 0) }
        val idx = eps.indexOfFirst { it.id == d.itemId }.coerceAtLeast(0)
        m.go(Screen.Player(Playable.Ep(s, eps, idx)))
    }
}

/** Raccourci compact vers les téléchargements (barre du haut du téléphone). */
@Composable
fun DownloadsShortcut(m: AppModel) {
    if (m.isTv) return
    val active = Downloads.items.count { it.state == "scheduled" || it.state == "downloading" || it.state == "compressing" || it.state == "queued" || it.state == "waitcompress" }
    Box(Modifier.size(44.dp).clip(CircleShape).clickable { m.go(Screen.Downloads) }, contentAlignment = Alignment.Center) {
        Text("⬇", color = Color(0xFFDADADA), fontSize = 19.sp)
        if (active > 0) Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(16.dp).background(C.Red, CircleShape), contentAlignment = Alignment.Center) {
            Text("$active", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        }
    }
}
