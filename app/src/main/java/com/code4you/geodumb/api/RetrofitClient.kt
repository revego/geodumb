package com.code4you.geodumb.api

import android.content.Context
import android.util.Log
import com.code4you.geodumb.SharedPreferencesHelper
import com.facebook.login.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import org.json.JSONArray
import org.json.JSONObject
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

object RetrofitClient {

    private const val TAG = "RetrofitClient"

    const val PRIMARY_URL = "https://api.citylog.cloud/"
    const val SECONDARY_URL = "https://api2.citylog.cloud/"
    private const val OFFURL_STATUS_URL =
        "https://offurl.code4you.cloud/api/v1/services/status/?compact=true"
    private const val OFFURL_TIMEOUT_SECONDS = 5L
    private const val CONNECT_TIMEOUT_SECONDS = 10L
    private const val MAX_CHECK_AGE_MS = 5 * 60 * 1000L

    /** Server corrente + "generation": incrementata a ogni cambio, serve a evitare failover multipli. */
    private class ServerState(val url: HttpUrl, val generation: Int)

    @Volatile
    private var server = ServerState(PRIMARY_URL.toHttpUrl(), 0)

    private val failoverLock = Any()
    private var lastFailoverAttempt = 0L          // protetto da failoverLock
    private const val FAILOVER_COOLDOWN_MS = 10_000L

    @Volatile
    private var unavailableNotified = false

    /** Lanciata quando nessun server è utilizzabile. È una IOException: i catch esistenti la gestiscono. */
    class ServiceUnavailableException(cause: Throwable?) :
        IOException("Servizio temporaneamente non disponibile", cause)

    private val _serviceUnavailable = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Emesso UNA volta per episodio di indisponibilità (si riarma al primo successo o al cambio server). */
    val serviceUnavailable: SharedFlow<Unit> = _serviceUnavailable.asSharedFlow()

    @Volatile
    private var retrofit: Retrofit? = null
    private var sharedPreferencesHelper: SharedPreferencesHelper? = null

    private val initMutex = Mutex()
    private val ready = CompletableDeferred<Unit>()

    /**
     * Unico punto di inizializzazione (idempotente e thread-safe).
     * Interroga OffUrl, sceglie il server API e costruisce Retrofit.
     * Le chiamate successive (o concorrenti) non rifanno nulla.
     */
    suspend fun initializeAsync(context: Context) {
        if (ready.isCompleted) return
        initMutex.withLock {
            if (ready.isCompleted) return
            sharedPreferencesHelper = SharedPreferencesHelper(context.applicationContext)
            val selected = withContext(Dispatchers.IO) { selectBaseUrl() }
            server = ServerState(selected.toHttpUrl(), 0)
            retrofit = buildRetrofit()
            Log.d(TAG, "RetrofitClient initialized for URL: $selected")
            ready.complete(Unit)
        }
    }

    /** Sospende finché initializeAsync non è completata. Da chiamare prima di ogni uso delle API. */
    suspend fun awaitInitialized() {
        ready.await()
    }

    fun isInitialized(): Boolean = ready.isCompleted

