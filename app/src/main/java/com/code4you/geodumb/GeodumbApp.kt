package com.code4you.geodumb

import android.app.Application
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
    }
}
