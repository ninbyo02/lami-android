package io.github.ninbyo02.lami.conversation

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.security.MessageDigest
import java.util.UUID

internal const val NEUTRAL_STYLE = "neutral"
internal const val MODEL_STANDARD_STYLE = "model_standard"
internal const val INHERIT_STYLE = "inherit"
internal const val MAX_REMOTE_STYLE_CHARS = 4000
internal const val MAX_LOCAL_STYLE_CHARS = 480

internal data class ConversationStylePreset(
    val id: String = "custom:" + UUID.randomUUID().toString(),
    val name: String,
    val prompt: String,
    val localPrompt: String = "",
    val persona: PersonaProfile = PersonaProfile(),
) {
    fun instruction(local: Boolean): String = ConversationManager.composeStyle(this, local)
}

internal data class ConversationStyleSelection(val id: String, val custom: ConversationStylePreset? = null) {
    companion object {
        val Neutral = ConversationStyleSelection(NEUTRAL_STYLE)
    }
}

/** A registered target has a specific identity plus the previous portable manual key.
 * A scoped override wins; an explicit inherit masks a legacy match without deleting it.
 */
internal data class ConversationStyleModelIdentity(val key: String, val legacyKey: String? = null)

internal data class ConversationStyleModelTarget(
    val identity: ConversationStyleModelIdentity,
    val label: String,
    val detail: String,
    val local: Boolean,
)

/** Presentation only. No capabilities, approval state, memory, tools or server credentials. */
internal data class ConversationStyleSettings(
    val selected: String = NEUTRAL_STYLE,
    val presets: List<ConversationStylePreset> = emptyList(),
    val modelOverrides: Map<String, String> = emptyMap(),
    val modelLabels: Map<String, String> = emptyMap(),
) {
    fun resolve(modelKey: String? = null): ConversationStyleSelection {
        return selection(modelKey?.let(modelOverrides::get))
    }

    fun overrideFor(identity: ConversationStyleModelIdentity?): String? =
        identity?.let { modelOverrides[it.key] ?: it.legacyKey?.let(modelOverrides::get) }

    fun resolveForModel(identity: ConversationStyleModelIdentity?): ConversationStyleSelection =
        selection(overrideFor(identity))

    private fun selection(override: String?): ConversationStyleSelection {
        val id = override?.takeUnless { it == INHERIT_STYLE } ?: selected
        return when (id) {
            NEUTRAL_STYLE, MODEL_STANDARD_STYLE -> ConversationStyleSelection(id)
            else -> presets.firstOrNull { it.id == id }?.let { ConversationStyleSelection(id, it) }
                ?: ConversationStyleSelection.Neutral
        }
    }

    fun remove(id: String): ConversationStyleSettings = copy(
        selected = if (selected == id) NEUTRAL_STYLE else selected,
        presets = presets.filterNot { it.id == id },
        modelOverrides = modelOverrides.filterValues { it != id },
        modelLabels = modelLabels.filterKeys { modelOverrides[it] != id },
    )

    fun withModelOverride(target: ConversationStyleModelTarget, style: String): ConversationStyleSettings =
        copy(
            modelOverrides = modelOverrides + (target.identity.key to style),
            modelLabels = modelLabels + (target.identity.key to target.label.filterNot(Char::isISOControl).take(180).ifBlank { "登録済みモデル" }),
        )

    fun clearModelOverride(key: String): ConversationStyleSettings =
        copy(modelOverrides = modelOverrides - key, modelLabels = modelLabels - key)

    fun validate(): ConversationStyleSettings {
        require(presets.size <= 12) { "プリセットは12件まで保存できます。" }
        require(modelOverrides.size <= 24) { "モデル別設定は24件まで保存できます。" }
        require(presets.map { it.id }.distinct().size == presets.size)
        presets.forEach { p ->
            require(p.id.matches(Regex("custom:[a-zA-Z0-9-]{1,64}"))) { "プリセットIDが不正です。" }
            require(p.name.isNotBlank() && p.name.length <= 48) { "名前は1〜48文字で指定してください。" }
            val texts = listOf(p.prompt, p.localPrompt, p.persona.prompt, p.persona.localPrompt)
            require(p.prompt.length <= MAX_REMOTE_STYLE_CHARS && p.persona.prompt.length <= MAX_REMOTE_STYLE_CHARS &&
                p.instruction(false).length in 1..MAX_REMOTE_STYLE_CHARS) { "人格と会話スタイルの合計は1〜4000文字です。" }
            require(p.localPrompt.length <= MAX_LOCAL_STYLE_CHARS && p.persona.localPrompt.length <= MAX_LOCAL_STYLE_CHARS &&
                p.instruction(true).length in 1..MAX_LOCAL_STYLE_CHARS) { "人格と会話スタイルのローカル合計は1〜480文字です。必要なら短縮版を指定してください。" }
            require(texts.all { value ->
                value.none { it.isISOControl() && it !in "\n\r\t" } &&
                    listOf("<|", "<start_of_turn>", "<end_of_turn>", "[INST]", "[/INST]", "<<SYS>>", "<</SYS>>").none { value.contains(it, ignoreCase = true) }
            }) { "モデルのロール区切り記号や制御文字は使用できません。" }
        }
        val ids = presets.map { it.id }.toSet() + setOf(NEUTRAL_STYLE, MODEL_STANDARD_STYLE)
        require(selected in ids && modelOverrides.values.all { it in ids || it == INHERIT_STYLE }) { "存在しないスタイルです。" }
        require(modelOverrides.keys.all { k ->
            k.none(Char::isISOControl) && when {
                k.startsWith("local:") || k.startsWith("remote:") ->
                    k.substringAfter(':').isNotBlank() && k.length <= 260
                k.startsWith("local-id:") -> k.substringAfter(':').matches(HEX)
                k.startsWith("remote-profile:") -> k.substringAfter(':').substringBefore(':').matches(HEX) &&
                    k.substringAfter(':').substringAfter(':', "").isNotBlank() && k.length <= 340
                else -> false
            }
        }) { "モデル識別子が不正です。" }
        require(modelLabels.keys.all { it in modelOverrides } &&
            modelLabels.values.all { it.isNotBlank() && it.length <= 180 && it.none(Char::isISOControl) }) {
            "モデル表示名が不正です。"
        }
        return this
    }

    companion object {
        private val HEX = Regex("[0-9a-f]{64}")
        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        /** Import-managed GGUF names are content hashes. LiteRT and other registered paths use
         * their existing immutable import instance; never read/hash a multi-GB model here. */
        fun localIdentity(path: String?): ConversationStyleModelIdentity? {
            val legacy = localModelKey(path) ?: return null
            val file = File(requireNotNull(path))
            val identity = if (file.extension.equals("gguf", true) && file.nameWithoutExtension.matches(HEX))
                "gguf:" + file.nameWithoutExtension else "path:" + file.absoluteFile.normalize().path
            return ConversationStyleModelIdentity("local-id:" + digest(identity), legacy)
        }

        fun remoteIdentity(model: String?, scope: String): ConversationStyleModelIdentity? {
            val legacy = remoteModelKey(model) ?: return null
            return ConversationStyleModelIdentity("remote-profile:" + digest(scope) + ":" + legacy.substringAfter(':'), legacy)
        }

        fun localModelKey(path: String?): String? = path?.takeIf(String::isNotBlank)?.let { "local:" + File(it).name }
        fun remoteModelKey(model: String?): String? = model?.trim()?.takeIf(String::isNotEmpty)?.let { "remote:" + it }
    }
}

