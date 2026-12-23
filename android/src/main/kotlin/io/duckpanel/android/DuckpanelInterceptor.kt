package io.duckpanel.android

import io.duckpanel.DuckpanelClient
import io.duckpanel.DuckpanelInternal
import okhttp3.Interceptor
import okhttp3.Response

/** Add as an application interceptor to include OkHttp calls in network summaries. */
public class DuckpanelInterceptor internal constructor(
    private val client: DuckpanelClient,
    private val clock: () -> Long,
) : Interceptor {
    public constructor(client: DuckpanelClient) : this(client, System::nanoTime)

    @OptIn(DuckpanelInternal::class)
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val start = runCatching { clock() }.getOrElse { return chain.proceed(request) }
        var response: Response? = null
        try {
            response = chain.proceed(request)
            return response
        } finally {
            runCatching {
                val ms = (clock() - start) / 1e6
                client.recordRequest(request.url.toString(), request.method, ms, response?.code)
            }
        }
    }
}
