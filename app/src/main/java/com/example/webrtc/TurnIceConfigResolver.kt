package com.example.webrtc

import com.example.model.IceServerEntry
import com.example.model.StreamSettings
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection

data class ResolvedIceConfig(
    val entries: List<IceServerEntry>,
    val turnCount: Int,
    val warningMessage: String? = null
)

/**
 * Resolves STUN + dynamic Metered.ca API / manual TURN ICE servers and serializes them
 * into both native Android PeerConnection.IceServer objects and browser RTCIceServer JSON
 * so the Tesla browser receives the exact same TURN credentials automatically.
 */
object TurnIceConfigResolver {

    val DEFAULT_STUN_ENTRIES: List<IceServerEntry> = listOf(
        IceServerEntry(urls = listOf("stun:stun.l.google.com:19302")),
        IceServerEntry(urls = listOf("stun:stun1.l.google.com:19302")),
        IceServerEntry(urls = listOf("stun:stun.cloudflare.com:3478"))
    )

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    suspend fun resolve(settings: StreamSettings): ResolvedIceConfig = withContext(Dispatchers.IO) {
        val result = mutableListOf<IceServerEntry>()
        result.addAll(DEFAULT_STUN_ENTRIES)
        var warning: String? = null

        val apiUrl = settings.meteredApiUrl.trim()
        if (apiUrl.isNotBlank()) {
            val fetched = fetchMeteredTurnServers(apiUrl)
            if (fetched.isSuccess) {
                result.addAll(fetched.getOrDefault(emptyList()))
            } else {
                warning = fetched.exceptionOrNull()?.localizedMessage
                    ?: "Não foi possível obter credenciais TURN da URL Metered."
            }
        }

        val manualUrls = settings.manualTurnUrl
            .split(',', '\n', ';')
            .map { it.trim() }
            .filter { it.isNotBlank() }

        if (manualUrls.isNotEmpty()) {
            result.add(
                IceServerEntry(
                    urls = manualUrls,
                    username = settings.manualTurnUsername.trim(),
                    credential = settings.manualTurnPassword.trim()
                )
            )
        }

        val deduplicated = deduplicateEntries(result)
        val turnCount = deduplicated.count { it.isTurn }

        ResolvedIceConfig(
            entries = deduplicated,
            turnCount = turnCount,
            warningMessage = warning
        )
    }

    private fun fetchMeteredTurnServers(rawUrl: String): Result<List<IceServerEntry>> {
        if (!rawUrl.startsWith("https://", ignoreCase = true) &&
            !rawUrl.startsWith("http://", ignoreCase = true)
        ) {
            return Result.failure(
                IllegalArgumentException("A URL Metered deve começar por https:// (ex: https://app.metered.live/api/v1/turn/credentials?apiKey=...).")
            )
        }

        return try {
            val request = Request.Builder()
                .url(rawUrl)
                .get()
                .header("Accept", "application/json")
                .build()

            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty().trim()
                if (!response.isSuccessful) {
                    return Result.failure(
                        IllegalStateException("Erro HTTP ${response.code} ao consultar API TURN.")
                    )
                }
                if (body.isBlank()) {
                    return Result.failure(IllegalStateException("Resposta vazia da API TURN."))
                }

                val parsed = parseIceServerJsonArray(body)
                if (parsed.isEmpty()) {
                    Result.failure(IllegalStateException("API TURN não devolveu servidores ICE válidos."))
                } else {
                    Result.success(parsed)
                }
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    internal fun parseIceServerJsonArray(rawJson: String): List<IceServerEntry> {
        val entries = mutableListOf<IceServerEntry>()
        val array = when {
            rawJson.startsWith("[") -> JSONArray(rawJson)
            rawJson.startsWith("{") -> {
                val obj = JSONObject(rawJson)
                obj.optJSONArray("iceServers") ?: JSONArray().put(obj)
            }
            else -> return emptyList()
        }

        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val urlsList = mutableListOf<String>()

            val urlsField = item.opt("urls") ?: item.opt("url")
            when (urlsField) {
                is String -> if (urlsField.isNotBlank()) urlsList.add(urlsField.trim())
                is JSONArray -> {
                    for (j in 0 until urlsField.length()) {
                        val u = urlsField.optString(j).trim()
                        if (u.isNotBlank()) urlsList.add(u)
                    }
                }
            }

            if (urlsList.isEmpty()) continue
            val username = item.optString("username", "").trim()
            val credential = item.optString("credential", item.optString("password", "")).trim()
            entries.add(IceServerEntry(urls = urlsList, username = username, credential = credential))
        }
        return entries
    }

    private fun deduplicateEntries(entries: List<IceServerEntry>): List<IceServerEntry> {
        val seen = LinkedHashSet<String>()
        val output = mutableListOf<IceServerEntry>()
        for (entry in entries) {
            val key = "${entry.urls.joinToString("|")}|${entry.username}|${entry.credential}"
            if (seen.add(key)) {
                output.add(entry)
            }
        }
        return output
    }

    fun toWebRtcIceServers(entries: List<IceServerEntry>): List<PeerConnection.IceServer> {
        return entries.mapNotNull { entry ->
            if (entry.urls.isEmpty()) return@mapNotNull null
            val builder = PeerConnection.IceServer.builder(entry.urls)
            if (entry.username.isNotBlank()) {
                builder.setUsername(entry.username)
            }
            if (entry.credential.isNotBlank()) {
                builder.setPassword(entry.credential)
            }
            builder.createIceServer()
        }
    }

    fun toBrowserJsonArray(entries: List<IceServerEntry>): JSONArray {
        val jsonArray = JSONArray()
        for (entry in entries) {
            if (entry.urls.isEmpty()) continue
            val obj = JSONObject()
            if (entry.urls.size == 1) {
                obj.put("urls", entry.urls.first())
            } else {
                obj.put("urls", JSONArray(entry.urls))
            }
            if (entry.username.isNotBlank()) {
                obj.put("username", entry.username)
            }
            if (entry.credential.isNotBlank()) {
                obj.put("credential", entry.credential)
            }
            jsonArray.put(obj)
        }
        return jsonArray
    }
}
