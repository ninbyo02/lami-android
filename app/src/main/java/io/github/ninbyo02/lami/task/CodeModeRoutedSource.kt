package io.github.ninbyo02.lami.task

import android.content.Context
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.laya.AutoRoutingPolicy
import io.github.ninbyo02.lami.laya.AutoRoutingSettings
import io.github.ninbyo02.lami.laya.LayaChatTrial
import io.github.ninbyo02.lami.laya.RoutingDestination
import io.github.ninbyo02.lami.laya.RoutingPurpose
import io.github.ninbyo02.lami.laya.allowsServer
import io.github.ninbyo02.lami.laya.routingServerIdentity
import io.github.ninbyo02.lami.ui.screens.home.NpuKotlinConversationProductRoute
import io.github.ninbyo02.lami.ui.screens.home.RemoteControlChatHttpModel
import io.github.ninbyo02.lami.ui.screens.home.RemoteControlChatModelLease
import io.github.ninbyo02.lami.ui.screens.home.explicitNpuSelected
import io.github.ninbyo02.lami.ui.screens.home.generateRemoteControlNpuPlan
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelEngine
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Local selection is not a grant to run a tool or send a development job. */
internal data class CodeModeProposalRoute(
    val request: String,
    val settings: AutoRoutingSettings,
    val destination: RoutingDestination,
    val localModelPath: String?,
    val serverIdentity: String?,
    val serverUrl: String?,
    val serverModel: String?,
) {
    val label: String get() = when (destination) {
        RoutingDestination.LOCAL -> "端末LLM（選択済みLiteRT NPU）"
        RoutingDestination.SERVER -> "サーバーLLM：$serverUrl / $serverModel"
        RoutingDestination.ASK_USER -> "利用可能な生成先がありません"
    }
}

/** Code generation data plane: one text-only inference, no tool loop, no repository or approval access. */
internal object CodeModeRoutedSource {
    internal fun generationPrompt(request: String): String = """
        Generate a single raw TypeScript plan for LAMI Code Mode, not an explanation.
        Only the following syntax is available: const integer (0..1024), + - *, plan([...]),
        repeat(count, operation), lami.runtimeStatus(), lami.confirmedNoop().
        Use export default plan([...]); output at most 3 steps and 4096 characters.
        confirmedNoop is a simulated approval-required operation, no external side effect.
        No imports, functions, arbitrary JavaScript, credentials, filesystem, network, or other tools.
        If the request is not expressible, return an empty plan for rejection. Do not claim execution.
        User request: $request
    """.trimIndent()

    private suspend fun selectedLocalPath(settings: SettingsPreferences): String? {
        val model = settings.localModelRoutingSettingsFlow.first()
        if (!model.explicitNpuSelected || model.selectedEngine == LocalModelEngine.GENIEX) return null
        return withContext(Dispatchers.IO) {
            model.npuModelPath?.takeIf { File(it).isFile && File(it).canRead() && File(it).length() > 0L }
        }
    }

    suspend fun prepare(context: Context, request: String, serverModel: String): CodeModeProposalRoute {
        check(BuildConfig.DEBUG)
        require(request.isNotBlank() && request.length <= 120)
        require(serverModel.length <= 120)
        val preferences = SettingsPreferences(context.applicationContext)
        val settings = preferences.autoRoutingSettingsFlow.first()
        check(settings.enabled) { "サーバー設定でLaya AUTOを有効にしてください。" }
        val local = selectedLocalPath(preferences)
        val url = RetrofitClient.currentBaseUrl()
        val profile = url.takeIf(String::isNotBlank)?.let { preferences.remoteProfileFor(it) }
        val identity = profile?.let { routingServerIdentity(it.provider, url) }
        val remoteReady = profile != null && serverModel.isNotBlank() &&
            RetrofitClient.approvedBaseUrl(url) != null && settings.allowsServer(identity, profile.codex.isActive(profile.provider))
        val classification = try { LayaChatTrial.classify(context, request) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        val destination = AutoRoutingPolicy.choose(RoutingPurpose.CODE_MODE, classification, local != null, remoteReady)
        return CodeModeProposalRoute(request, settings, destination, local, identity, url, serverModel.trim())
    }

    suspend fun generate(context: Context, route: CodeModeProposalRoute): String {
        check(BuildConfig.DEBUG)
        val preferences = SettingsPreferences(context.applicationContext)
        check(route.settings.enabled && route.settings == preferences.autoRoutingSettingsFlow.first()) {
            "AUTOの設定が変わりました。生成先を再確認してください。"
        }
        return CodeModeCoordinator.propose(route.request, CodeModeSourceGenerator { request ->
            val prompt = generationPrompt(request)
            withTimeoutOrNull(60_000L) {
                when (route.destination) {
                    RoutingDestination.LOCAL -> {
                        val path = requireNotNull(route.localModelPath)
                        check(selectedLocalPath(preferences) == path) { "端末モデルが変わりました。" }
                        RemoteControlChatModelLease.run {
                            check(route.settings == preferences.autoRoutingSettingsFlow.first())
                            check(selectedLocalPath(preferences) == path)
                            NpuKotlinConversationProductRoute.reset("code-mode-proposal-start")
                            try {
                                generateRemoteControlNpuPlan(context.applicationContext, path, prompt)
                            } finally {
                                withContext(NonCancellable) { NpuKotlinConversationProductRoute.reset("code-mode-proposal-finish") }
                            }
                        }
                    }
                    RoutingDestination.SERVER -> {
                        val url = requireNotNull(RetrofitClient.approvedBaseUrl(requireNotNull(route.serverUrl)))
                        val model = requireNotNull(route.serverModel).takeIf(String::isNotBlank) ?: error("モデルが未指定です。")
                        val profile = preferences.remoteProfileFor(url)
                        val identity = routingServerIdentity(profile.provider, url)
                        check(identity == route.serverIdentity && route.settings == preferences.autoRoutingSettingsFlow.first() &&
                            route.settings.allowsServer(identity, profile.codex.isActive(profile.provider))) {
                            "送信先または許可設定が変わりました。"
                        }
                        // Only the explicitly entered request and a fixed grammar are sent; never chat history.
                        RemoteControlChatHttpModel(
                            url, profile.provider, model,
                            client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
                                .readTimeout(45, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS)
                                .retryOnConnectionFailure(false).build(),
                            strata = profile.connection,
                        ).generate(prompt)
                    }
                    RoutingDestination.ASK_USER -> error("生成先を確認してください。")
                }
            } ?: error("コード提案がタイムアウトしました。")
        })
    }
}
