@file:JvmName("NetworkKt")

package eu.kanade.tachiyomi.network

import app.renkan.source.FetchPort
import app.renkan.source.connectTo
import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource

/**
 * Gives sources a client to configure. Their process has no network, so Renkan makes the requests
 * that leave the client, or refuses them.
 */
class NetworkHelper internal constructor(port: FetchPort) {

    // Extensions look for these three by name before they use the client.
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTo(port)
        .addInterceptor(CallBodyInterceptor())
        .addInterceptor(UncaughtExceptionInterceptor())
        .addInterceptor(UserAgentInterceptor())
        .addInterceptor(CloudflareInterceptor())
        .build()
}

/** The final body of a response with the [call] it came from, which can be cancelled while the body is read. */
internal class CallBody(val call: Call, private val body: ResponseBody) : ResponseBody() {
    override fun contentType(): MediaType? = body.contentType()
    override fun contentLength(): Long = body.contentLength()
    override fun source(): BufferedSource = body.source()
}

/** Comes first, so it sees a response after every interceptor an extension adds. */
private class CallBodyInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request()).let { it.newBuilder().body(CallBody(chain.call(), it.body)).build() }
}

/** Makes what an extension's interceptor throws fail its request instead of the process. */
private class UncaughtExceptionInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = try {
        chain.proceed(chain.request())
    } catch (failure: IOException) {
        throw failure
    } catch (failure: Exception) {
        throw IOException(failure)
    }
}

private class UserAgentInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        return chain.proceed(if (request.header("User-Agent").isNullOrEmpty()) request.newBuilder().header("User-Agent", "Renkan").build() else request)
    }
}

/** Solves nothing. A server that asks to verify a person answers with its refusal, which the source then reports. */
private class CloudflareInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request())
}

class HttpException(val code: Int) : IllegalStateException("HTTP error $code")

/** Returns once the response starts. Cancelling ends the call, and a response that arrives after that is closed. */
suspend fun Call.await(): Response = suspendCancellableCoroutine { caller ->
    caller.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = caller.resumeWithException(e)
        override fun onResponse(call: Call, response: Response) = caller.resume(response) { _, unwanted, _ -> unwanted.close() }
    })
}
