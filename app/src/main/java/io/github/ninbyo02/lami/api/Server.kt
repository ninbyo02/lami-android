package io.github.ninbyo02.lami.api

import io.github.ninbyo02.lami.db.repository.BaseUrlProvider
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.db.repository.selectedServerBaseUrl
import io.github.ninbyo02.lami.util.normalizeServerBaseUrl
import io.github.ninbyo02.lami.util.validateUrlFormat
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

internal const val SERVER_SELECTION_REQUIRED_MESSAGE = "サーバー設定で送信先を選択してください"

data class BaseUrlInitializationState(
    val baseUrl: String,
    val errorMessage: String? = null,
)

object RetrofitClient {
    private data class Connection(val state: BaseUrlInitializationState, val retrofit: Retrofit?)

    @Volatile
    private var connection: Connection? = null
    private val retrofitMutex = Mutex()

    private val client = OkHttpClient.Builder()
        .connectTimeout(120, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    suspend fun initialize(
        baseUrlProvider: BaseUrlProvider,
        modelPreferenceRepository: ModelPreferenceRepository? = null,
    ): BaseUrlInitializationState = retrofitMutex.withLock {
        val entries = try {
            baseUrlProvider.getAll()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val baseUrl = entries.orEmpty().selectedServerBaseUrl().orEmpty()
        val state = BaseUrlInitializationState(
            baseUrl = baseUrl,
            errorMessage = when {
                entries == null -> "サーバー設定を読み込めませんでした"
                entries.isNotEmpty() && baseUrl.isBlank() -> SERVER_SELECTION_REQUIRED_MESSAGE
                else -> null
            },
        )
        val retrofit = baseUrl.takeIf(String::isNotEmpty)?.let { endpoint ->
            connection?.retrofit?.takeIf { it.baseUrl().toString() == endpoint }
                ?: buildRetrofit(endpoint, client)
        }
        connection = Connection(state, retrofit)
        if (entries != null) {
            modelPreferenceRepository?.pruneMissingBaseUrls(entries.map { it.url.trimEnd('/') })
        }
        state
    }

    suspend fun refreshBaseUrl(
        baseUrlProvider: BaseUrlProvider,
        modelPreferenceRepository: ModelPreferenceRepository? = null,
    ): BaseUrlInitializationState = initialize(baseUrlProvider, modelPreferenceRepository)

    fun currentBaseUrl(): String = connection?.state?.baseUrl.orEmpty()

    fun getLastInitializationState(): BaseUrlInitializationState? = connection?.state

    /** Verify that the caller's send action still names the approved destination. */
    internal fun approvedBaseUrl(expectedBaseUrl: String): String? {
        val approved = currentBaseUrl()
        return approved.takeIf { it.isNotEmpty() && it == normalizeServerBaseUrl(expectedBaseUrl) }
    }

    val instance: OllamaApiService
        get() = connection?.retrofit?.create(OllamaApiService::class.java)
            ?: error(SERVER_SELECTION_REQUIRED_MESSAGE)

    internal fun streamingChatForEndpoint(
        url: String,
        apiKey: String,
        readTimeoutMs: Long = client.readTimeoutMillis.toLong(),
    ): (OllamaRequest) -> Call {
        val retrofit = retrofitForEndpoint(url, apiKey, readTimeoutMs)
        val api = retrofit.create(OllamaApiService::class.java)
        return { request ->
            // Retrofit buffers unsuccessful bodies before returning them, even with @Streaming.
            // Keep its request encoding and call factory, and read the body through OkHttp.
            retrofit.callFactory().newCall(api.generateTextStream(request).request())
        }
    }

    private fun retrofitForEndpoint(url: String, apiKey: String, readTimeoutMs: Long): Retrofit {
        val endpoint = requireNotNull(normalizeServerBaseUrl(url, authenticated = apiKey.isNotBlank())) {
            validateUrlFormat(url, authenticated = apiKey.isNotBlank()).errorMessage ?: SERVER_SELECTION_REQUIRED_MESSAGE
        }
        val cached = connection?.retrofit
        val defaultTimeout = readTimeoutMs == client.readTimeoutMillis.toLong()
        if (cached?.baseUrl()?.toString() == endpoint && apiKey.isBlank() && defaultTimeout) {
            return cached
        }
        val endpointClient = if (apiKey.isBlank() && defaultTimeout) client else client.newBuilder()
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .apply {
                if (apiKey.isNotBlank()) addInterceptor { chain ->
                    chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer $apiKey").build())
                }
            }.build()
        return buildRetrofit(endpoint, endpointClient)
    }

    private fun buildRetrofit(baseUrl: String, client: OkHttpClient): Retrofit = Retrofit.Builder()
        .baseUrl(baseUrl)
        .callFactory(ServerHttpClient(client))
        .addConverterFactory(GsonConverterFactory.create())
        .build()
}
