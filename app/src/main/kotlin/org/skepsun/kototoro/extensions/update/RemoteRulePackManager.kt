package org.skepsun.kototoro.extensions.update

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

data class RemoteRulePack(
	val version: Long,
	val generatedAt: String = "",
	val domainOverrides: Map<String, String> = emptyMap(),
	val headerOverrides: Map<String, Map<String, String>> = emptyMap(),
	val cloudflareHints: Map<String, Map<String, String>> = emptyMap(),
	val legadoRuleOverrides: JSONArray = JSONArray(),
	val tvboxRuleOverrides: JSONArray = JSONArray(),
	val rawJson: String = "{}",
)

@javax.inject.Singleton
class RemoteRulePackManager @javax.inject.Inject constructor(
	@dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
) {

	private val dir = File(context.filesDir, "extensions/rulepacks").apply { mkdirs() }
	private val activeFile = File(dir, "active.json")
	private val previousFile = File(dir, "previous.json")
	private val stagingFile = File(dir, "staging.json")

	@Volatile
	private var cached: RemoteRulePack? = null

	fun getActivePack(): RemoteRulePack? {
		cached?.let { return it }
		if (!activeFile.isFile) return null
		return runCatching { parseAndValidate(activeFile.readText()) }.onSuccess { cached = it }.getOrNull()
	}

	fun resolveDomain(host: String): String {
		val pack = getActivePack() ?: return host
		return pack.domainOverrides[host.lowercase()] ?: pack.domainOverrides[host] ?: host
	}

	fun headersFor(host: String): Map<String, String> {
		val pack = getActivePack() ?: return emptyMap()
		return pack.headerOverrides[host.lowercase()] ?: pack.headerOverrides[host] ?: emptyMap()
	}

	fun cloudflareHintFor(host: String): Map<String, String> {
		val pack = getActivePack() ?: return emptyMap()
		return pack.cloudflareHints[host.lowercase()] ?: pack.cloudflareHints[host] ?: emptyMap()
	}

	fun fetchAndApply(url: String, timeoutMs: Int = 15000): RemoteRulePack {
		val json = fetchText(url, timeoutMs)
		return applyJson(json)
	}

	fun applyJson(json: String): RemoteRulePack {
		val pack = parseAndValidate(json) // dry-run/validation before swap
		dir.mkdirs()
		stagingFile.writeText(pack.rawJson)
		ExtensionUpdateStorage.fsync(stagingFile)
		val previous = if (activeFile.isFile) activeFile.readText() else null
		if (previous != null) {
			previousFile.writeText(previous)
			ExtensionUpdateStorage.fsync(previousFile)
		}
		stagingFile.copyTo(activeFile, overwrite = true)
		ExtensionUpdateStorage.fsync(activeFile)
		stagingFile.delete()
		cached = pack
		return pack
	}

	fun rollback(): RemoteRulePack? {
		if (!previousFile.isFile) return null
		val previous = parseAndValidate(previousFile.readText())
		previousFile.copyTo(activeFile, overwrite = true)
		ExtensionUpdateStorage.fsync(activeFile)
		cached = previous
		return previous
	}

	companion object {
		fun parseAndValidate(json: String): RemoteRulePack {
			val obj = JSONObject(json)
			val version = obj.optLong("version", -1L)
			require(version >= 0L) { "Rule pack version missing or invalid" }
			val domainOverrides = parseStringMap(obj.optJSONObject("domainOverrides"))
			val headerOverrides = parseNestedStringMap(obj.optJSONObject("headerOverrides"))
			val cloudflareHints = parseNestedStringMap(obj.optJSONObject("cloudflareHints"))
			val legadoRules = obj.optJSONArray("legadoRuleOverrides") ?: JSONArray()
			val tvboxRules = obj.optJSONArray("tvboxRuleOverrides") ?: JSONArray()
			validateRuleArray("legadoRuleOverrides", legadoRules)
			validateRuleArray("tvboxRuleOverrides", tvboxRules)
			// canonicalize json
			val canonical = JSONObject().apply {
				put("version", version)
				put("generatedAt", obj.optString("generatedAt", ""))
				put("domainOverrides", JSONObject(domainOverrides))
				put("headerOverrides", nestedToJson(headerOverrides))
				put("cloudflareHints", nestedToJson(cloudflareHints))
				put("legadoRuleOverrides", legadoRules)
				put("tvboxRuleOverrides", tvboxRules)
			}.toString()
			return RemoteRulePack(
				version = version,
				generatedAt = obj.optString("generatedAt", ""),
				domainOverrides = domainOverrides,
				headerOverrides = headerOverrides,
				cloudflareHints = cloudflareHints,
				legadoRuleOverrides = legadoRules,
				tvboxRuleOverrides = tvboxRules,
				rawJson = canonical,
			)
		}

		private fun validateRuleArray(name: String, arr: JSONArray) {
			for (i in 0 until arr.length()) {
				val item = arr.opt(i)
				require(item is JSONObject || item is String) { "$name[$i] must be object or string" }
				if (item is JSONObject) {
					// dry-run parse validation: must be valid JSON object and not empty
					require(item.length() > 0) { "$name[$i] must not be empty" }
				}
				if (item is String) {
					// allow stringified rule; must parse
					val trimmed = item.trim()
					require(trimmed.startsWith("{") || trimmed.startsWith("[")) { "$name[$i] string must be JSON" }
					if (trimmed.startsWith("{")) JSONObject(trimmed) else JSONArray(trimmed)
				}
			}
		}

		private fun parseStringMap(obj: JSONObject?): Map<String, String> {
			if (obj == null) return emptyMap()
			return buildMap {
				val keys = obj.keys()
				while (keys.hasNext()) {
					val k = keys.next()
					val v = obj.get(k)
					require(v is String) { "domainOverrides[$k] must be string" }
					put(k.lowercase(), v)
				}
			}
		}

		private fun parseNestedStringMap(obj: JSONObject?): Map<String, Map<String, String>> {
			if (obj == null) return emptyMap()
			return buildMap {
				val keys = obj.keys()
				while (keys.hasNext()) {
					val k = keys.next()
					val child = obj.optJSONObject(k) ?: error("$k must be object")
					put(k.lowercase(), parseStringMap(child))
				}
			}
		}

		private fun nestedToJson(map: Map<String, Map<String, String>>): JSONObject = JSONObject().apply {
			map.forEach { (k, v) -> put(k, JSONObject(v)) }
		}

		private fun fetchText(url: String, timeoutMs: Int): String {
			val conn = (URL(url).openConnection() as HttpURLConnection).apply {
				connectTimeout = timeoutMs
				readTimeout = timeoutMs
				instanceFollowRedirects = true
				setRequestProperty("Accept", "application/json")
			}
			try {
				val code = conn.responseCode
				val stream = if (code in 200..299) conn.inputStream else conn.errorStream
				val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
				require(code in 200..299) { "HTTP $code" }
				return body
			} finally {
				conn.disconnect()
			}
		}
	}
}
