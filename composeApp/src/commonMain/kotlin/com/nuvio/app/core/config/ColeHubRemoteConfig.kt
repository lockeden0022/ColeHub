package com.nuvio.app.core.config

import co.touchlab.kermit.Logger
import com.nuvio.app.features.addons.httpRequestRaw
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object ColeHubConfig {
    const val API_BASE = "https://colehub-api.alistair-castanedahugh750.workers.dev"
}

@Serializable
data class ColeHubRemoteState(
    val tier: String = "free",
    val expires_at: String? = null,
    val sources: List<String> = emptyList(),
)

/** Wired by the addons feature so remote sources replace local addon storage. */
var managedSourcesApplier: ((List<String>) -> Unit)? = null

object ColeHubRemoteConfig {
    private val log = Logger.withTag("ColeHubRemoteConfig")
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val refreshMutex = Mutex()

    private const val keyInstallId = "install_id"
    private const val keyTier = "cached_tier"
    private const val keyExpiresAt = "cached_expires_at"
    private const val keySources = "cached_sources"

    private val jsonHeaders = mapOf("Content-Type" to "application/json")

    private val _state = MutableStateFlow(loadCachedState())
    val state: StateFlow<ColeHubRemoteState> = _state.asStateFlow()

    val isPremium: Boolean get() = _state.value.tier == "premium"

    @OptIn(ExperimentalUuidApi::class)
    fun installId(): String {
        ColeHubLocalStorage.get(keyInstallId)?.takeIf { it.isNotBlank() }?.let { return it }
        val id = Uuid.random().toString()
        ColeHubLocalStorage.put(keyInstallId, id)
        return id
    }

    /** Short ID shown to the user for donations/activation. */
    fun displayId(): String = installId().take(13).uppercase()

    private fun loadCachedState(): ColeHubRemoteState {
        val sources = ColeHubLocalStorage.get(keySources)
            .orEmpty()
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return ColeHubRemoteState(
            tier = ColeHubLocalStorage.get(keyTier) ?: "free",
            expires_at = ColeHubLocalStorage.get(keyExpiresAt)?.takeIf { it.isNotBlank() },
            sources = sources,
        )
    }

    private fun persist(state: ColeHubRemoteState) {
        ColeHubLocalStorage.put(keyTier, state.tier)
        ColeHubLocalStorage.put(keyExpiresAt, state.expires_at ?: "")
        ColeHubLocalStorage.put(keySources, state.sources.joinToString("\n"))
    }

    fun refreshInBackground() {
        scope.launch { refresh() }
    }

    suspend fun refresh(): Boolean = refreshMutex.withLock {
        val id = installId()
        runCatching {
            httpRequestRaw("POST", "${ColeHubConfig.API_BASE}/api/register", jsonHeaders, """{"install_id":"$id"}""")
        }
        val response = runCatching {
            httpRequestRaw("GET", "${ColeHubConfig.API_BASE}/api/config?install_id=$id", emptyMap(), "")
        }.getOrElse {
            log.w { "config fetch failed: ${it.message}" }
            return false
        }
        if (response.status !in 200..299) {
            log.w { "config fetch status ${response.status}" }
            return false
        }
        val remote = runCatching { json.decodeFromString<ColeHubRemoteState>(response.body) }
            .getOrElse {
                log.w { "config parse failed: ${it.message}" }
                return false
            }
        persist(remote)
        _state.value = remote
        if (remote.sources.isNotEmpty()) {
            managedSourcesApplier?.invoke(remote.sources)
        }
        return true
    }

    sealed class ActivateResult {
        data object Success : ActivateResult()
        data class Error(val message: String) : ActivateResult()
    }

    suspend fun activate(code: String): ActivateResult {
        val id = installId()
        val escapedCode = code.trim().replace("\\", "\\\\").replace("\"", "\\\"")
        val payload = """{"install_id":"$id","code":"$escapedCode"}"""
        val response = runCatching {
            httpRequestRaw("POST", "${ColeHubConfig.API_BASE}/api/activate", jsonHeaders, payload)
        }.getOrElse {
            return ActivateResult.Error("Không kết nối được máy chủ")
        }
        if (response.status in 200..299) {
            refresh()
            return ActivateResult.Success
        }
        val message = runCatching {
            json.decodeFromString<Map<String, String>>(response.body)["error"]
        }.getOrNull() ?: "Kích hoạt thất bại (lỗi ${response.status})"
        return ActivateResult.Error(message)
    }
}