    /**
     * Verifica reale della raggiungibilità. Usa lo STESSO meccanismo di failover delle API:
     * la richiesta passa dal [failoverInterceptor], che se il server corrente non risponde
     * interroga OffUrl, passa all'altro server e ripete la GET. Nessuna logica parallela.
     * Client senza auth/error interceptor: un 401 non tocca la sessione.
     * Qualsiasi risposta HTTP < 500 = raggiungibile; errori di rete, timeout e 5xx no.
     */
    suspend fun isServerReachable(timeoutMs: Long = 3000L): Boolean = withContext(Dispatchers.IO) {
        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(silentFailoverInterceptor)
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
            val request = Request.Builder().url(PRIMARY_URL).get().build()
            client.newCall(request).execute().use { it.code < 500 }
        } catch (e: Exception) {
            Log.w(TAG, "Server non raggiungibile: ${e.message}")
            false
        }
    }

    /**
     * Client OkHttp con solo il failover (nessun header/token), per componenti con un proprio Retrofit.
     * Usare PRIMARY_URL come baseUrl: l'host reale è riscritto dall'interceptor.
     */
    fun createFailoverClient(): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(failoverInterceptor)
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    // ───────────── Failover ─────────────

    // Interceptor di produzione (notifica globale) e variante per il precheck (il chiamante mostra già il suo messaggio)
    private val failoverInterceptor = newFailoverInterceptor(notify = true)
    private val silentFailoverInterceptor = newFailoverInterceptor(notify = false)

    private fun newFailoverInterceptor(notify: Boolean) = Interceptor { chain ->
        val original = chain.request()
        val attempt = server
        try {
            val response = chain.proceed(original.withServer(attempt.url))
            unavailableNotified = false
            response
        } catch (e: IOException) {
            val switched = failover(attempt.generation, e, notify)
            if (!switched) {
                throw if (notify && unavailableNotified) ServiceUnavailableException(e) else e
            }
            if (!isSafeToRetry(original, e)) throw e
            // Un solo retry sul nuovo server: se fallisce l'errore risale, nessun ciclo
            chain.proceed(original.withServer(server.url))
        }
    }

    /** Riscrive solo scheme/host/port: path, query, header e body restano identici; TLS valida il nuovo host. */
    private fun Request.withServer(base: HttpUrl): Request {
        if (url.host == base.host && url.scheme == base.scheme && url.port == base.port) return this
        val newUrl = url.newBuilder().scheme(base.scheme).host(base.host).port(base.port).build()
        return newBuilder().url(newUrl).build()
    }

    /** GET/HEAD: sempre ripetibili. Altri metodi: solo se è certo che la richiesta non sia stata inviata. */
    private fun isSafeToRetry(request: Request, e: IOException): Boolean =
        request.method == "GET" || request.method == "HEAD" || isPreSendFailure(e)

    /**
     * OkHttp (retryOnConnectionFailure) può aver già ritentato internamente: i fallimenti precedenti
     * arrivano come `suppressed`. Se uno qualsiasi non è un errore di sola connessione, la richiesta
     * potrebbe essere stata inviata → niente certezza → niente retry.
     */
    private fun isPreSendFailure(e: IOException): Boolean =
        isConnectPhaseError(e) &&
            e.suppressed.all { it is IOException && isConnectPhaseError(it) }

    private fun isConnectPhaseError(e: Throwable): Boolean =
        e is ConnectException ||
            e is UnknownHostException ||
            e is NoRouteToHostException ||
            e is SSLHandshakeException ||
            (e is SocketTimeoutException && e.message?.contains("connect", ignoreCase = true) == true)

    /**
     * Failover single-flight. Restituisce true se esiste (o è già stato impostato da un'altra richiesta)
     * un server diverso su cui riprovare, false altrimenti.
     */
    private fun failover(failedGeneration: Int, error: IOException, notify: Boolean): Boolean = synchronized(failoverLock) {
        if (server.generation != failedGeneration) return true      // già cambiato da un'altra richiesta
        val now = System.currentTimeMillis()
        if (now - lastFailoverAttempt < FAILOVER_COOLDOWN_MS) return false  // niente raffiche / ping-pong
        lastFailoverAttempt = now

        val failedUrl = server.url.toString()
        val other = if (failedUrl == PRIMARY_URL) SECONDARY_URL else PRIMARY_URL
        val services = fetchServices()

        val target: String? = when {
            // OffUrl non risponde: unico fallback ammesso è il primario
            services == null -> if (other == PRIMARY_URL) PRIMARY_URL else null
            isOnlineAndFresh(services, other, now) -> other
            else -> null
        }

        if (target != null) {
            Log.w(TAG, "Failover: $failedUrl → $target")
            server = ServerState(target.toHttpUrl(), failedGeneration + 1)
            unavailableNotified = false
            return true
        }

        // Nessun target: notifica solo se anche il corrente è OFF per OffUrl, oppure se l'errore è di
        // connessione (il server non accetta connessioni). Un singolo timeout in lettura non basta.
        val currentOff = services != null && !isOnlineAndFresh(services, failedUrl, now)
        if (notify && (currentOff || isPreSendFailure(error)) && !unavailableNotified) {
            unavailableNotified = true
            _serviceUnavailable.tryEmit(Unit)
            Log.w(TAG, "Nessun server API disponibile")
        }
        false
    }

    /** Stato dei servizi da OffUrl, null se non raggiungibile o risposta non valida. */
    private fun fetchServices(): JSONArray? {
        return try {
            val client = OkHttpClient.Builder()
                .connectTimeout(OFFURL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(OFFURL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(OFFURL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder().url(OFFURL_STATUS_URL).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "OffUrl HTTP ${response.code}")
                    null
                } else {
                    JSONArray(response.body?.string().orEmpty())
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "OffUrl non raggiungibile (${e.message})")
            null
        }
    }

    private fun selectBaseUrl(): String {
        val services = fetchServices() ?: return PRIMARY_URL.also { Log.w(TAG, "→ fallback primario") }
        val now = System.currentTimeMillis()
        return when {
            isOnlineAndFresh(services, PRIMARY_URL, now) -> PRIMARY_URL
            isOnlineAndFresh(services, SECONDARY_URL, now) -> {
                Log.w(TAG, "Primario offline → uso il secondario")
                SECONDARY_URL
            }
            else -> {
                Log.w(TAG, "Nessun server online/recente → fallback primario")
                PRIMARY_URL
            }
        }
    }

    private fun isOnlineAndFresh(services: JSONArray, serverUrl: String, now: Long): Boolean {
        val host = serverUrl.removePrefix("https://").trimEnd('/')
        for (i in 0 until services.length()) {
            val item = services.optJSONObject(i) ?: continue
            val matches = item.optString("name") == host ||
                item.optString("url").trimEnd('/') == serverUrl.trimEnd('/')
            if (!matches) continue
            if (!item.optBoolean("status", false)) return false
            val lastCheck = parseUtcMillis(item.optString("last_check")) ?: return false
            return now - lastCheck <= MAX_CHECK_AGE_MS
        }
        return false
    }

    // Formato atteso: 2026-12-08T13:26:01.575783Z (UTC). java.time non è disponibile con minSdk 24.
    private fun parseUtcMillis(value: String): Long? {
        if (value.length < 19) return null
        return try {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            fmt.parse(value.substring(0, 19))?.time
        } catch (e: Exception) {
            null
        }
    }

    private fun getRetrofitInstance(): Retrofit =
        retrofit ?: throw IllegalStateException(
            "RetrofitClient non inizializzato: attendere RetrofitClient.awaitInitialized()"
        )

    private fun buildRetrofit(): Retrofit {
        val loggingInterceptor = HttpLoggingInterceptor().apply {
            level = if (Log.isLoggable(TAG, Log.DEBUG)) {
                HttpLoggingInterceptor.Level.BODY
            } else {
                HttpLoggingInterceptor.Level.NONE
            }
        }

        val authInterceptor = Interceptor { chain ->
            val originalRequest = chain.request()

            Log.d(TAG, "🔄 Request to: ${originalRequest.url}")

            val requestBuilder = originalRequest.newBuilder()
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "application/json")

            val token = sharedPreferencesHelper?.getAuthToken()
            if (!token.isNullOrEmpty()) {
                requestBuilder.addHeader("Authorization", "Bearer $token")
                Log.d(TAG, "✅ JWT Token added to request header (first 20): ${token.take(20)}...")
            } else {
                Log.w(TAG, "⚠️ No JWT token available for request")
            }

            val newRequest = requestBuilder.build()
            chain.proceed(newRequest)
        }

        val errorInterceptor = Interceptor { chain ->
            val request = chain.request()
            val response: Response

            try {
                response = chain.proceed(request)

                when (response.code) {
                    401 -> {
                        Log.w(TAG, "🔐 401 Unauthorized - Token expired or invalid")
                        handleUnauthorizedError()
                    }
                    403 -> {
                        Log.w(TAG, "⛔ 403 Forbidden - Insufficient permissions")
                    }
                    500 -> {
                        Log.e(TAG, "💥 500 Internal Server Error")
                    }
                }

                return@Interceptor response

            } catch (e: Exception) {
                Log.e(TAG, "🌐 Network error: ${e.message}")
                throw e
            }
        }

        val urlLogger = Interceptor { chain ->
            val request = chain.request()
            Log.e("RETROFIT_DEBUG", "URL FINALE INVIATA: ${request.url}")
            Log.e("RETROFIT_DEBUG", "Host: ${request.url.host}")
            Log.e("RETROFIT_DEBUG", "Scheme: ${request.url.scheme}")
            chain.proceed(request)
        }

        val okHttpClient = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    Log.d("DNS_FORCE", "Forzo lookup DNS per $hostname")
                    return Dns.SYSTEM.lookup(hostname)  // usa sempre il DNS del sistema
                }
            })
            .addInterceptor(failoverInterceptor)  // PRIMO: riscrive l'host e gestisce il failover
            .addInterceptor(urlLogger)
            .addInterceptor(loggingInterceptor)
            .addInterceptor(authInterceptor) //gestisce l'aggiunta del token JWT
            .addInterceptor(errorInterceptor)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)  // ← aggiungi anche questo
            .build()

        return Retrofit.Builder()
            .baseUrl(PRIMARY_URL)  // host reale riscritto da failoverInterceptor
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    private fun handleUnauthorizedError() {
        Log.w(TAG, "🔐 Token expired or invalid - forcing logout")
        sharedPreferencesHelper?.clearUserData()
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun isJwtExpired(jwtToken: String): Boolean {
        return try {
            val parts = jwtToken.split(".")
            if (parts.size < 2) return true

            // Usa Base64.UrlSafe.decode() che supporta direttamente Base64Url
            val payloadBytes = Base64.UrlSafe.decode(parts[1])
            val payload = payloadBytes.decodeToString()
            val json = JSONObject(payload)
            val exp = json.optLong("exp", 0)

            if (exp == 0L) {
                Log.d(TAG, "JWT non ha campo exp")
                return false
            }

            val expiryTime = exp * 1000
            val currentTime = System.currentTimeMillis()
            val isExpired = expiryTime < currentTime

            Log.d(TAG, "JWT exp: $expiryTime, current: $currentTime, expired: $isExpired")
            isExpired
        } catch (e: Exception) {
            Log.e(TAG, "Errore decodifica JWT", e)
            true
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun isJWTValid(): Boolean {
        val token = sharedPreferencesHelper?.getAuthToken() ?: return false

        if (token.startsWith("fake_jwt")) {
            Log.w(TAG, "Fake JWT detected - consider invalid in production")
            return BuildConfig.DEBUG  // Solo in debug accetta fake
        }

        if (token.length < 20 || token.count { it == '.' } != 2) {
            Log.w(TAG, "Invalid JWT format")
            return false
        }

        try {
            val payload = token.split(".")[1]
            val decoded = Base64.UrlSafe.decode(payload).decodeToString()
            val json = JSONObject(decoded)
            val exp = json.optLong("exp", 0L)
            if (exp == 0L) return true  // No exp = assumi valido
            return (exp * 1000) > System.currentTimeMillis()
        } catch (e: Exception) {
            Log.e(TAG, "JWT decode failed", e)
            return false
        }
    }

    fun isJWTValid_(): Boolean {
        val token = sharedPreferencesHelper?.getAuthToken()
        return when {
            token == null -> {
                Log.d(TAG, "❌ No token found")
                false
            }
            token.startsWith("fake_jwt") -> {
                Log.d(TAG, "⚠️ Fake JWT token detected")
                true
            }
            token.length < 20 -> {
                Log.d(TAG, "⚠️ Token too short to be valid JWT")
                false
            }
            else -> {
                Log.d(TAG, "✅ Valid JWT format detected")
                true
            }
        }
    }

    val apiService: ApiService
        get() {
            return getRetrofitInstance().create(ApiService::class.java)
        }

    fun <T> createService(serviceClass: Class<T>): T {
        return getRetrofitInstance().create(serviceClass)
    }

    fun updateAuthToken(newToken: String) {
        sharedPreferencesHelper?.saveAuthToken(newToken)
        Log.d(TAG, "Auth token updated (first 20): ${newToken.take(20)}...")
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun isAuthenticated__(): Boolean {
        val token = sharedPreferencesHelper?.getAuthToken() ?: return false

        // Log di debug (puoi rimuoverlo in produzione o metterlo condizionale)
        Log.d(TAG, "=== IS AUTHENTICATED CHECK ===")
        Log.d(TAG, "Token recuperato da SharedPreferences: $token")
        Log.d(TAG, "Token preview: ${token.take(20)}...")

        Log.d(TAG, "Token è null? ${token == null}")
        Log.d(TAG, "Token è vuoto? ${token.isNullOrEmpty()}")
        Log.d(TAG, "Token lunghezza: ${token?.length}")
        Log.d(TAG, "Token primi 30: ${token?.take(30)}")
        Log.d(TAG, "Token contiene 'temp': ${token?.contains("temp")}")
        Log.d(TAG, "Token contiene 'fake': ${token?.contains("fake")}")

        // Rifiuta fake token in produzione (opzionale: solo debug)
        if (token.startsWith("fake_jwt")) {
            Log.w(TAG, "Fake JWT detected → considerato non autentico")
            return BuildConfig.DEBUG  // true solo in debug, false in release
        }

        // Controllo base formato JWT
          if (token.length < 20 || token.count { it == '.' } != 2) {
            Log.w(TAG, "Formato JWT non valido")
            return false
        }

        // Controllo scadenza (decodifica payload senza verificare signature)
        try {
            val parts = token.split(".")
            val payloadJson = Base64.UrlSafe.decode(parts[1]).decodeToString()
            val json = JSONObject(payloadJson)

            val exp = json.optLong("exp", 0L)
            if (exp == 0L) {
                Log.d(TAG, "JWT senza campo 'exp' → assumiamo valido")
                return true
            }

            val expiryTime = exp * 1000
            val isExpired = expiryTime < System.currentTimeMillis()
            val now = System.currentTimeMillis()

            Log.d(TAG, "JWT exp: $expiryTime ms | now: ${System.currentTimeMillis()} | expired: $isExpired")
            // ============ LOG DETTAGLIATO ============
            Log.d(TAG, "========== DETTAGLIO SCADENZA ==========")
            Log.d(TAG, "exp (raw): $exp")
            Log.d(TAG, "expiryTime (ms): $expiryTime")
            Log.d(TAG, "now (ms): $now")
            Log.d(TAG, "isExpired: $isExpired")

            // Converti in date leggibili usando java.text.SimpleDateFormat
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
            val expiryDate = java.util.Date(expiryTime)
            val nowDate = java.util.Date(now)

            Log.d(TAG, "Scadenza: ${sdf.format(expiryDate)}")
            Log.d(TAG, "Ora: ${sdf.format(nowDate)}")

            val diffGiorni = (now - expiryTime) / (1000 * 60 * 60 * 24)
            val diffOre = (now - expiryTime) / (1000 * 60 * 60)
            Log.d(TAG, "Differenza: $diffOre ore ($diffGiorni giorni)")
            // ========================================

            Log.d(TAG, "JWT exp: $expiryTime ms | now: ${System.currentTimeMillis()} | expired: $isExpired")

            return !isExpired
        } catch (e: Exception) {
            Log.e(TAG, "Errore durante validazione JWT: ${e.message}", e)
            return false
        }
    }

    fun isAuthenticated(): Boolean  {
        val hasValidToken = sharedPreferencesHelper?.isTokenValid() ?: false
        val isRealJWT = isJWTValid()

        Log.d(TAG, "=== IS AUTHENTICATED DEBUG ===")
        Log.d(TAG, "hasValidToken: $hasValidToken")
        Log.d(TAG, "isRealJWT: $isRealJWT")
        Log.d(TAG, "Token: ${sharedPreferencesHelper?.getAuthToken()?.take(20)}...")
        Log.d(TAG, "Auth check - Has token: $hasValidToken, Is real JWT: $isRealJWT")

        return hasValidToken
        //return hasValidToken && isRealJWT
    }

    fun logout() {
        sharedPreferencesHelper?.clearUserData()
        Log.d(TAG, "User logged out - all credentials cleared")
    }

    fun getCurrentToken(): String? {
        return sharedPreferencesHelper?.getAuthToken()
    }

    fun getCurrentUserData(): SharedPreferencesHelper.UserData? {
        return sharedPreferencesHelper?.getUserData()
    }

    fun getBaseUrl(): String {
        return server.url.toString()
    }
}