/** Versioned, portable format. Import validates the whole document before writing any state. */
internal object ConversationStyleCodec {
    private const val MAX_JSON_CHARS = 400_000

    fun encode(settings: ConversationStyleSettings): String {
        settings.validate()
        val hasPersona = settings.presets.any { it.persona != PersonaProfile() }
        return JsonObject().apply {
            // Leave unmodified v2 configurations portable to older app versions.
            addProperty("version", if (hasPersona) 3 else 2)
            addProperty("selected", settings.selected)
            add("presets", com.google.gson.JsonArray().apply {
                settings.presets.forEach { p ->
                    add(JsonObject().apply {
                        addProperty("id", p.id)
                        addProperty("name", p.name)
                        addProperty("prompt", p.prompt)
                        addProperty("localPrompt", p.localPrompt)
                        if (hasPersona) add("persona", JsonObject().apply {
                            addProperty("prompt", p.persona.prompt)
                            addProperty("localPrompt", p.persona.localPrompt)
                        })
                    })
                }
            })
            add("modelOverrides", JsonObject().apply {
                settings.modelOverrides.forEach { (key, value) -> addProperty(key, value) }
            })
            add("modelLabels", JsonObject().apply {
                settings.modelLabels.forEach { (key, value) -> addProperty(key, value) }
            })
        }.toString()
    }

    fun decode(raw: String): ConversationStyleSettings {
        require(raw.length <= MAX_JSON_CHARS) { "JSONが大きすぎます。" }
        val root = JsonParser.parseString(raw).asJsonObject
        val version = root.get("version")?.toString()
        require(version in setOf("1", "2", "3")) { "未対応の設定形式です。" }
        val keys = setOf("version", "selected", "presets", "modelOverrides")
        require(root.keySet() == if (version != "1") keys + "modelLabels" else keys)
        fun string(o: JsonObject, key: String): String {
            val item = o.get(key)
            require(item != null && item.isJsonPrimitive && item.asJsonPrimitive.isString)
            return item.asString
        }
        val array = root.getAsJsonArray("presets")
        require(array.size() <= 12)
        val presets = array.map { element ->
            val p = element.asJsonObject
            val presetKeys = setOf("id", "name", "prompt", "localPrompt")
            require(p.keySet() == if (version == "3") presetKeys + "persona" else presetKeys)
            val persona = if (version == "3") {
                val profile = p.getAsJsonObject("persona")
                require(profile.keySet() == setOf("prompt", "localPrompt"))
                PersonaProfile(string(profile, "prompt"), string(profile, "localPrompt"))
            } else PersonaProfile()
            ConversationStylePreset(string(p,"id"), string(p,"name"), string(p,"prompt"), string(p,"localPrompt"), persona)
        }
        val overrides = root.getAsJsonObject("modelOverrides")
        require(overrides.size() <= 24)
        val labels = if (version != "1") root.getAsJsonObject("modelLabels") else JsonObject()
        require(labels.size() <= 24)
        return ConversationStyleSettings(
            selected = string(root, "selected"), presets = presets,
            modelOverrides = overrides.keySet().associateWith { string(overrides, it) },
            modelLabels = labels.keySet().associateWith { string(labels, it) },
        ).validate()
    }

    fun stored(raw: String?): ConversationStyleSettings =
        raw?.let { runCatching { decode(it) }.getOrNull() } ?: ConversationStyleSettings()
}
