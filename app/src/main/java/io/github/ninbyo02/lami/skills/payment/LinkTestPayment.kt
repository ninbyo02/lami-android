package io.github.ninbyo02.lami.skills.payment

import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.IOException
import io.github.ninbyo02.lami.api.bearerToken
import io.github.ninbyo02.lami.api.serverHttpClient
import io.github.ninbyo02.lami.codex.CODEX_CONVERSATION_HEADER
import io.github.ninbyo02.lami.codex.CODEX_LEGACY_CHAT_KEY_HEADER
import io.github.ninbyo02.lami.codex.CodexConversation
import java.net.URI
import java.text.Normalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private val linkTestHttpClient = serverHttpClient(connectTimeoutMs = 5_000L, readTimeoutMs = 120_000L)

internal data class LinkTestCommand(val amount: Int?, val showLatest: Boolean)

private val linkMention = Regex("link|リンク", RegexOption.IGNORE_CASE)
private val testPayment = Regex("テスト\\s*(?:の)?\\s*(決済|支払い?)|(決済|支払い?)\\s*(?:の|を)?\\s*テスト")
private val statusRequest = Regex("状況|状態|結果|ステータス|承認された|承認できた")
private val explanatoryRequest = Regex("実装|開発|仕組み|方法|手順|とは|について|説明|検討|対応状況|できるか|できますか|可能か|しない|取り消|取消|キャンセル")
private val yenAmount = Regex("(?<![0-9.,-])([0-9][0-9,]*)\\s*円")

/** An explicit test request opens a review UI. Only the UI can submit a spend request. */
internal fun linkTestCommand(text: String): LinkTestCommand? {
    val normalized = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC)
    if (!linkMention.containsMatchIn(normalized) || !testPayment.containsMatchIn(normalized) ||
        explanatoryRequest.containsMatchIn(normalized)) return null
    val latest = statusRequest.containsMatchIn(normalized)
    if (!latest && Regex("教えて|どう|何[？?]|ですか|[？?]$").containsMatchIn(normalized)) return null
    val matches = yenAmount.findAll(normalized).toList()
    val amount = if ("円" !in normalized) 100 else matches.singleOrNull()?.groupValues?.get(1)
        ?.takeIf { it.matches(Regex("[0-9]+|[0-9]{1,3}(,[0-9]{3})+")) }
        ?.replace(",", "")?.toIntOrNull()?.takeIf { it > 0 }
    return LinkTestCommand(amount, latest)
}

internal data class LinkTestCard(
    val id: String,
    val brand: String,
    val last4: String,
    val isDefault: Boolean,
    val eligible: Boolean,
) {
    val label: String get() = "${brand.uppercase()} •••• $last4"
}

internal data class LinkTestReceipt(
    val requestId: String,
    val amount: Int,
    val cardId: String,
    val brand: String,
    val last4: String,
    val status: String,
    val approvalUrl: String?,
    val approvalDeadline: Long,
    val credentialVerified: Boolean,
) {
    val isWaiting: Boolean get() = status in setOf("created", "pending_approval", "requires_action", "unconfirmed") ||
        (status == "approved" && !credentialVerified)

    val statusMessage: String get() = when (status) {
        "created", "pending_approval" -> "Linkでの承認待ち"
        "requires_action" -> "Linkで追加確認が必要です"
        "unconfirmed" -> "要求の作成結果が未確認です。同じ要求を再確認できます。"
        "approved" -> if (credentialVerified) "承認済み・テスト用決済情報の取得に成功" else "承認済み・決済情報を確認中"
        "canceled" -> "取り消し済み"
        "expired" -> "承認期限切れ"
        "failed", "declined", "rejected" -> "テスト要求を完了できませんでした"
        "submitted" -> "送信済み・結果確認が必要です"
        else -> "状態を確認できませんでした"
    }

    fun historyMessage(): String = "**Link テスト決済**\n\n" +
        "金額 ${String.format(java.util.Locale.JAPAN, "%,d", amount)}円\n" +
        "カード ${brand.uppercase()} •••• $last4\n" +
        "$statusMessage\n\nテスト環境のため、実際の請求は発生しません。"
}

