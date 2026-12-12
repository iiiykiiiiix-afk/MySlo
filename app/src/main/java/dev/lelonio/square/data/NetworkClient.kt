package dev.lelonio.square.data

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared base [OkHttpClient] for the entire process.
 *
 * OkHttp recommends a single client instance — or derived clients created via
 * `newBuilder()` — so every caller shares one `Dispatcher` thread pool, one
 * `ConnectionPool`, and warm TLS/HTTP2 sessions instead of spinning up a fresh
 * pool per feature.
 */
object NetworkClient {

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(10, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
