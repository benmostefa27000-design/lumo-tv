package com.lumo.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Mode secours : l'appli a planté au démarrage précédent. On affiche l'erreur (à prendre en photo)
 * sans rien charger d'autre, avec « Réparer » et « Ouvrir quand même ».
 */
@androidx.compose.runtime.Composable
fun SafeStartScreen(report: String, onContinue: () -> Unit, onRepair: () -> String) {
    var msg by remember { mutableStateOf("") }
    // Le résumé utile : en-tête + erreur + lignes de Lumo
    val short = remember(report) {
        val lines = report.lines()
        val head = lines.take(2)
        val key = lines.drop(2).filter { it.isNotBlank() }.filter { l -> !l.trimStart().startsWith("at ") || l.contains("com.lumo") }.take(16)
        (head + "" + key).joinToString("\n")
    }
    Column(Modifier.fillMaxSize().background(Color.Black).padding(24.dp)) {
        Text("Lumo a planté au démarrage", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text("Prends cet écran en photo et envoie-la à Claude, puis essaie « Réparer ».", color = Color(0xFFBDBDBD), fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
        Column(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF141414), RoundedCornerShape(12.dp)).padding(12.dp).verticalScroll(rememberScrollState())) {
            Text(short, color = Color.White, fontSize = 11.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace)
        }
        if (msg.isNotBlank()) Text(msg, color = Color(0xFF4ADE80), fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
        Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LumoButton("Réparer", primary = false, requester = null) { msg = onRepair() }
            LumoButton("Ouvrir quand même", primary = true, requester = rememberAutoFocus(true)) { onContinue() }
        }
    }
}
