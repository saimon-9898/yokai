package org.skepsun.kototoro.extensions.update

import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject

class RemoteRuleOverrideInterceptor @Inject constructor(
	private val rulePackManager: RemoteRulePackManager,
) : Interceptor {

	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val host = request.url.host
		val pack = runCatching { rulePackManager.getActivePack() }.getOrNull() ?: return chain.proceed(request)
		val mappedHost = pack.domainOverrides[host.lowercase()] ?: return chain.proceed(applyHeaders(chain, request, host, pack))
		val newUrl = request.url.newBuilder().host(mappedHost).build()
		val newRequest = request.newBuilder().url(newUrl).apply {
			val headers = pack.headerOverrides[mappedHost.lowercase()] ?: pack.headerOverrides[host.lowercase()].orEmpty()
			headers.forEach { (k, v) -> header(k, v) }
		}.build()
		return chain.proceed(newRequest)
	}

	private fun applyHeaders(chain: Interceptor.Chain, request: okhttp3.Request, host: String, pack: RemoteRulePack): okhttp3.Request {
		val headers = pack.headerOverrides[host.lowercase()].orEmpty()
		if (headers.isEmpty()) return request
		return request.newBuilder().apply {
			headers.forEach { (k, v) -> header(k, v) }
		}.build()
	}
}
