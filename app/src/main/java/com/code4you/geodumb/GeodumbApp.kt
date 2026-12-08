package com.code4you.geodumb

import android.app.Application
import android.widget.Toast
import com.code4you.geodumb.api.RetrofitClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class GeodumbApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        // Unica inizializzazione di Retrofit (selezione server via OffUrl) all'avvio del processo
        appScope.launch { RetrofitClient.initializeAsync(this@GeodumbApp) }

        // Messaggio unico (emesso una volta per episodio) quando entrambi i server API sono indisponibili.
        // Non tocca token né sessione.
        appScope.launch(Dispatchers.Main) {
            RetrofitClient.serviceUnavailable.collect {
                Toast.makeText(
                    this@GeodumbApp,
                    "Servizio temporaneamente non disponibile",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}
