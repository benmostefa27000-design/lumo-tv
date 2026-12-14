package com.lumo.tv.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

/** Une modification locale à envoyer à la base de synchro (value == null : suppression). */
data class Change(val path: String, val value: JSONObject?)

/**
 * Données de l'utilisateur, gardées sur l'appareil et copiées dans la base de synchro :
 * profils, catégories supprimées, favoris et reprise de lecture par profil.
 */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("lumo", Context.MODE_PRIVATE)

    /** Change à chaque modification, pour rafraîchir l'interface. */
    var version by mutableIntStateOf(0)
        private set

    private var doc: JSONObject = try {
        JSONObject(prefs.getString("doc", "{}") ?: "{}")
    } catch (e: Exception) {
        JSONObject()
    }

    /** Identifiant de synchro : fixé à la première connexion, il ne change pas quand on change de source. */
    var syncKey: String
        get() = prefs.getString("syncKey", null)?.takeIf { it.isNotBlank() } ?: (account?.key() ?: "")
        set(v) { prefs.edit().putString("syncKey", v).apply() }

    /** Secret de chiffrement de la synchro (jamais envoyé en clair) : empreinte complète du compte principal. */
    var syncSecret: String
        get() = prefs.getString("syncSecret", null)?.takeIf { it.isNotBlank() }
            ?: account?.takeIf { it.key() == syncKey }?.fullKey()?.also { prefs.edit().putString("syncSecret", it).apply() } ?: ""
        set(v) { prefs.edit().putString("syncSecret", v).apply() }

    /** Sources enregistrées (synchronisées entre appareils, identifiants chiffrés). */
    fun sources(): List<Source> {
        val items = doc.optJSONObject("sources")?.optJSONObject("items") ?: return emptyList()
        val sec = syncSecret
        return items.keys().asSequence().mapNotNull { id ->
            val o = items.optJSONObject(id) ?: return@mapNotNull null
            val enc = o.optString("enc")
            val a = (if (enc.isNotBlank() && sec.isNotBlank()) Crypto.decrypt(enc, sec)?.let { Account.fromJson(JSONObject(it)) } else null)
                ?: Account.fromJson(o) ?: return@mapNotNull null
            Source(id, o.optString("name").ifBlank { a.server }, a) to o.optLong("order")
        }.sortedBy { it.second }.map { it.first }.toList()
    }

    fun saveSource(src: Source): Change {
        val sec = obj(doc, "sources")
        val items = obj(sec, "items")
        val order = items.optJSONObject(src.id)?.optLong("order") ?: System.currentTimeMillis()
        val secret = syncSecret
        // Identifiants chiffrés quand c'est possible (sinon ancien format, lisible par les anciennes versions)
        val o = if (secret.isNotBlank()) JSONObject().put("enc", Crypto.encrypt(src.account.toJson().toString(), secret)) else src.account.toJson()
        items.put(src.id, o.put("name", src.name).put("order", order))
        sec.put("ts", now())
        save()
        return Change("sources", JSONObject(sec.toString()))
    }

    /** Sources encore enregistrées en clair (anciennes versions) : à re-chiffrer. */
    fun plainSources(): List<Source> {
        if (syncSecret.isBlank()) return emptyList()
        val items = doc.optJSONObject("sources")?.optJSONObject("items") ?: return emptyList()
        val plainIds = items.keys().asSequence().filter { id -> items.optJSONObject(id)?.has("pass") == true }.toSet()
        return sources().filter { it.id in plainIds }
    }

    fun removeSource(id: String): Change {
        val sec = obj(doc, "sources")
        obj(sec, "items").remove(id)
        sec.put("ts", now())
        save()
        return Change("sources", JSONObject(sec.toString()))
    }

    var account: Account?
        get() = try { Account.fromJson(JSONObject(prefs.getString("account", "") ?: "")) } catch (e: Exception) { null }
        set(v) { prefs.edit().putString("account", v?.toJson()?.toString() ?: "").apply(); version++ }

    /** Équipes suivies (« PSG, Algérie ») : alerte avant chaque match trouvé dans le guide. */
    var teams: List<String>
        get() = (prefs.getString("teams", "") ?: "").split("\n").map { it.trim() }.filter { it.isNotBlank() }
        set(v) { prefs.edit().putString("teams", v.joinToString("\n")).apply(); version++ }

    /** Enregistrer automatiquement les matchs des équipes suivies (téléphone, chaînes avec rattrapage). */
    var teamsRecord: Boolean
        get() = prefs.getBoolean("teamsRecord", false)
        set(v) { prefs.edit().putBoolean("teamsRecord", v).apply(); version++ }

    /** Matchs déjà traités (pour ne pas reprogrammer deux fois). */
    var teamsSeen: Set<String>
        get() = prefs.getStringSet("teamsSeen", emptySet()) ?: emptySet()
        set(v) { prefs.edit().putStringSet("teamsSeen", v).apply() }

    /** Téléchargements : seulement en Wi-Fi (activé par défaut, pour ne pas vider le forfait). */
    var dlWifiOnly: Boolean
        get() = prefs.getBoolean("dlWifiOnly", true)
        set(v) { prefs.edit().putBoolean("dlWifiOnly", v).apply(); version++ }

    /** Style d'affichage (téléphone) : "cine" (Ciné noir), "night" (verre bleu nuit), "amber" (verre ambré), "classic" (d'origine). */
    var uiStyle: String
        get() = prefs.getString("uiStyle", "cine") ?: "cine"
        set(v) { prefs.edit().putString("uiStyle", v).apply(); version++ }

    /** Fréquence d'image adaptée (TV) : activée par défaut. */
    var matchFrameRate: Boolean
        get() = prefs.getBoolean("matchFps", true)
        set(v) { prefs.edit().putBoolean("matchFps", v).apply(); version++ }

    var liveFormat: String
        get() = prefs.getString("liveFormat", "ts") ?: "ts"
        set(v) { prefs.edit().putString("liveFormat", v).apply(); version++ }

    /** Format de l'image du lecteur (0 adapté, 1 plein écran, 2 étiré, 3 zoom 120 %, 4 zoom 135 %). */
    var videoMode: Int
        get() = prefs.getInt("videoMode", 0)
        set(v) { prefs.edit().putInt("videoMode", v).apply() }

    /** Défilement 3D et reflets (à couper si un vieux Fire Stick rame). */
    /** Bande-annonce muette qui démarre toute seule sur la grande affiche de l'accueil (téléphone, Wi-Fi). */
    var heroTrailers: Boolean
        get() = prefs.getBoolean("heroTrailers", true)
        set(v) { prefs.edit().putBoolean("heroTrailers", v).apply(); version++ }

    var anim3d: Boolean
        get() = prefs.getBoolean("anim3d", true)
        set(v) { prefs.edit().putBoolean("anim3d", v).apply(); version++ }

    var profileId: String?
        get() = prefs.getString("profileId", null)
        set(v) { prefs.edit().putString("profileId", v).apply(); version++ }

    /** Identifiant de cet appareil (pour « Regarder sur la TV »). */
    val deviceId: String
        get() = prefs.getString("deviceId", null) ?: java.util.UUID.randomUUID().toString().replace("-", "").take(16).also {
            prefs.edit().putString("deviceId", it).apply()
        }

    /** Langues préférées, retenues quand on les choisit dans le lecteur ("off" = sous-titres coupés). */
    var prefAudio: String
        get() = prefs.getString("prefAudio", "") ?: ""
        set(v) { prefs.edit().putString("prefAudio", v).apply() }
    var prefText: String
        get() = prefs.getString("prefText", "") ?: ""
        set(v) { prefs.edit().putString("prefText", v).apply() }

    /** Synchro du son mémorisée par chaîne / film / série (en millisecondes). */
    fun avDelay(key: String): Int = try { JSONObject(prefs.getString("avDelay", "{}") ?: "{}").optInt(key, 0) } catch (e: Exception) { 0 }
    fun setAvDelay(key: String, ms: Int) {
        val o = try { JSONObject(prefs.getString("avDelay", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }
        if (ms == 0) o.remove(key) else o.put(key, ms)
        prefs.edit().putString("avDelay", o.toString()).apply()
    }

    /** Rappels d'émissions programmés sur cet appareil. */
    fun reminders(): List<JSONObject> = try {
        val a = org.json.JSONArray(prefs.getString("reminders", "[]"))
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optLong("start") > System.currentTimeMillis() - 3600_000 }
    } catch (e: Exception) { emptyList() }

    fun saveReminders(list: List<JSONObject>) {
        val a = org.json.JSONArray(); list.forEach { a.put(it) }
        prefs.edit().putString("reminders", a.toString()).apply(); version++
    }

    var lastSync: Long
        get() = prefs.getLong("lastSync", 0)
        set(v) { prefs.edit().putLong("lastSync", v).apply() }

    fun clearAll() {
        prefs.edit().clear().apply()
        doc = JSONObject()
        version++
    }

    private fun save() {
        prefs.edit().putString("doc", doc.toString()).apply()
        version++
    }

    private fun obj(parent: JSONObject, key: String): JSONObject =
        parent.optJSONObject(key) ?: JSONObject().also { parent.put(key, it) }

    private fun csv(s: String): Set<String> = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    private fun now() = System.currentTimeMillis()

    // ---------- Catégories supprimées (communes à tous les profils) ----------

    fun deletedCats(kind: String): Set<String> = csv(doc.optJSONObject("cats")?.optString(kind) ?: "")

    fun setDeletedCats(kind: String, ids: Set<String>): Change {
        val c = obj(doc, "cats")
        c.put(kind, ids.joinToString(","))
        c.put("ts", now())
        save()
        return Change("cats", JSONObject(c.toString()))
    }

    // ---------- Réglages partagés (tri des chaînes…) ----------

    fun liveSort(): String = doc.optJSONObject("settings")?.optString("liveSort")?.ifBlank { null } ?: "tnt"

    fun setLiveSort(mode: String): Change {
        val sec = obj(doc, "settings")
        sec.put("liveSort", mode)
        sec.put("ts", now())
        save()
        return Change("settings", JSONObject(sec.toString()))
    }

    /** Clé TMDB (images d'épisodes, infos en français), partagée entre les appareils. */
    fun tmdbKey(): String = doc.optJSONObject("settings")?.optString("tmdbKey")?.trim() ?: ""

    fun setTmdbKey(k: String): Change {
        val sec = obj(doc, "settings")
        sec.put("tmdbKey", k.trim())
        sec.put("ts", now())
        save()
        return Change("settings", JSONObject(sec.toString()))
    }

    /** Nombre de lancements par chaîne (sur cet appareil, par profil) pour « Les plus regardées ». */
    fun watchCounts(pid: String): Map<String, Int> = try {
        val o = JSONObject(prefs.getString("watch_$pid", "{}") ?: "{}")
        o.keys().asSequence().associateWith { o.optInt(it) }
    } catch (e: Exception) { emptyMap() }

    fun addWatch(pid: String, streamId: String) {
        val o = try { JSONObject(prefs.getString("watch_$pid", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }
        o.put(streamId, o.optInt(streamId) + 1)
        prefs.edit().putString("watch_$pid", o.toString()).apply()
    }

    // ---------- Profils ----------

    fun profiles(): List<Profile> {
        val items = doc.optJSONObject("profiles")?.optJSONObject("items") ?: return emptyList()
        return items.keys().asSequence().mapNotNull { id ->
            val o = items.optJSONObject(id) ?: return@mapNotNull null
            Profile(id, o.optString("name"), o.optLong("color", 0xFF2F6FD6), o.optBoolean("kids"), o.optInt("order"), o.optString("photo"))
        }.sortedBy { it.order }.toList()
    }

    fun saveProfile(p: Profile): Change {
        val sec = obj(doc, "profiles")
        val items = obj(sec, "items")
        items.put(p.id, JSONObject().put("name", p.name).put("color", p.color).put("kids", p.kids).put("order", p.order).put("photo", p.photo))
        sec.put("ts", now())
        save()
        return Change("profiles", JSONObject(sec.toString()))
    }

    fun deleteProfile(id: String): List<Change> {
        val sec = obj(doc, "profiles")
        obj(sec, "items").remove(id)
        sec.put("ts", now())
        doc.optJSONObject("p")?.remove(id)
        save()
        return listOf(Change("profiles", JSONObject(sec.toString())), Change("p/$id", null))
    }

    /** Code parental (profil Enfants), commun à tous les appareils. */
    fun pin(): String = doc.optJSONObject("profiles")?.optString("pin") ?: ""

    fun setPin(pin: String): Change {
        val sec = obj(doc, "profiles")
        sec.put("pin", pin)
        sec.put("ts", now())
        save()
        return Change("profiles", JSONObject(sec.toString()))
    }

    // ---------- Favoris (par profil) ----------

    private fun profileDoc(pid: String) = obj(obj(doc, "p"), pid)

    fun favs(pid: String, kind: String): Set<String> =
        csv(doc.optJSONObject("p")?.optJSONObject(pid)?.optJSONObject("favs")?.optString(kind) ?: "")

    fun addFavs(pid: String, kind: String, ids: Collection<String>): Change {
        val f = obj(profileDoc(pid), "favs")
        val set = csv(f.optString(kind)).toMutableSet()
        set.addAll(ids)
        f.put(kind, set.joinToString(","))
        f.put("ts", now())
        save()
        return Change("p/$pid/favs", JSONObject(f.toString()))
    }

    fun toggleFav(pid: String, kind: String, id: String): Change {
        val f = obj(profileDoc(pid), "favs")
        val set = csv(f.optString(kind)).toMutableSet()
        if (!set.add(id)) set.remove(id)
        f.put(kind, set.joinToString(","))
        f.put("ts", now())
        save()
        return Change("p/$pid/favs", JSONObject(f.toString()))
    }

    // ---------- Reprise de lecture (par profil) ----------

    fun progress(pid: String): List<Progress> {
        val pr = doc.optJSONObject("p")?.optJSONObject(pid)?.optJSONObject("prog") ?: return emptyList()
        return pr.keys().asSequence().mapNotNull { k -> pr.optJSONObject(k)?.takeIf { !it.optBoolean("del") }?.let { Progress.fromJson(k, it) } }
            .sortedByDescending { it.ts }.toList()
    }

    fun progressFor(pid: String, key: String): Progress? =
        doc.optJSONObject("p")?.optJSONObject(pid)?.optJSONObject("prog")?.optJSONObject(key)?.takeIf { !it.optBoolean("del") }?.let { Progress.fromJson(key, it) }

    fun saveProgress(pid: String, p: Progress): Change {
        val pr = obj(profileDoc(pid), "prog")
        val o = p.toJson()
        pr.put(p.key, o)
        // Garder la liste raisonnable : 200 éléments max.
        if (pr.length() > 200) {
            val oldest = pr.keys().asSequence().minByOrNull { pr.optJSONObject(it)?.optLong("ts") ?: 0 }
            if (oldest != null) pr.remove(oldest)
        }
        save()
        return Change("p/$pid/prog/${p.key}", JSONObject(o.toString()))
    }

    /** Suppression = « pierre tombale » datée, pour que les autres appareils ne la remettent pas à la synchro. */
    fun removeProgress(pid: String, key: String): Change {
        val pr = obj(profileDoc(pid), "prog")
        val t = JSONObject().put("del", true).put("ts", now())
        pr.put(key, t)
        save()
        return Change("p/$pid/prog/$key", JSONObject(t.toString()))
    }

    // ---------- Fusion avec la base de synchro ----------

    /** Fusionne la copie distante ; renvoie ce qui est plus récent ici et doit être envoyé. */
    fun merge(remote: JSONObject): List<Change> {
        var changed = false
        val push = ArrayList<Change>()

        fun lww(path: String, l: JSONObject?, r: JSONObject?, apply: (JSONObject) -> Unit) {
            val lt = l?.optLong("ts", -1) ?: -1
            val rt = r?.optLong("ts", -1) ?: -1
            if (r != null && rt > lt) {
                apply(JSONObject(r.toString())); changed = true
            } else if (l != null && lt > rt) {
                push.add(Change(path, JSONObject(l.toString())))
            }
        }

        lww("cats", doc.optJSONObject("cats"), remote.optJSONObject("cats")) { doc.put("cats", it) }
        lww("profiles", doc.optJSONObject("profiles"), remote.optJSONObject("profiles")) { doc.put("profiles", it) }
        lww("settings", doc.optJSONObject("settings"), remote.optJSONObject("settings")) { doc.put("settings", it) }
        lww("sources", doc.optJSONObject("sources"), remote.optJSONObject("sources")) { doc.put("sources", it) }

        val rp = remote.optJSONObject("p") ?: JSONObject()
        val lp = obj(doc, "p")
        val ids = (rp.keys().asSequence().toList() + lp.keys().asSequence().toList()).toSet()
        for (pid in ids) {
            val r = rp.optJSONObject(pid) ?: JSONObject()
            val l = obj(lp, pid)
            lww("p/$pid/favs", l.optJSONObject("favs"), r.optJSONObject("favs")) { l.put("favs", it) }
            val rpr = r.optJSONObject("prog") ?: JSONObject()
            val lpr = obj(l, "prog")
            val keys = (rpr.keys().asSequence().toList() + lpr.keys().asSequence().toList()).toSet()
            for (k in keys) {
                val ro = rpr.optJSONObject(k)
                val lo = lpr.optJSONObject(k)
                val rt = ro?.optLong("ts", -1) ?: -1
                val lt = lo?.optLong("ts", -1) ?: -1
                if (ro != null && rt > lt) { lpr.put(k, ro); changed = true }
                else if (lo != null && lt > rt) push.add(Change("p/$pid/prog/$k", JSONObject(lo.toString())))
            }
        }
        if (changed) save()
        return push
    }
}
