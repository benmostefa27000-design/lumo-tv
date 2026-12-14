package com.lumo.tv.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.lumo.tv.AppModel
import com.lumo.tv.Playable
import com.lumo.tv.Screen
import com.lumo.tv.data.LiveStream

/**
 * Multivision : jusqu'à 4 chaînes à l'écran. Le son vient de la case choisie
 * (télécommande : on se déplace entre les cases ; téléphone : on touche une case).
 * OK / double appui : la chaîne en plein écran. Appui long : retirer la case.
 * Chaque case utilise une connexion de ton abonnement.
 */
@OptIn(UnstableApi::class)
@Composable
fun MultiviewScreen(m: AppModel) {
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    var audio by remember { mutableIntStateOf(0) }
    var pick by remember { mutableStateOf(m.multiview.isEmpty()) }
    val chans = m.multiview

    // Plein écran, écran allumé, paysage sur téléphone
    DisposableEffect(Unit) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val old = activity?.requestedOrientation
        if (!m.isTv) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (!m.isTv) activity?.requestedOrientation = old ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            m.closeMediaConnections()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val n = chans.size
        if (n == 0) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Multivision", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text("Ajoute jusqu'à 4 chaînes. Chaque case utilise un écran de ton abonnement.", color = C.Sub, fontSize = 14.sp)
                LumoButton("＋ Ajouter une chaîne", requester = rememberAutoFocus(true)) { pick = true }
            }
        } else {
            // 1 → plein écran ; 2 → côte à côte ; 3-4 → grille 2 × 2
            val rows = if (n <= 2) listOf((0 until n).toList()) else listOf(listOf(0, 1), (2 until 4).toList())
            Column(Modifier.fillMaxSize()) {
                rows.forEach { r ->
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        r.forEach { i ->
                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                if (i < n) {
                                    key(chans[i].id) {
                                        Tile(m, chans[i], muted = audio != i, focusFirst = i == 0,
                                            onSelect = { audio = i },
                                            onFull = {
                                                val st = chans[i]
                                                val list = m.live.filter { it.catId == st.catId }
                                                m.back()
                                                m.go(Screen.Player(Playable.Live(list, list.indexOfFirst { it.id == st.id }.coerceAtLeast(0))))
                                            },
                                            onRemove = { m.multiview.removeAt(i); if (audio >= m.multiview.size) audio = 0 })
                                    }
                                } else {
                                    // Case vide : ajouter une chaîne
                                    FocusBox(modifier = Modifier.fillMaxSize().padding(2.dp), shape = RoundedCornerShape(4.dp), scale = 1f, onClick = { pick = true }) { f ->
                                        Box(Modifier.fillMaxSize().background(if (f) Color(0xFF262626) else Color(0xFF111111)), contentAlignment = Alignment.Center) {
                                            Text("＋ Ajouter une chaîne", color = Color.White, fontSize = 16.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (n < 4 && n % 2 == 1 && n != 3) {
                // 1 seule chaîne : petit bouton pour en ajouter
                Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
                    LumoButton("＋ Chaîne", primary = false) { pick = true }
                }
            }
        }
    }

    if (pick) ChannelPicker(m, exclude = chans.map { it.id }.toSet(), onPick = { st ->
        if (m.multiview.size < 4) m.multiview.add(st)
        pick = false
    }, onDismiss = { pick = false })
}

@OptIn(UnstableApi::class)
@Composable
private fun Tile(
    m: AppModel, st: LiveStream, muted: Boolean, focusFirst: Boolean,
    onSelect: () -> Unit, onFull: () -> Unit, onRemove: () -> Unit
) {
    val ctx = LocalContext.current
    var err by remember { mutableStateOf<String?>(null) }
    var buffering by remember { mutableStateOf(true) }
    val player = remember(st.id) {
        val ds = OkHttpDataSource.Factory(m.mediaHttp)
        ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(ds))
            // Petit tampon : 4 lecteurs en même temps doivent rester légers
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(4000, 12000, 1500, 2500).build())
            .build().apply {
                setMediaItem(MediaItem.fromUri(m.client?.liveUrl(st.id, "ts") ?: ""))
                playWhenReady = true
                prepare()
            }
    }
    LaunchedEffect(muted) { player.volume = if (muted) 0f else 1f }
    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { buffering = state == Player.STATE_BUFFERING; if (state == Player.STATE_READY) err = null }
            override fun onPlayerError(error: PlaybackException) {
                val code = (error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode
                err = if (code != null && code in listOf(401, 403, 456, 458, 509, 429)) "Plus d'écran libre sur ton abonnement" else "Chaîne indisponible"
            }
        }
        player.addListener(l)
        onDispose { player.removeListener(l); player.release() }
    }
    val fr = rememberAutoFocus(m.isTv && focusFirst)
    FocusBox(
        modifier = Modifier.fillMaxSize().padding(2.dp), shape = RoundedCornerShape(4.dp), scale = 1f, border = false, requester = fr,
        onLongClick = onRemove, onClick = { if (!muted) onFull() else onSelect() }
    ) { f ->
        // TV : la case sélectionnée donne le son
        LaunchedEffect(f) { if (f && m.isTv) onSelect() }
        Box(Modifier.fillMaxSize().background(Color.Black).border(if (!muted) 3.dp else 0.dp, if (!muted) Color.White else Color.Transparent)) {
            AndroidView(factory = { c ->
                PlayerView(c).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    this.player = player
                }
            }, modifier = Modifier.fillMaxSize())
            Row(Modifier.align(Alignment.TopStart).padding(8.dp).background(Color(0xAA000000), RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (!muted) Text("🔊 ", fontSize = 12.sp)
                Text(st.name.substringAfter("|").trim(), color = Color.White, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (err != null) Text(err!!, color = Color.White, fontSize = 13.sp, modifier = Modifier.align(Alignment.Center).background(Color(0xCC000000), RoundedCornerShape(8.dp)).padding(10.dp))
            else if (buffering) Text("…", color = Color.White, fontSize = 22.sp, modifier = Modifier.align(Alignment.Center))
        }
    }
}

/** Choix d'une chaîne : favoris d'abord, puis recherche par nom. */
@Composable
private fun ChannelPicker(m: AppModel, exclude: Set<String>, onPick: (LiveStream) -> Unit, onDismiss: () -> Unit) {
    var q by remember { mutableStateOf("") }
    val allowed = remember { m.allowedCatIds("live") }
    val favs = remember { m.store.favs(m.pid, "live") }
    val list = remember(q) {
        val base = m.live.filter { it.catId in allowed && it.id !in exclude }
        if (q.isBlank()) base.filter { it.id in favs }.ifEmpty { base.take(60) }
        else { val n = m.norm(q); base.filter { m.norm(it.name).contains(n) }.take(80) }
    }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = C.Card,
        title = { Text("Ajouter une chaîne", color = Color.White) },
        text = {
            Column(Modifier.heightIn(max = 460.dp)) {
                OutlinedTextField(q, { q = it }, label = { Text("Nom de la chaîne") }, singleLine = true, colors = lumoTextFieldColors(), modifier = Modifier.fillMaxWidth())
                if (q.isBlank()) Text(if (favs.isEmpty()) "Chaînes" else "Tes favoris", color = C.Sub, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(list, key = { it.id }) { st ->
                        FocusBox(modifier = Modifier.fillMaxWidth(), scale = 1.02f, onClick = { onPick(st) }) { f ->
                            Text(st.name, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth().background(if (f) Color(0xFF2A2A2A) else Color(0xFF1A1A1A)).padding(12.dp))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Fermer", color = C.Red) } }
    )
}
