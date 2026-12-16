@file:JvmName("NetworkKt")

package eu.kanade.tachiyomi.network

import java.io.IOException
import okhttp3.OkHttpClient

/** Gives sources a client to configure. Every request it is asked to make fails, because their process has no network. */
class NetworkHelper internal constructor() {
    val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { throw IOException("Renkan does not connect extensions to the network.") }.build()
}

class HttpException(val code: Int) : IllegalStateException("HTTP error $code")
