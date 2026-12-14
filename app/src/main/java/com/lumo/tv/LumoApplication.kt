package com.lumo.tv

import android.app.Application
import android.content.Context

/**
 * Application : installe le rattrapage des plantages le plus tôt possible et prépare le « mode secours ».
 * WorkManager (téléchargements) n'est plus lancé tout seul au démarrage : on l'initialise nous-mêmes, plus tard,
 * pour qu'un souci de téléchargement ne puisse plus empêcher l'appli de s'ouvrir.
 */
class LumoApplication : Application(), androidx.work.Configuration.Provider {
    override fun onCreate() {
        super.onCreate()
        Crash.install(this)
        Boot.onAppStart(this)
    }

    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder().build()
}

/** Détecte un plantage au démarrage précédent (l'appli n'a pas tenu 12 secondes). */
object Boot {
    var crashedLast = false
        private set

    private fun prefs(c: Context) = c.getSharedPreferences("boot", Context.MODE_PRIVATE)

    fun onAppStart(c: Context) {
        val p = prefs(c)
        crashedLast = p.getBoolean("starting", false)
        p.edit().putBoolean("starting", true).commit()
    }

    fun markOk(c: Context) {
        crashedLast = false
        prefs(c).edit().putBoolean("starting", false).apply()
    }
}