internal data class LinkTestSetup(val country: String?, val cards: List<LinkTestCard>, val latest: LinkTestReceipt?)

internal fun linkTestApprovalUrl(value: String?): String? {
    if (value.isNullOrBlank()) return null
    val url = runCatching { URI(value) }.getOrNull() ?: return null
    return value.takeIf {
        url.scheme == "https" && url.rawAuthority == "app.link.com" && url.rawFragment == null &&
            Regex("/activity/approve/lsrq_[A-Za-z0-9]+").matches(url.path.orEmpty())
    }
}

/** Uses the registered PC's authenticated endpoint; no Link account secrets enter Android. */
internal class LinkTestPaymentClient(
    private val settings: SettingsPreferences,
    private val bridgeUrl: String,
    private val conversation: suspend () -> CodexConversation?,
) {
    suspend fun setup(): LinkTestSetup {
        val result = request(JSONObject().put("action", "setup"))
        val cards = result.getJSONArray("cards")
        return LinkTestSetup(
            country = result.optString("country").takeIf { it.matches(Regex("[A-Z]{2}")) },
            cards = List(cards.length()) { index ->
                val card = cards.getJSONObject(index)
                LinkTestCard(card.getString("id"), card.getString("brand"), card.getString("last4"),
                    card.getBoolean("is_default"), card.getBoolean("eligible"))
            },
            latest = result.optJSONObject("latest")?.let(::decodeReceipt),
        )
    }

    suspend fun create(requestId: String, amount: Int, cardId: String): LinkTestReceipt = decodeReceipt(request(
        JSONObject().put("action", "create").put("request_id", requestId).put("amount", amount).put("card_id", cardId),
    )).also { check(it.requestId == requestId && it.amount == amount && it.cardId == cardId) }

    suspend fun status(requestId: String): LinkTestReceipt = operation("status", requestId)

    suspend fun cancel(requestId: String): LinkTestReceipt = operation("cancel", requestId)

    private suspend fun operation(action: String, requestId: String): LinkTestReceipt = decodeReceipt(request(
        JSONObject().put("action", action).put("request_id", requestId),
    )).also { check(it.requestId == requestId) }

    private fun decodeReceipt(result: JSONObject): LinkTestReceipt {
        check(result.optBoolean("test_mode") && result.getString("currency") == "jpy")
        return LinkTestReceipt(
            requestId = result.getString("request_id"), amount = result.getInt("amount"), cardId = result.getString("card_id"),
            brand = result.getString("brand"), last4 = result.getString("last4"), status = result.getString("status"),
            approvalUrl = linkTestApprovalUrl(result.optString("approval_url")), approvalDeadline = result.getLong("approval_deadline"),
            credentialVerified = result.getBoolean("credential_verified"),
        )
    }

    private suspend fun request(payload: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val config = settings.codexConnectionForBridge(bridgeUrl)
            ?: throw IOException("設定のサーバー設定でPC接続先と接続キーを登録してください。")
        val identity = conversation() ?: throw IOException("このチャットが見つかりません。")
        val request = Request.Builder()
            .url("${config.baseUrl}link-test-payment")
            .bearerToken(config.defaultApiKey)
            .header(CODEX_CONVERSATION_HEADER, identity.id)
            .apply { identity.legacyChatKey?.let { header(CODEX_LEGACY_CHAT_KEY_HEADER, it) } }
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        linkTestHttpClient.newCall(request).execute().use { response ->
            if (response.code != 200) {
                val error = response.peekBody(4096).string()
                val message = runCatching { JSONObject(error).getJSONObject("error").getString("message") }.getOrNull()
                throw IOException(message ?: "PCのLinkテスト決済に接続できませんでした（HTTP ${response.code}）。")
            }
            val body = response.body ?: throw IOException("Linkテスト決済の応答が空です。")
            val source = body.source()
            check(!source.request(64L * 1024 + 1)) { "Linkテスト決済の応答が大きすぎます。" }
            JSONObject(source.readUtf8()).also { check(it.optBoolean("test_mode")) }
        }
    }
}
