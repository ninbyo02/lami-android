package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.*
import org.junit.Assert.*
import org.junit.Test

class RemoteControlConversationPolicyTest {
    @Test fun aSingleRecognizedZentoRequestSchedulesTheVerifiedFullOnButtonAtTheRequestedDelay() {
        val base = schedulableLight()
        val full = base.actions.first().copy(id = "full", semantic = base.actions.first().semantic.copy(label = "全灯 / CH1"))
        val light = base.copy(actions = base.actions + full)
        val policy = RemoteControlConversationPolicy()
        val expected = RemoteControlConversationRoute.ScheduleLightingOff(light.id, full.id, light.revision, 2, ScheduledLightingOperation.FULL_ON)
        for (raw in listOf("2分後に照明を全頭にして。", "２分後にライトを全頭にしてください。", "二分後に電気を全頭して",
            "照明を2分後に全頭にして", "2分後にリビング照明を全頭にして", "ラミィ、2分後に照明を全頭にして。",
            "2分後に照明を全頭", "2分後に照明を全頭にしておいて", "照明を2分後に全頭にしといて")) {
            val recognized = ChatLiveSpeechTranscript().finish(listOf(raw))!!
            assertTrue(raw, policy.canRouteWithoutChatModel(recognized, listOf(light)))
            assertEquals(raw, expected, policy.route(recognized, listOf(light), nowMs = 1000))
        }
        val named = light.copy(name = "全頭ケア室の照明")
        assertEquals(expected, policy.route("2分後に全頭ケア室の照明を全頭にして", listOf(named), nowMs = 1000))
    }

    @Test fun clockTimeZentoRequestsKeepTheirTimeAndTheFullOnOperation() {
        val base = schedulableLight()
        val full = base.actions.first().copy(id = "full", semantic = base.actions.first().semantic.copy(label = "全灯 / CH1"))
        val light = base.copy(actions = base.actions + full)
        val policy = RemoteControlConversationPolicy(timeZone = { java.time.ZoneId.of("Asia/Tokyo") })
        fun at(value: String) = java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli()
        val expected = RemoteControlConversationRoute.ScheduleLightingOff(light.id, full.id, light.revision, 0,
            ScheduledLightingOperation.FULL_ON, at("2026-11-29T21:30:00+09:00"))
        for (text in listOf("21時半に照明を全頭にして", "照明を午後9時半に全頭にして", "２１：３０にリビング照明を全頭にして"))
            assertEquals(text, expected, policy.route(text, listOf(light), nowMs = at("2026-11-29T20:00:00+09:00")))
    }

    @Test fun timedZentoCorrectionDoesNotAcceptNegationOtherDevicesAmbiguityOrUnverifiedButtons() {
        val base = schedulableLight()
        val full = base.actions.first().copy(id = "full", semantic = base.actions.first().semantic.copy(label = "全灯 / CH1"))
        val light = base.copy(actions = base.actions + full)
        val policy = RemoteControlConversationPolicy()
        for (text in listOf("2分後に照明を全頭にしないで", "『2分後に照明を全頭にして』を翻訳して", "2分後に馬を全頭にして",
            "2分後にテレビを全頭にして", "2分後にエアコンを全頭にして", "2分後に照明を全頭にしてから消して",
            "0分後に照明を全頭にして", "1441分後に照明を全頭にして", "2分後に未登録ランプを全頭にして")) {
            val route = policy.route(text, listOf(light) + catalog.takeLast(2), nowMs = 1000)
            assertFalse(text, route is RemoteControlConversationRoute.ScheduleLightingOff)
            assertFalse(text, route is RemoteControlConversationRoute.Operation)
        }
        for (devices in listOf(listOf(light, light.copy(id = "other", name = "寝室照明")),
            listOf(light.copy(actions = base.actions)), listOf(light.copy(actions = listOf(full, full.copy(id = "other-full")))),
            listOf(light.copy(actions = listOf(full.copy(signalSource = IrSignalSource.LEARNED))))))
            assertTrue(policy.route("2分後に照明を全頭にして", devices, nowMs = 1000) is RemoteControlConversationRoute.Reply)
    }

    @Test fun countedBrightnessUsesOnlyOneVerifiedLightAndOneDirection() {
        val base = catalog.first()
        val actions = listOf("明るい", "暗い").mapIndexed { index, label -> RemoteControlActionInfo("bright-$index", label, label,
            base.revision, true, null, RemoteControlSemantic(RemoteControlSemanticKind.COMMAND, "$label / CH1"), false, IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE) }
        val light = base.copy(remoteModelId = RemoteModel.PANASONIC_HK9488.id, actions = actions)
        val policy = RemoteControlConversationPolicy()
        for (text in listOf("照明を5つ明るくして", "リビング照明の明るさを五段階上げてください。")) {
            assertTrue(policy.canRouteWithoutChatModel(text, listOf(light)))
            val route = policy.route(text, listOf(light), nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(DirectLightingBrightness(light.id, light.revision, actions.first().id, LightingBrightnessChange(true, 5)), route.directLightingBrightness)
        }
        val dark = policy.route("照明を3回暗くして", listOf(light), nowMs = 1_000) as RemoteControlConversationRoute.Operation
        assertEquals(LightingBrightnessChange(false, 3), dark.directLightingBrightness!!.change)
        val ambiguous = light.copy(id = "other", name = "寝室照明")
        for (devices in listOf(listOf(light, ambiguous), listOf(light.copy(actions = actions + actions.first().copy(id = "duplicate"))),
            listOf(light.copy(actions = actions.map { it.copy(signalSource = IrSignalSource.LEARNED) })))) {
            assertTrue(policy.route("照明を5つ明るくして", devices, nowMs = 1_000) is RemoteControlConversationRoute.Reply)
        }
        for (text in listOf("照明を0つ明るくして", "照明を11回暗くして")) {
            assertTrue((policy.route(text, listOf(light), nowMs = 1_000) as RemoteControlConversationRoute.Reply).message.contains("1〜10回"))
        }
    }

    @Test fun lightingOnWithoutAParticleRoutesToTheMatchingRegisteredButton() {
        val base = catalog.first()
        val preferred = RemoteControlActionInfo("on", "点灯・普段", "点灯・普段", base.revision, true, null,
            RemoteControlSemantic(RemoteControlSemanticKind.COMMAND, "点灯・普段 / CH1"), false, IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        val light = base.copy(remoteModelId = RemoteModel.PANASONIC_HK9488.id, actions = listOf(preferred))
        for (text in listOf("照明オンにして。", "照明をオンにして", "ライトをONにしてください。")) {
            val route = RemoteControlConversationPolicy().route(text, listOf(light), nowMs = 1_000)
            assertTrue(text, route is RemoteControlConversationRoute.Operation)
            assertTrue(text, remoteControlOperationMatchesRequest(text, light, preferred, null))
        }
        for (text in listOf("照明レインボーにして", "照明赤色にして")) {
            val route = RemoteControlConversationPolicy().route(text, listOf(light), nowMs = 1_000)
            assertTrue(text, route is RemoteControlConversationRoute.Reply)
            assertTrue((route as RemoteControlConversationRoute.Reply).message.contains("実行していません"))
        }
        for (text in listOf("照明オンにしないで", "照明オンにしてもいい？", "照明のつけ方を教えて")) {
            assertEquals(text, RemoteControlConversationRoute.Chat, RemoteControlConversationPolicy().route(text, listOf(light), nowMs = 1_000))
        }
    }

    @Test fun zentoCorrectionPreservesOriginalIntentAndCannotAuthorizeAnotherOperation() {
        val light = schedulableLight().let { current -> current.copy(actions = current.actions +
            current.actions.first().copy(id = "full", semantic = RemoteControlSemantic(RemoteControlSemanticKind.COMMAND, "全灯 / CH1"))) }
        val raw = "リビング照明を全頭にしてください。"
        val route = RemoteControlConversationPolicy().route(raw, listOf(light), nowMs = 1_000) as RemoteControlConversationRoute.Operation
        assertEquals(raw, route.originalCommand)
        assertEquals("リビング照明を全灯にしてください。", route.command)
        assertTrue(remoteControlOperationMatchesRequest(raw, light, light.actions.single { it.id == "full" }, null))
        assertFalse(remoteControlOperationMatchesRequest(raw, light, light.actions.single { it.id == "off" }, null))
        for (text in listOf("照明を全頭にしないで", "「照明を全頭にして」を翻訳して", "馬を全頭検査して")) {
            assertEquals(text, RemoteControlConversationRoute.Chat, RemoteControlConversationPolicy().route(text, listOf(light), nowMs = 1_000))
        }
    }

    private val catalog = listOf(device("living", "リビング照明", "照明"), device("bedroom", "寝室照明", "照明"),
        device("tv", "テレビ", "テレビ"), device("ac", "エアコン", "エアコン"))

    @Test fun containingFormalNamesWorkDirectlyAndGenericClarificationUsesOnlyTheSameCategoryName() {
        val devices = listOf(device("generic", "照明", "照明"), device("bedroom", "寝室照明", "照明"), device("tv", "寝室テレビ", "テレビ"))
        val policy = RemoteControlConversationPolicy()
        assertTrue(policy.route("寝室照明を全灯にして", devices, nowMs = 1000) is RemoteControlConversationRoute.Operation)
        val original = policy.route("照明を全灯にして", devices, nowMs = 1100) as RemoteControlConversationRoute.Operation
        policy.rememberQuestion(original, "どの照明ですか？", devices, 1200)
        val continued = policy.route("寝室照明", devices, nowMs = 1300) as RemoteControlConversationRoute.Operation
        assertEquals("照明を全灯にして", continued.originalCommand)
        assertTrue(continued.userIntent!!.startsWith("寝室照明を全灯にして"))
        assertEquals(setOf("bedroom"), remoteControlExplicitNamedDeviceIds(continued.userIntent!!, devices))
        assertFalse(continued.userIntent!!.contains("どの照明"))
        val specific = policy.route("寝室照明を全灯にして", devices, nowMs = 1400) as RemoteControlConversationRoute.Operation
        policy.rememberQuestion(specific, "機器を変更しますか？", devices, 1500)
        val unchanged = policy.route("照明", devices, nowMs = 1600) as RemoteControlConversationRoute.Operation
        assertNull(unchanged.userIntent)
        assertTrue(policy.route("照明と寝室照明をつけて", devices, nowMs = 1700) is RemoteControlConversationRoute.Reply)
        val generic = policy.route("照明を全灯にして", devices, nowMs = 1800) as RemoteControlConversationRoute.Operation
        policy.rememberQuestion(generic, "対象は？", devices, 1900)
        val otherCategory = policy.route("寝室テレビ", devices, nowMs = 2000) as RemoteControlConversationRoute.Operation
        assertNull(otherCategory.userIntent)
    }

    @Test fun explicitDeviceAndSingleImperativeGrammarRouteWithoutAnExtraConfirmation() {
        val devices = catalog.map { if (it.category == "テレビ") it.withSonyButtons(SonyTvOperation.VOLUME_UP) else it }
        listOf("照明を全灯にして", "リビング照明を消してください。",
            "照明を点灯して", "照明を消灯して", "照明を全灯して", "照明を普段の明るさで点灯して",
            "ラミィ、照明を消灯にして", "照明を点灯にして", "照明を消灯してください", "照明を消灯にしてください", "照明を点灯にして下さい",
            "照明をオフにして", "ライトをOFFにしてください。", "電気をｏｆｆにして",
            "エアコンを冷房26.5℃、風量自動で運転して", "エアコンを停止して", "テレビの音量を上げて").forEach { text ->
            val route = RemoteControlConversationPolicy().route(text, devices, nowMs = 1000)
            assertTrue(text, route is RemoteControlConversationRoute.Operation)
            route as RemoteControlConversationRoute.Operation
            assertEquals(text, route.command)
            assertEquals(text, route.originalCommand)
            assertTrue(route.replies.isEmpty())
            assertEquals(devices.associate { it.id to it.revision }, route.expectedCatalog)
        }
    }

    @Test fun exactModeChangesCanUseTheUniqueSupportedAirConditionerWithoutAPlanner() {
        val ac = catalog.last().copy(supportsAcState = true, typedAcCapabilities = RemoteControlAcCapabilities(true, null))
        val devices = catalog.dropLast(1) + ac
        val policy = RemoteControlConversationPolicy()
        for (mode in ToshibaAcMode.entries) {
            val route = policy.route("エアコン${mode.label}にして", devices, nowMs = 1000) as RemoteControlConversationRoute.Operation
            assertEquals(DirectRemoteAcMode(ac.id, ac.revision, mode), route.directAcMode)
            assertEquals(devices.associate { it.id to it.revision }, route.expectedCatalog)
        }
        val bedroom = ac.copy(id = "bedroom-ac", name = "寝室エアコン", revision = "revision-bedroom-ac")
        val ambiguous = policy.route("エアコン暖房にして", devices + bedroom, nowMs = 1000)
        assertTrue((ambiguous as RemoteControlConversationRoute.Reply).message.contains("1台に特定できません"))
        val named = policy.route("ラミィ、寝室エアコンを暖房で運転してください。", devices + bedroom, nowMs = 1000)
        assertEquals(DirectRemoteAcMode(bedroom.id, bedroom.revision, ToshibaAcMode.HEAT),
            (named as RemoteControlConversationRoute.Operation).directAcMode)
    }

    @Test fun lightingOffAliasesMatchTheRegisteredOffSignal() {
        val light = schedulableLight()
        val off = light.actions.single { it.id == "off" }
        for (text in listOf("照明を消して。", "照明を消灯にして。", "照明をオフにしてください。",
            "ライトをOFFにして", "電気をｏｆｆにして")) {
            assertTrue(text, RemoteControlConversationPolicy().route(text, listOf(light), nowMs = 1_000)
                is RemoteControlConversationRoute.Operation)
            assertTrue(text, remoteControlOperationMatchesRequest(text, light, off, null))
        }
    }

    @Test fun modeAndPowerPhrasesResolveTheNamedAirConditionerWithoutAChatModel() {
        val ac = catalog.last().copy(name = "ラミエアコン", supportsAcState = true,
            typedAcCapabilities = RemoteControlAcCapabilities(true, null))
        val bedroom = ac.copy(id = "bedroom-ac", name = "寝室エアコン", revision = "bedroom-revision")
        val policy = RemoteControlConversationPolicy()
        for ((text, devices) in listOf(
            "エアコン暖房をオンにして。" to listOf(ac),
            "オッケー！ラミエアコン暖房をオンにして。" to listOf(ac, bedroom),
            "オッケー！ラミ、エアコンを暖房にして。" to listOf(ac),
        )) {
            assertTrue(text, policy.canRouteWithoutChatModel(text, devices))
            val route = policy.route(text, devices, nowMs = 1_000)
            assertEquals(text, DirectRemoteAcMode(ac.id, ac.revision, ToshibaAcMode.HEAT),
                (route as? RemoteControlConversationRoute.Operation)?.directAcMode)
        }
        val ambiguous = policy.route("エアコン暖房をオンにして。", listOf(ac, bedroom), nowMs = 1_000)
        assertTrue((ambiguous as? RemoteControlConversationRoute.Reply)?.message?.contains("1台に特定") == true)
        val missing = policy.route("エアコン暖房をオンにして。", emptyList(), nowMs = 1_000)
        assertTrue((missing as? RemoteControlConversationRoute.Reply)?.message?.contains("登録されていません") == true)
        for (text in listOf("オッケー！ラミエアコン暖房をオンにしないで。", "『エアコン暖房をオンにして』を翻訳して。",
            "オッケー！ラミエアコン暖房をオンにしてもいい？", "エアコン暖房をオンにしてから切って。")) {
            assertFalse(text, policy.route(text, listOf(ac), nowMs = 1_000) is RemoteControlConversationRoute.Operation)
        }
    }

    @Test fun explicitStopsResolveToOneSupportedAirConditionerWithoutAPlanner() {
        val ac = catalog.last().copy(supportsAcState = true, typedAcCapabilities = RemoteControlAcCapabilities(true, null))
        val devices = catalog.dropLast(1) + ac
        val policy = RemoteControlConversationPolicy()
        val stopCommands = listOf(
            "エアコンオフにして", "エアコン停止にして", "エアコンを止めて",
            "エアコンを停止して", "エアコンの電源を切って", "ラミィ、エアコンをＯＦＦにしてください。",
            "そろそろエアコンを止めて", "ラミィ、そろそろ、エアコンを停止してください。",
        )
        for (text in stopCommands) {
            assertTrue(text, policy.canRouteWithoutChatModel(text, devices))
            val operation = policy.route(text, devices, nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(text, DirectRemoteAcMode(ac.id, ac.revision, mode = null), operation.directAcMode)
            assertEquals(devices.associate { it.id to it.revision }, operation.expectedCatalog)
        }
        val bedroom = ac.copy(id = "bedroom-ac", name = "寝室エアコン", revision = "revision-bedroom-ac")
        val ambiguous = policy.route("エアコンオフにして", devices + bedroom, nowMs = 1_000)
        assertTrue((ambiguous as RemoteControlConversationRoute.Reply).message.contains("1台に特定できません"))
        val named = policy.route("寝室エアコンを停止にして", devices + bedroom, nowMs = 1_000)
        assertEquals(DirectRemoteAcMode(bedroom.id, bedroom.revision, mode = null),
            (named as RemoteControlConversationRoute.Operation).directAcMode)
    }

    @Test fun stopLanguageDoesNotExecuteQuestionsNegationsOrMultipleCommands() {
        val ac = catalog.last().copy(supportsAcState = true, typedAcCapabilities = RemoteControlAcCapabilities(true, null))
        val devices = catalog.dropLast(1) + ac
        val policy = RemoteControlConversationPolicy()
        val nonCommands = listOf(
            "エアコン停止出来ていますか？", "エアコンをオフにしないで",
            "「エアコン停止にして」を翻訳して", "そろそろエアコンを止めたらどうなる？",
            "そろそろエアコンを止めないで", "『そろそろエアコンを止めて』を翻訳して",
        )
        for (text in nonCommands) {
            assertEquals(text, RemoteControlConversationRoute.Chat, policy.route(text, devices, nowMs = 1_000))
        }
        val unsupportedCommands = listOf("エアコンをオフにしてから暖房にして", "エアコンとテレビの電源を切って")
        for (text in unsupportedCommands) {
            val reply = policy.route(text, devices, nowMs = 1_000) as RemoteControlConversationRoute.Reply
            assertTrue(text, reply.message.contains("家電操作は実行していません"))
        }
        val timed = policy.route("そろそろエアコンを5分後に止めて", devices, nowMs = 1_000)
        assertTrue((timed as RemoteControlConversationRoute.Reply).message.contains("予約は設定していません"))
        val unsupported = policy.route("エアコン停止にして", catalog, nowMs = 1_000) as RemoteControlConversationRoute.Operation
        assertNull(unsupported.directAcMode)
    }

    @Test fun compatibleSettingsUseTypedOperationsAndOtherRegisteredModelsKeepTheirExistingPath() {
        val ac = catalog.last().copy(supportsAcState = true, typedAcCapabilities = RemoteControlAcCapabilities(true, null))
        val devices = catalog.dropLast(1) + ac
        val policy = RemoteControlConversationPolicy()
        mapOf("エアコン暖房22度にして" to DirectRemoteAcSettings(temperatureC = 22.0, start = true),
            "エアコンを暖房風量強で運転して" to DirectRemoteAcSettings(fan = ToshibaAcFan.HIGH, start = true)).forEach { (text, settings) ->
            val route = policy.route(text, devices, nowMs = 1000) as RemoteControlConversationRoute.Operation
            assertEquals(text, DirectRemoteAcMode(ac.id, ac.revision, ToshibaAcMode.HEAT, settings), route.directAcMode)
        }
        val unsupported = policy.route("エアコン暖房にして", catalog, nowMs = 1000) as RemoteControlConversationRoute.Operation
        assertNull(unsupported.directAcMode)
        listOf("エアコンを暖房にしないで", "『エアコン暖房にして』を翻訳して").forEach { text ->
            assertEquals(text, RemoteControlConversationRoute.Chat, policy.route(text, devices, nowMs = 1000))
        }
        assertTrue(policy.route("エアコンとテレビを暖房にして", devices, nowMs = 1000) is RemoteControlConversationRoute.Reply)
    }

    @Test fun compatibleAcHalfDegreeCommandsDoNotRequireACloudLinkOrAPlanner() {
        val ac = catalog.last().copy(supportsAcState = true, typedAcCapabilities = RemoteControlAcCapabilities(true, null))
        val policy = RemoteControlConversationPolicy()
        for ((command, expected) in mapOf(
            "エアコンを27.5℃にして" to DirectRemoteAcSettings(temperatureC = 27.5),
            "エアコン暖房1度上げて。" to DirectRemoteAcSettings(temperatureStepHalfDegrees = 2, expectedMode = ToshibaAcMode.HEAT),
            "エアコンの温度を0.5℃上げて" to DirectRemoteAcSettings(temperatureStepHalfDegrees = 1),
            "エアコンの温度を一段下げて" to DirectRemoteAcSettings(temperatureStepHalfDegrees = -1),
            "エアコンの温度を最低にして" to DirectRemoteAcSettings(temperatureC = 17.0))) {
            val route = policy.route(command, listOf(ac), nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(expected, route.directAcMode?.settings)
            assertTrue(policy.canRouteWithoutChatModel(command, listOf(ac)))
        }
        for (text in listOf("エアコン暖房1度上げないで。", "『エアコン暖房1度上げて』を翻訳して。")) {
            assertFalse(text, policy.route(text, listOf(ac), nowMs = 1_000) is RemoteControlConversationRoute.Operation)
        }
    }

    @Test fun linkedAcSettingsAreParsedWithoutAPlanner() {
        val ac = catalog.last().copy(supportsAcState = true, typedAcCapabilities = RemoteControlAcCapabilities(true, null, cloudLinked = true))
        val devices = catalog.dropLast(1) + ac
        val policy = RemoteControlConversationPolicy()
        val settings = mapOf(
            "エアコンをつけて" to DirectRemoteAcSettings(start = true),
            "エアコンの電源をオンにして" to DirectRemoteAcSettings(start = true),
            "エアコンを16度にして" to DirectRemoteAcSettings(temperatureC = 16.0),
            "エアコンの設定温度を２８℃に設定して" to DirectRemoteAcSettings(temperatureC = 28.0),
            "エアコンの風量を静かにして" to DirectRemoteAcSettings(fan = ToshibaAcFan.QUIET),
            "エアコンの風量を３段階目にして" to DirectRemoteAcSettings(fan = ToshibaAcFan.MEDIUM),
            "ラミィ、エアコン、風を2段階目にしてください" to DirectRemoteAcSettings(fan = ToshibaAcFan.LOW),
            "エアコンの温度を27度、風量を微風にして" to DirectRemoteAcSettings(temperatureC = 27.0, fan = ToshibaAcFan.LOW),
            "エアコンの温度を上げて" to DirectRemoteAcSettings(temperatureStepHalfDegrees = 2),
            "エアコンの温度を1段下げて" to DirectRemoteAcSettings(temperatureStepHalfDegrees = -2),
            "エアコンの温度を1℃上げて" to DirectRemoteAcSettings(temperatureStepHalfDegrees = 2),
            "エアコン、温度をもう少し下げて" to DirectRemoteAcSettings(temperatureStepHalfDegrees = -2),
        )
        for ((command, expected) in settings) {
            val route = policy.route(command, devices, nowMs = 1_000)
            assertTrue(command, route is RemoteControlConversationRoute.Operation)
            route as RemoteControlConversationRoute.Operation
            assertEquals(command, DirectRemoteAcMode(ac.id, ac.revision, mode = null, settings = expected), route.directAcMode)
        }
        val combined = mapOf(
            "ラミィ、エアコンを冷房26.5℃、風量自動で運転してください" to
                (ToshibaAcMode.COOL to DirectRemoteAcSettings(temperatureC = 26.5, fan = ToshibaAcFan.AUTO, start = true)),
            "エアコンを暖房風量強で運転して" to
                (ToshibaAcMode.HEAT to DirectRemoteAcSettings(fan = ToshibaAcFan.HIGH, start = true)),
            "エアコンを暖房で温度を27度にして" to
                (ToshibaAcMode.HEAT to DirectRemoteAcSettings(temperatureC = 27.0, start = true)),
            "エアコン、暖房27度で微風でお願い" to
                (ToshibaAcMode.HEAT to DirectRemoteAcSettings(temperatureC = 27.0, fan = ToshibaAcFan.LOW, start = true)),
        )
        for ((command, expected) in combined) {
            val route = policy.route(command, devices, nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(command, DirectRemoteAcMode(ac.id, ac.revision, mode = expected.first, settings = expected.second), route.directAcMode)
        }
        val bedroom = ac.copy(id = "bedroom-ac", name = "寝室エアコン", revision = "bedroom")
        val ambiguous = policy.route("エアコンをつけて", devices + bedroom, nowMs = 1_000) as RemoteControlConversationRoute.Reply
        assertTrue(ambiguous.message.contains("1台に特定できません"))
    }

    @Test fun liveFanCommandsUseTypedSettingsWithOrWithoutACloudLinkAndPreserveTheOriginalRequest() {
        for (linked in listOf(false, true)) {
            val ac = catalog.last().copy(supportsAcState = true, typedAcCapabilities = RemoteControlAcCapabilities(true, null, cloudLinked = linked))
            val policy = RemoteControlConversationPolicy()
            for ((text, fan) in mapOf("エアコン風量台にして。" to ToshibaAcFan.HIGH,
                "エアコンの風量を大にして" to ToshibaAcFan.HIGH, "エアコンの風量を小にして" to ToshibaAcFan.LOW,
                "エアコンの風量を中にして" to ToshibaAcFan.MEDIUM)) {
                assertTrue(text, policy.canRouteWithoutChatModel(text, listOf(ac)))
                val route = policy.routeLiveRemoteControl(text, listOf(ac), 1_000) as RemoteControlConversationRoute.Operation
                assertEquals(text, route.originalCommand)
                assertEquals(DirectRemoteAcSettings(fan = fan), route.directAcMode?.settings)
            }
            val step = policy.routeLiveRemoteControl("エアコンの風量を大きくして", listOf(ac), 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(1, step.directAcMode?.settings?.fanStep)
        }
    }

    @Test fun anUnknownOrUnspecifiedFanSettingCannotFallThroughToAnImageModelClaimingSuccess() {
        val ac = catalog.last().copy(supportsAcState = true, typedAcCapabilities = RemoteControlAcCapabilities(true, null))
        val policy = RemoteControlConversationPolicy()
        for (text in listOf("エアコン風量を不明にして", "エアコン風量を調整して", "エアコンの風量を変えて")) {
            val route = policy.routeLiveRemoteControl(text, listOf(ac), 1_000) as RemoteControlConversationRoute.Reply
            assertTrue(text, route.message.contains("送信は行っていません"))
        }
        for (text in listOf("エアコン風量台にしないで", "『エアコン風量台にして』を翻訳して", "エアコンの風量は大ですか？"))
            assertEquals(text, RemoteControlConversationRoute.Chat, policy.routeLiveRemoteControl(text, listOf(ac), 1_000))
    }

    @Test fun trailingSpeechAfterACompleteAcRequestProducesANoSendReplyWithoutAModel() {
        val policy = RemoteControlConversationPolicy()
        for (text in listOf("エアコン暖房27度にしてこれ。", "エアコンの風量を静かにして。テレビの別の声が混ざりました。",
            "エアコンをオンにして、背景の音声が続いていますか？")) {
            val route = policy.route(text, catalog, nowMs = 1_000)
            assertTrue(text, route is RemoteControlConversationRoute.Reply)
            assertTrue((route as RemoteControlConversationRoute.Reply).message.contains("送信は行っていません"))
            assertTrue(policy.canRouteWithoutChatModel(text, catalog))
        }
    }

    @Test fun quotedReportedAndNegativeAcRequestsStillRemainOrdinaryConversation() {
        val policy = RemoteControlConversationPolicy()
        for (text in listOf("「エアコンオンにして」を翻訳して", "エアコンオンにしないで", "エアコンオンにしてと言われた",
            "エアコンをオンにしてもいい？", "エアコンオンにしてほしくない", "エアコンをオンにしている",
            "エアコンをオンにしていた", "エアコンをオンにしてあります")) {
            assertEquals(text, RemoteControlConversationRoute.Chat, policy.route(text, catalog, nowMs = 1_000))
        }
    }

    @Test fun linkedAcUnderstandsNamedFanSettingsWithoutGuessingAnUnspecifiedSetting() {
        val ac = catalog.last().copy(supportsAcState = true, typedAcCapabilities = RemoteControlAcCapabilities(true, null, cloudLinked = true))
        val policy = RemoteControlConversationPolicy()
        val fanCommands = mapOf(
            "エアコン微風にして" to ToshibaAcFan.LOW,
            "エアコン、微風でお願いします" to ToshibaAcFan.LOW,
            "エアコンの風量を最強にしてもらえますか？" to ToshibaAcFan.POWERFUL,
            "エアコンを弱風にして" to ToshibaAcFan.MEDIUM,
            "エアコンを強風にして" to ToshibaAcFan.HIGH,
            "エアコンの風を自動にして" to ToshibaAcFan.AUTO,
        )
        for ((command, fan) in fanCommands) {
            val route = policy.route(command, listOf(ac), nowMs = 1_000)
            assertTrue(command, route is RemoteControlConversationRoute.Operation)
            route as RemoteControlConversationRoute.Operation
            assertEquals(command, DirectRemoteAcMode(ac.id, ac.revision, null, DirectRemoteAcSettings(fan = fan)), route.directAcMode)
        }
        val mode = policy.route("エアコン自動にして", listOf(ac), nowMs = 1_000) as RemoteControlConversationRoute.Operation
        assertEquals(DirectRemoteAcMode(ac.id, ac.revision, ToshibaAcMode.AUTO), mode.directAcMode)
        val named = ac.copy(id = "bedroom", name = "寝室エアコン")
        val namedRoute = policy.route("寝室エアコン微風にして", listOf(ac, named), nowMs = 1_000) as RemoteControlConversationRoute.Operation
        assertEquals(named.id, namedRoute.directAcMode?.deviceId)
        val ambiguous = policy.route("エアコン微風にして", listOf(ac, named), nowMs = 1_000) as RemoteControlConversationRoute.Reply
        assertTrue(ambiguous.message.contains("1台に特定できません"))
        for (command in listOf("エアコン3にして", "エアコン弱めて", "エアコン涼しくして",
                "エアコン微風にして、それから消して", "エアコンをつけてから風向を変えて",
                "エアコンとテレビの電源を切って")) {
            val route = policy.route(command, listOf(ac), nowMs = 1_000) as RemoteControlConversationRoute.Reply
            assertTrue(command, route.message.contains("送信は行っていません"))
        }
        val timed = policy.route("エアコンを1時間後に止めて", listOf(ac), nowMs = 1_000)
        assertTrue((timed as RemoteControlConversationRoute.Reply).message.contains("予約は設定していません"))
        for (command in listOf("エアコン微風にしないで", "エアコン微風にしてもいい？", "『エアコン微風にして』を翻訳して")) {
            assertEquals(command, RemoteControlConversationRoute.Chat, policy.route(command, listOf(ac), nowMs = 1_000))
        }
    }

    @Test fun linkedAcWindUsesFixedButtonsAndRejectsUnverifiedPositionsAndStates() {
        val ac = catalog.last().copy(supportsAcState = true, typedAcCapabilities = RemoteControlAcCapabilities(true, null, cloudLinked = true))
        val devices = catalog.dropLast(1) + ac
        val policy = RemoteControlConversationPolicy()
        val buttons = mapOf(
            "エアコンのスイングを切り替えて" to NatureCloudAcFixedButton.SWING,
            "エアコンのスイングボタンを押して" to NatureCloudAcFixedButton.SWING,
            "エアコンの風向を変えて" to NatureCloudAcFixedButton.TILT,
            "エアコンの風向きを一段進めて" to NatureCloudAcFixedButton.TILT,
        )
        for ((command, button) in buttons) {
            val route = policy.route(command, devices, nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(command, DirectRemoteAcMode(ac.id, ac.revision, mode = null, fixedButton = button), route.directAcMode)
        }
        for (command in listOf("エアコンのスイングをオフにして", "エアコンの風向きを上にして")) {
            val reply = policy.route(command, devices, nowMs = 1_000) as RemoteControlConversationRoute.Reply
            assertTrue(command, reply.message.contains("送信は行っていません"))
        }
        for (command in listOf("「エアコンの風向を変えて」を翻訳して", "エアコンのスイングを止めないで")) {
            assertEquals(command, RemoteControlConversationRoute.Chat, policy.route(command, devices, nowMs = 1_000))
        }
    }

    @Test fun naturalAcCommandsAreAvailableWithoutAConversationModel() {
        val ac = catalog.last().copy(supportsAcState = true, typedAcCapabilities = RemoteControlAcCapabilities(true, null, cloudLinked = true))
        val policy = RemoteControlConversationPolicy()
        assertTrue(policy.canRouteWithoutChatModel("ラミィ、じゃあエアコンの風量を最強にして", listOf(ac)))
        assertTrue(policy.canRouteWithoutChatModel("エアコンつけて", listOf(ac)))
        assertTrue(policy.canRouteWithoutChatModel("エアコンの切タイマーを1時間にして", listOf(ac)))
        assertFalse(policy.canRouteWithoutChatModel("エアコンの風量って何？", listOf(ac)))
        assertFalse(policy.canRouteWithoutChatModel("照明を消して", catalog))
        assertEquals(RemoteControlConversationRoute.Chat,
            policy.route("エアコンの風量を最強にして", listOf(ac), hasAttachments = true, nowMs = 1_000))
    }

    @Test fun explanationQuotesHypothesesAndNegationRemainChat() {
        listOf("照明とは何ですか", "照明を消す方法を教えて", "『照明を消して』を翻訳して", "照明を消してと言う例文",
            "もし照明を消したらどうなる", "照明を消さないで", "テレビの電源は入れないで",
            "照明の歌を再生して", "照明とテレビの写真を送って", "テレビを送って",
            "テレビについて説明して", "テレビをつけたい", "今日の天気は", "電源を入れて", "寝室",
            "『照明を点灯して』を翻訳して", "照明を消灯しないで", "もし照明を全灯したらどうなる",
            "照明を普段の明るさで点灯してと言う例文").forEach { text ->
            assertEquals(text, RemoteControlConversationRoute.Chat, RemoteControlConversationPolicy().route(text, catalog, nowMs = 1000))
        }
        assertEquals(RemoteControlConversationRoute.Chat,
            RemoteControlConversationPolicy().route("照明を消して", catalog, hasAttachments = true, nowMs = 1000))
        assertEquals(RemoteControlConversationRoute.Chat,
            RemoteControlConversationPolicy().route("電源を入れて", listOf(device("one", "機器1", "その他")), nowMs = 1000))
    }

    @Test fun unknownCategoryRequiresAnExplicitRegisteredNameAndExactRegisteredButtonInstruction() {
        val devices = listOf(device("projector", "プロジェクタ", "その他"))
        assertTrue(RemoteControlConversationPolicy().route("プロジェクタの電源を押して", devices, nowMs = 1000) is RemoteControlConversationRoute.Operation)
        assertTrue(RemoteControlConversationPolicy().route("プロジェクタをいい感じにして", devices, nowMs = 1000) is RemoteControlConversationRoute.Reply)
    }

    @Test fun unsupportedButExplicitApplianceImperativesReturnANoExecutionReplyInsteadOfOrdinaryChat() {
        listOf("照明を虹色にして", "テレビの入力をhdmi2にして", "テレビ音量を20にして", "エアコンを快適にして",
            "照明とテレビをつけて", "照明をつけて、消して", "照明を2回押して",
            "照明を長押しして", "エアコンのタイマーを予約して").forEach { text ->
            val route = RemoteControlConversationPolicy().route(text, catalog, nowMs = 1000)
            assertTrue(text, route is RemoteControlConversationRoute.Reply)
            val message = (route as RemoteControlConversationRoute.Reply).message
            if (text.startsWith("テレビ")) {
                assertTrue(message.contains("登録したテレビと操作を1つ"))
                assertTrue(message.contains("送信は行っていません"))
            } else {
                assertTrue(message.contains("実行していません"))
                assertTrue(message.contains("家電名と登録した操作を1つ"))
            }
        }
        val policy = RemoteControlConversationPolicy()
        val original = policy.route("照明を消灯して", catalog, nowMs = 1000) as RemoteControlConversationRoute.Operation
        policy.rememberQuestion(original, "どの照明ですか？", catalog, 1100)
        assertTrue(policy.route("照明を虹色にして", catalog, nowMs = 1200) is RemoteControlConversationRoute.Reply)
        assertEquals(RemoteControlConversationRoute.Chat, policy.route("寝室", catalog, nowMs = 1300))
        listOf("『照明を虹色にして』を翻訳して", "照明を虹色にしないで", "もし照明を虹色にしたらどうなる", "照明を虹色にする方法を教えて").forEach { text ->
            assertEquals(text, RemoteControlConversationRoute.Chat, RemoteControlConversationPolicy().route(text, catalog, nowMs = 1000))
        }
    }

    @Test fun televisionPowerRequestsKeepDirectionSeparateFromTheOneVerifiedToggleButton() {
        val tv = catalog[2].withSonyButtons(SonyTvOperation.POWER)
        val policy = RemoteControlConversationPolicy()
        for ((text, expected) in listOf(
            "テレビをオフにして" to RemoteTvPowerRequest.OFF,
            "TVをオフにして" to RemoteTvPowerRequest.OFF,
            "ＴＶの電源をＯＦＦにしてください。" to RemoteTvPowerRequest.OFF,
            "ラミィ、ちょっと、ブラビアを消してくれますか？" to RemoteTvPowerRequest.OFF,
            "BRAVIAの電源を落として" to RemoteTvPowerRequest.OFF,
            "テレビの電源を入れて" to RemoteTvPowerRequest.ON,
            "テレビをオンにしてもらえますか？" to RemoteTvPowerRequest.ON,
            "テレビの電源ボタンを押して" to RemoteTvPowerRequest.TOGGLE,
        )) {
            assertTrue(text, policy.canRouteWithoutChatModel(text, listOf(tv)))
            val route = policy.route(text, listOf(tv), nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(text, DirectRemoteTvButton(tv.id, tv.revision, SonyTvOperation.POWER.name, expected), route.directTvButton)
            assertEquals(text, expected, remoteTvPowerRequest(route.originalCommand, tv))
        }
        assertFalse(remoteControlOperationMatchesRequest("テレビの電源を入れて", tv, tv.actions.single(), null))
        val renamedAction = tv.actions.single().copy(name = "電源を落として")
        assertFalse(remoteControlOperationMatchesRequest(
            "テレビの電源を落として", tv.copy(actions = listOf(renamedAction)), renamedAction, null,
        ))
        assertNull(remoteTvPowerRequest("電源を切って", tv))
    }

    @Test fun televisionPowerRequiresOneSendableVerifiedCurrentActionAndAnUnambiguousDevice() {
        val tv = catalog[2].withSonyButtons(SonyTvOperation.POWER)
        val button = tv.actions.single()
        val bedroom = tv.copy(id = "bedroom-tv", name = "寝室テレビ")
        val legacy = catalog[2]
        val policy = RemoteControlConversationPolicy()
        val nonToggle = button.copy(semantic = button.semantic.copy(kind = RemoteControlSemanticKind.COMMAND))
        for (devices in listOf(
            emptyList(), listOf(tv, bedroom), listOf(legacy), listOf(tv.copy(actions = listOf(button.copy(canSend = false)))),
            listOf(tv.copy(actions = listOf(button.copy(deviceRevision = "stale")))),
            listOf(tv.copy(actions = listOf(button, button.copy(id = "same-power")))),
            listOf(tv.copy(actions = listOf(nonToggle))),
        )) {
            assertTrue(policy.canRouteWithoutChatModel("テレビをオフにして", devices))
            val route = policy.route("テレビをオフにして", devices, nowMs = 1_000) as RemoteControlConversationRoute.Reply
            assertTrue(route.message.contains("テレビ"))
            assertTrue(route.message.contains("送信は行っていません"))
        }
        val named = policy.route("寝室テレビをオフにして", listOf(tv, bedroom), nowMs = 1_000) as RemoteControlConversationRoute.Operation
        assertEquals(bedroom.id, named.directTvButton?.deviceId)
        val explicitLearned = policy.route("テレビの電源ボタンを押して", listOf(legacy), nowMs = 1_000) as RemoteControlConversationRoute.Operation
        assertNull(explicitLearned.directTvButton)
        val unavailable = tv.copy(actions = listOf(button.copy(canSend = false)) + legacy.actions)
        assertTrue(policy.route("テレビの電源ボタンを押して", listOf(unavailable), nowMs = 1_000) is RemoteControlConversationRoute.Reply)
    }

    @Test fun verifiedTelevisionCommandsRouteDirectlyAndKeepSingleImmediateOperationBoundaries() {
        val commands = listOf(
            "テレビの音を小さくして" to SonyTvOperation.VOLUME_DOWN,
            "TVを次のチャンネル" to SonyTvOperation.CHANNEL_UP,
            "TVは左に" to SonyTvOperation.LEFT,
            "テレビを上に移動して" to SonyTvOperation.UP,
            "ラミィ、じゃあ、ブラビアで右に移動してくれますか？" to SonyTvOperation.RIGHT,
            "テレビで番組表を表示して" to SonyTvOperation.GUIDE,
            "テレビのホームを開いて" to SonyTvOperation.HOME,
            "TVを地デジに切り替えて" to SonyTvOperation.TERRESTRIAL_DIGITAL,
        )
        val tv = catalog[2].withSonyButtons(SonyTvOperation.POWER, *commands.map { it.second }.toTypedArray())
        val policy = RemoteControlConversationPolicy()
        for ((text, button) in commands) {
            assertTrue(text, policy.canRouteWithoutChatModel(text, listOf(tv)))
            val route = policy.route(text, listOf(tv), nowMs = 1_000) as RemoteControlConversationRoute.Operation
            assertEquals(text, DirectRemoteTvButton(tv.id, tv.revision, button.name), route.directTvButton)
            assertTrue(text, remoteControlOperationMatchesRequest(text, tv, tv.actions.single { it.id == button.name }, null))
        }
        for (text in listOf("テレビをオフにできる？", "『TVをオフにして』を翻訳して", "テレビの電源を切らないで", "もしテレビをつけたら")) {
            assertFalse(text, policy.canRouteWithoutChatModel(text, listOf(tv)))
            assertEquals(text, RemoteControlConversationRoute.Chat, policy.route(text, listOf(tv), nowMs = 1_000))
        }
        for (text in listOf("30分後にテレビをオフにして", "テレビをオフにして、またつけて", "テレビの音量を2回下げて", "テレビの入力をHDMI2にして")) {
            assertTrue(text, policy.route(text, listOf(tv), nowMs = 1_000) is RemoteControlConversationRoute.Reply)
        }
        assertEquals(RemoteControlConversationRoute.Chat,
            policy.route("テレビをオフにして", listOf(tv), hasAttachments = true, nowMs = 1_000))
    }

    @Test fun schedulesOneVerifiedLightingOffWithTimeBeforeOrAfterTheDevice() {
        val light = schedulableLight()
        val devices = listOf(light, catalog[2])
        val policy = RemoteControlConversationPolicy()
        val expected = RemoteControlConversationRoute.ScheduleLightingOff(light.id, "off", light.revision, 30)
        for (text in listOf(
            "30分後に照明をオフにして", "照明を30分後に消して", "照明を30分後に消灯してください",
            "ラミィ、３０分後に、リビング照明を消灯にしてください。", "30分後に照明の電源を切って",
            "30分後に照明を消してくれますか？",
            "30分後に照明を消しておいて", "照明を30分後にオフにしといて", "30分後に照明を落として",
            "30分たったら照明を消して", "３０分経ったら、リビング照明を消しておいて",
        )) {
            assertTrue(text, policy.canRouteWithoutChatModel(text, devices))
            assertEquals(text, expected, policy.route(text, devices, nowMs = 1_000))
        }
        assertEquals(expected.copy(delayMinutes = 1), policy.route("1分後に照明を消灯", devices, nowMs = 1_000))
        assertEquals(expected.copy(delayMinutes = 1_440), policy.route("1440分後に照明を消灯", devices, nowMs = 1_000))
    }

    @Test fun reservationCancellationRoutesWithoutAModelAndRecognizesAnExplicitRegisteredRoomName() {
        val light = schedulableLight().copy(name = "リビング")
        val policy = RemoteControlConversationPolicy()
        val command = "リビングの点灯予約を止めて"
        assertTrue(policy.canRouteWithoutChatModel(command, listOf(light)))
        assertEquals(RemoteControlConversationRoute.Timer(ChatTimerRequest.CancelLighting(ScheduledLightingOperation.ON, "リビング")),
            policy.route(command, listOf(light), nowMs = 1000))
        val attached = policy.route(command, listOf(light), hasAttachments = true, nowMs = 1000)
        assertTrue((attached as RemoteControlConversationRoute.Timer).request is ChatTimerRequest.Invalid)
    }

    @Test fun theReportedTimedOnCommandAndFullOnResolveOnlyTheirMatchingVerifiedButtons() {
        val base = schedulableLight()
        val off = base.actions.first()
        val on = off.copy(id = "on", semantic = off.semantic.copy(label = "点灯・普段 / CH1"))
        val full = off.copy(id = "full", semantic = off.semantic.copy(label = "全灯 / CH1"))
        val light = base.copy(actions = listOf(off, on, full))
        val policy = RemoteControlConversationPolicy()
        val expected = RemoteControlConversationRoute.ScheduleLightingOff(light.id, "on", light.revision, 10, ScheduledLightingOperation.ON)
        for (text in listOf("10分後に照明を点灯にして", "10分後に電気をつけてください", "照明を10分後にオンにして",
            "１０分後に照明の電源を入れて", "10分たったら照明を点灯しておいて")) {
            assertEquals(text, expected, policy.route(text, listOf(light), nowMs = 1000))
            assertTrue(policy.canRouteWithoutChatModel(text, listOf(light)))
        }
        assertEquals(expected.copy(actionId = "full", operation = ScheduledLightingOperation.FULL_ON),
            policy.route("10分後に照明を全灯にして", listOf(light), nowMs = 1000))
        for (missing in listOf(light.copy(actions = listOf(off)), light.copy(actions = listOf(off, on.copy(signalSource = IrSignalSource.LEARNED))),
            light.copy(actions = listOf(on, on.copy(id = "other"))), light.copy(actions = listOf(on.copy(canSend = false))))) {
            assertTrue(policy.route("10分後に照明を点灯にして", listOf(missing), nowMs = 1000) is RemoteControlConversationRoute.Reply)
        }
        for (text in listOf("10分後に照明をつけないで", "『10分後に照明を点灯にして』を翻訳して", "10分後に照明をつける方法を教えて"))
            assertEquals(text, RemoteControlConversationRoute.Chat, policy.route(text, listOf(light), nowMs = 1000))
    }

    @Test fun reportedClockTimeAndExplicitTomorrowResolveToADateWithoutInference() {
        val base = schedulableLight()
        val off = base.actions.first()
        val onAction = off.copy(id = "on", semantic = off.semantic.copy(label = "点灯・普段 / CH1"))
        val light = base.copy(actions = listOf(off, onAction))
        val policy = RemoteControlConversationPolicy(timeZone = { java.time.ZoneId.of("Asia/Tokyo") })
        fun at(value: String) = java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli()
        val now = at("2026-11-29T20:49:00+09:00")
        val on = RemoteControlConversationRoute.ScheduleLightingOff(light.id, "on", light.revision, 0,
            ScheduledLightingOperation.ON, at("2026-11-29T21:00:00+09:00"))
        for (text in listOf("9時に照明を点灯にして。", "２１：００に照明を点灯にして", "照明を午後9時につけて", "今夜9時に点灯して")) {
            assertEquals(text, on, policy.route(text, listOf(light), nowMs = now))
            assertTrue(policy.canRouteWithoutChatModel(text, listOf(light)))
        }
        val tomorrow = on.copy(actionId = "off", operation = ScheduledLightingOperation.OFF, atEpochMs = at("2026-11-30T07:00:00+09:00"))
        for (text in listOf("明日の朝7時に照明を消灯して", "明日の午前7時に照明を消して", "明日の朝7時に消灯して"))
            assertEquals(text, tomorrow, policy.route(text, listOf(light), nowMs = now))
        assertEquals(on.copy(delayMinutes = 60, operation = ScheduledLightingOperation.OFF, actionId = "off", atEpochMs = null),
            policy.route("1時間後に照明を消して", listOf(light), nowMs = now))
        for (text in listOf("今日の午前9時に照明を消して", "25時に照明を消して", "21時80分に照明を消して", "毎日21時に照明を消して"))
            assertTrue(text, policy.route(text, listOf(light), nowMs = now) is RemoteControlConversationRoute.Reply)
    }

    @Test fun unsupportedTimedCommandsNeverReachTheConversationModelOrAnImmediateOperation() {
        val policy = RemoteControlConversationPolicy()
        val devices = listOf(schedulableLight()) + catalog.takeLast(2)
        val commands = listOf(
            "0分後に照明を消灯して", "1441分後に照明を消灯して", "約30分後に照明を消灯して", "30.5分後に照明を消灯して",
            "明日の朝7時に照明をつけて", "あと30分で照明をオフにして",
            "30分後に照明を全灯にして", "30分後にテレビをオフにして", "照明を30分後に消してテレビをつけて",
            "30分後に寝室の照明をオフにして", "照明を10分後に消して、20分後に全灯にして",
            "30分たったらテレビを落として", "30分たったら30分後に照明を消して", "30分後に寝室の照明を落として",
        )
        for (text in commands) {
            assertTrue(text, policy.canRouteWithoutChatModel(text, devices))
            val route = policy.route(text, devices, nowMs = 1_000)
            assertTrue(text, route is RemoteControlConversationRoute.Reply)
            assertTrue(text, (route as RemoteControlConversationRoute.Reply).message.contains("予約は設定していません"))
        }
    }

    @Test fun aLightingReservationRequiresUnambiguousDeviceAndCurrentVerifiedOffButton() {
        val policy = RemoteControlConversationPolicy()
        val light = schedulableLight()
        val bedroom = catalog[1]
        val command = "30分後に照明をオフにして"
        val ambiguous = policy.route(command, listOf(light, bedroom), nowMs = 1_000)
        assertTrue((ambiguous as RemoteControlConversationRoute.Reply).message.contains("照明を1台に特定できません"))
        assertEquals(
            RemoteControlConversationRoute.ScheduleLightingOff(light.id, "off", light.revision, 30),
            policy.route("30分後にリビング照明をオフにして", listOf(light, bedroom), nowMs = 1_000),
        )
        val off = light.actions.first()
        val invalid = listOf(
            light.copy(actions = emptyList()),
            light.copy(actions = listOf(off.copy(canSend = false))),
            light.copy(actions = listOf(off.copy(deviceRevision = "old"))),
            light.copy(actions = listOf(off.copy(signalSource = IrSignalSource.LEARNED))),
            light.copy(actions = listOf(off.copy(semantic = RemoteControlSemantic(RemoteControlSemanticKind.TOGGLE, "おやすみ30分 / CH1")))),
            light.copy(actions = listOf(off, off.copy(id = "second", semantic = off.semantic.copy(label = "消灯 / CH2")))),
        )
        for (device in invalid) {
            val route = policy.route(command, listOf(device), nowMs = 1_000)
            assertTrue((route as RemoteControlConversationRoute.Reply).message.contains("予約は設定していません"))
        }
    }

    @Test fun timedDescriptionsQuotesNegationsAndAttachmentsNeverScheduleAnAppliance() {
        val devices = listOf(schedulableLight())
        val policy = RemoteControlConversationPolicy()
        val phrases = listOf(
            "『30分後に照明をオフにして』を翻訳して", "もし30分後に照明を消したらどうなる",
            "30分後に照明を消さないで", "30分後に照明を消す方法を教えて",
            "30分後に照明を消せますか？", "30分後に照明を消すことはできますか？",
            "もし30分たったら照明を消して", "30分たったら照明を消したらどうなる", "30分たったら照明を落とさないで",
        )
        for (phrase in phrases) {
            assertEquals(phrase, RemoteControlConversationRoute.Chat, policy.route(phrase, devices, nowMs = 1_000))
        }
        assertEquals(RemoteControlConversationRoute.Chat,
            policy.route("30分後に照明をオフにして", devices, hasAttachments = true, nowMs = 1_000))
    }

    @Test fun oneUnmatchedClosingQuoteGetsATypoReplyWithoutExecutingOrAcceptingGenuineQuotations() {
        listOf("照明を全灯にして」", "ラミィ、照明を消灯にして』").forEach { text ->
            val route = RemoteControlConversationPolicy().route(text, catalog, nowMs = 1000)
            assertTrue(text, route is RemoteControlConversationRoute.Reply)
            assertTrue((route as RemoteControlConversationRoute.Reply).message.contains("閉じ括弧を外して"))
            assertTrue(route.message.contains("実行していません"))
        }
        listOf("「照明を全灯にして」", "『照明を消灯にして』", "もし照明を全灯にしたら」").forEach { text ->
            assertEquals(text, RemoteControlConversationRoute.Chat, RemoteControlConversationPolicy().route(text, catalog, nowMs = 1000))
        }
    }

    @Test fun typedQuestionAllowsOnlyALimitedReplyAndConsumesPendingBeforeExecution() {
        val policy = RemoteControlConversationPolicy()
        val initial = policy.route("照明を全灯にして", catalog, nowMs = 1000) as RemoteControlConversationRoute.Operation
        policy.rememberQuestion(initial, "どの照明ですか？", catalog, 1000)
        val reply = policy.route("寝室", catalog, nowMs = 2000) as RemoteControlConversationRoute.Operation
        assertEquals("照明を全灯にして", reply.originalCommand)
        assertEquals(listOf("寝室照明"), reply.replies)
        assertTrue(reply.command.contains("補足: 寝室照明"))
        assertTrue(reply.command.contains("確認: どの照明ですか？"))
        assertEquals(catalog.associate { it.id to it.revision }, reply.expectedCatalog)
        // A completed/failed operation cannot be replayed by another bare confirmation.
        assertEquals(RemoteControlConversationRoute.Chat, policy.route("はい", catalog, nowMs = 2100))
    }

    @Test fun mentioningADeviceWithinAClarificationDoesNotSelectIt() {
        for (text in listOf("寝室照明は違います", "寝室照明以外", "寝室照明とリビング照明")) {
            val policy = RemoteControlConversationPolicy()
            val initial = policy.route("照明を全灯にして", catalog, nowMs = 1000) as RemoteControlConversationRoute.Operation
            policy.rememberQuestion(initial, "どの照明ですか？", catalog, 1000)

            val reply = policy.route(text, catalog, nowMs = 1500) as RemoteControlConversationRoute.Reply
            assertTrue(text, reply.message.contains("送信は行っていません"))
            assertEquals(text, RemoteControlConversationRoute.Chat, policy.route("寝室照明", catalog, nowMs = 2000))
        }
    }

    @Test fun confirmationRequiresAPendingTypedQuestionAndNewTopicsClearIt() {
        val policy = RemoteControlConversationPolicy()
        val initial = policy.route("照明を点灯して", catalog, nowMs = 1000) as RemoteControlConversationRoute.Operation
        assertEquals(RemoteControlConversationRoute.Chat, policy.route("はい", catalog, nowMs = 1100))
        policy.rememberQuestion(initial, "送信しますか？", catalog, 1200) // Old issued operation was cleared.
        assertEquals(RemoteControlConversationRoute.Chat, policy.route("はい", catalog, nowMs = 1300))
        val next = policy.route("照明を点灯して", catalog, nowMs = 1400) as RemoteControlConversationRoute.Operation
        policy.rememberQuestion(next, "送信しますか？", catalog, 1500)
        assertTrue(policy.route("はい", catalog, nowMs = 1600) is RemoteControlConversationRoute.Operation)
        val other = policy.route("照明を消して", catalog, nowMs = 1700) as RemoteControlConversationRoute.Operation
        policy.rememberQuestion(other, "どの照明ですか？", catalog, 1800)
        assertEquals(RemoteControlConversationRoute.Chat, policy.route("今日は暑いですね", catalog, nowMs = 1900))
        assertEquals(RemoteControlConversationRoute.Chat, policy.route("寝室", catalog, nowMs = 2000))
    }

    @Test fun cancelExpiryAndAnyCatalogRevisionChangeNeverBecomeAWrite() {
        fun pending(): RemoteControlConversationPolicy = RemoteControlConversationPolicy().also { policy ->
            val route = policy.route("照明を消して", catalog, nowMs = 1000) as RemoteControlConversationRoute.Operation
            policy.rememberQuestion(route, "どの照明ですか？", catalog, 1000)
        }
        val cancelled = pending()
        assertTrue(cancelled.route("いいえ", catalog, nowMs = 1500) is RemoteControlConversationRoute.Reply)
        assertEquals(RemoteControlConversationRoute.Chat, cancelled.route("寝室", catalog, nowMs = 1600))
        val expired = pending()
        assertTrue((expired.route("寝室", catalog, nowMs = 181_000) as RemoteControlConversationRoute.Reply).message.contains("期限切れ"))
        val changed = catalog.map { if (it.id == "tv") it.copy(revision = "different") else it }
        assertTrue((pending().route("寝室", changed, nowMs = 1500) as RemoteControlConversationRoute.Reply).message.contains("変わりました"))
        assertTrue(pending().route("寝室", catalog + device("new", "新しい家電", "その他"), nowMs = 1500) is RemoteControlConversationRoute.Reply)
    }

    @Test fun continuationsKeepTheOriginalDeadlineAndHaveABoundedReplyCount() {
        val policy = RemoteControlConversationPolicy()
        var route = policy.route("エアコンを冷房にして", catalog, nowMs = 1000) as RemoteControlConversationRoute.Operation
        policy.rememberQuestion(route, "温度は？", catalog, 1000)
        listOf("26.5度", "風量自動", "はい").forEachIndexed { index, answer ->
            route = policy.route(answer, catalog, nowMs = 2000L + index) as RemoteControlConversationRoute.Operation
            policy.rememberQuestion(route, "補足は？", catalog, 3000L + index)
        }
        assertEquals(3, route.replies.size)
        assertTrue((policy.route("はい", catalog, nowMs = 4000) as RemoteControlConversationRoute.Reply).message.contains("上限"))
        val deadline = RemoteControlConversationPolicy()
        val first = deadline.route("エアコンを冷房にして", catalog, nowMs = 1000) as RemoteControlConversationRoute.Operation
        deadline.rememberQuestion(first, "温度は？", catalog, 1000)
        val continued = deadline.route("26.5度", catalog, nowMs = 180_000) as RemoteControlConversationRoute.Operation
        deadline.rememberQuestion(continued, "風量は？", catalog, 180_001)
        assertTrue((deadline.route("風量自動", catalog, nowMs = 181_000) as RemoteControlConversationRoute.Reply).message.contains("期限切れ"))
    }

    @Test fun ambiguousPartialNamesDoNotChooseADeviceAndNewCommandsDiscardOldClarification() {
        val devices = catalog + device("bedroom-tv", "寝室テレビ", "テレビ").withSonyButtons(SonyTvOperation.POWER)
        val policy = RemoteControlConversationPolicy()
        val first = policy.route("照明を全灯にして", devices, nowMs = 1000) as RemoteControlConversationRoute.Operation
        policy.rememberQuestion(first, "どの照明ですか？", devices, 1000)
        assertTrue(policy.route("寝室", devices, nowMs = 1500) is RemoteControlConversationRoute.Reply)
        val fresh = policy.route("寝室テレビの電源を切って", devices, nowMs = 2000) as RemoteControlConversationRoute.Operation
        assertTrue(fresh.replies.isEmpty())
        assertEquals(devices.associate { it.id to it.revision }, fresh.expectedCatalog)
        policy.rememberQuestion(first, "古い質問", devices, 2100)
        assertEquals(RemoteControlConversationRoute.Chat, policy.route("寝室", devices, nowMs = 2200))
    }

    @Test fun affirmativeContinuationIncludesOnlyTheCurrentTypedQuestionAndCannotReviveACompletedRequest() {
        val policy = RemoteControlConversationPolicy()
        val original = policy.route("エアコンを冷房にして", catalog, nowMs = 1000) as RemoteControlConversationRoute.Operation
        policy.rememberQuestion(original, "温度は何度ですか？", catalog, 1000)
        val first = policy.route("26.5度", catalog, nowMs = 2000) as RemoteControlConversationRoute.Operation
        policy.rememberQuestion(first, "風量は自動でよいですか？", catalog, 2000)
        val confirmed = policy.route("はい", catalog, nowMs = 3000) as RemoteControlConversationRoute.Operation
        assertTrue(confirmed.command.contains("確認: 風量は自動でよいですか？"))
        assertFalse(confirmed.command.contains("温度は何度ですか？"))
        assertTrue(confirmed.command.contains("補足: 26.5度 / はい"))
        assertEquals(original.originalCommand, confirmed.originalCommand)
        assertEquals(original.expectedCatalog, confirmed.expectedCatalog)
        assertEquals(RemoteControlConversationRoute.Chat, policy.route("はい", catalog, nowMs = 4000))
    }

    @Test fun layaRecoveryUsesVerifiedTypedRoutesAndKeepsTheRawRequestForRevalidation() {
        val base = schedulableLight()
        val on = base.actions.first().copy(id = "on", semantic = RemoteControlSemantic(RemoteControlSemanticKind.COMMAND, "点灯・普段 / CH1"))
        val light = base.copy(actions = base.actions + on)
        val raw = "リビング照明を転倒して"
        val policy = RemoteControlConversationPolicy()
        assertTrue(policy.canRouteWithoutChatModel(raw, listOf(light)))
        val route = policy.route(raw, listOf(light), nowMs = 1000) as RemoteControlConversationRoute.Operation
        assertEquals(raw, route.originalCommand)
        assertEquals("リビング照明を点灯して", route.userIntent)
        assertEquals(DirectLightingButton(light.id, light.revision, on.id), route.directLightingButton)
        assertEquals(route.directLightingButton, (policy.routeLiveRemoteControl(raw, listOf(light), 1001)
            as RemoteControlConversationRoute.Operation).directLightingButton)
        assertEquals(route.userIntent, layaApplianceClassifierText(raw, listOf(light)))
        assertTrue(policy.route(raw, listOf(light), hasAttachments = true, nowMs = 1002) is RemoteControlConversationRoute.Chat)
        for (devices in listOf(listOf(light.copy(actions = base.actions)),
            listOf(light.copy(actions = light.actions + on.copy(id = "duplicate"))),
            listOf(light, light.copy(id = "other", name = "別の照明")))) {
            assertTrue(policy.route("照明を転倒して", devices, nowMs = 1000) is RemoteControlConversationRoute.Reply)
        }
        val tv = catalog[2].withSonyButtons(SonyTvOperation.POWER)
        val tvRoute = policy.route("テレビのスイッチを切って", listOf(tv), nowMs = 1000) as RemoteControlConversationRoute.Operation
        assertEquals(RemoteTvPowerRequest.OFF, tvRoute.directTvButton?.powerRequest)
        assertEquals("テレビをオフにして", tvRoute.userIntent)
        assertEquals("テレビのスイッチを切って", tvRoute.originalCommand)
        assertTrue(policy.route("テレビのスイッチを切って", listOf(catalog[2]), nowMs = 1000) is RemoteControlConversationRoute.Reply)
        assertTrue(policy.route("照明のスイッチを切って", listOf(tv.copy(name = "照明")), nowMs = 1000) is RemoteControlConversationRoute.Reply)
        assertTrue(policy.route("テレビのスイッチを切って", listOf(light.copy(name = "テレビ")), nowMs = 1000) is RemoteControlConversationRoute.Reply)
        assertTrue(policy.route("ライトのスイッチを切って", listOf(light.copy(name = "ライト")), nowMs = 1000) is RemoteControlConversationRoute.Reply)
        for (text in listOf("照明を転倒しないで", "照明を転倒して？", "照明を転倒してから消して", "『照明を転倒して』を翻訳して")) {
            assertFalse(text, policy.route(text, listOf(light), nowMs = 1000) is RemoteControlConversationRoute.Operation)
        }
    }

    @Test fun recoveredRouteCannotBeReplacedByDifferentModelTargetOrOperation() {
        val base = schedulableLight()
        val on = base.actions.first().copy(id = "on", semantic = RemoteControlSemantic(RemoteControlSemanticKind.COMMAND, "点灯・普段 / CH1"))
        val light = base.copy(actions = base.actions + on)
        val devices = listOf(light)
        val raw = "電気を転倒して"
        val route = RemoteControlConversationPolicy().route(raw, devices, nowMs = 1000) as RemoteControlConversationRoute.Operation
        assertEquals(true, layaRecoveredRouteMatches(route, devices, 1001))
        assertEquals("照明を点灯して", route.userIntent)
        assertEquals(false, layaRecoveredRouteMatches(route.copy(userIntent = "照明を消灯して"), devices, 1001))
        assertEquals(false, layaRecoveredRouteMatches(route.copy(directLightingButton =
            requireNotNull(route.directLightingButton).copy(actionId = "off")), devices, 1001))
        assertEquals(false, layaRecoveredRouteMatches(route.copy(directLightingButton = null), devices, 1001))
        assertEquals(false, layaRecoveredRouteMatches(route, listOf(light.copy(revision = "changed")), 1001))
        assertEquals(false, layaRecoveredRouteMatches(route, devices + light.copy(id = "other"), 1001))
        val tv = catalog[2].withSonyButtons(SonyTvOperation.POWER)
        val tvRoute = RemoteControlConversationPolicy().route("テレビをつけといて", listOf(tv), nowMs = 1000)
            as RemoteControlConversationRoute.Operation
        assertEquals(RemoteTvPowerRequest.ON, tvRoute.directTvButton?.powerRequest)
        assertEquals(true, layaRecoveredRouteMatches(tvRoute, listOf(tv), 1001))
        assertEquals(false, layaRecoveredRouteMatches(tvRoute.copy(directTvButton =
            requireNotNull(tvRoute.directTvButton).copy(powerRequest = RemoteTvPowerRequest.OFF)), listOf(tv), 1001))
    }

    @Test fun localReviewOnlyOffersTwoVerifiedDirectionsForAnExplicitSingleDevice() {
        val tv = catalog[2].withSonyButtons(SonyTvOperation.POWER)
        val raw = "テレビを起動状態にして"
        val policy = RemoteControlConversationPolicy()
        val route = policy.route(raw, listOf(tv), nowMs = 1000) as RemoteControlConversationRoute.Reply
        val review = requireNotNull(route.intentReview)
        assertTrue(policy.canRouteWithoutChatModel(raw, listOf(tv)))
        assertEquals(raw, review.original)
        assertEquals(listOf("テレビをオンにして", "テレビをオフにして"), review.candidates.map { it.command })
        assertTrue(review.candidates.all { it.deviceId == tv.id && it.revision == tv.revision })
        assertEquals(review, (policy.routeLiveRemoteControl(raw, listOf(tv), 1001) as RemoteControlConversationRoute.Reply).intentReview)
        assertEquals("C1", review.select("C1")?.key)
        for (output in listOf("NONE", "C3", "C1 C2", "C1: ON", "{\"candidate\":\"C1\"}", "C1\nC2"))
            assertNull(output, review.select(output))
        assertTrue(review.clarification(review.candidates.first()).contains("改めて入力"))
        assertFalse(policy.route("はい", listOf(tv), nowMs = 1002) is RemoteControlConversationRoute.Operation)
        assertTrue(policy.route("テレビをオンにして", listOf(tv), nowMs = 1003) is RemoteControlConversationRoute.Operation)
        for (text in listOf("テレビを起動状態にしないで", "テレビを起動状態にして？", "テレビを起動状態にしてから消して",
            "テレビを3回起動状態にして", "テレビを明日オンにして", "テレビと照明を起動状態にして", "『テレビを起動状態にして』")) {
            val rejected = policy.route(text, listOf(tv), nowMs = 1000)
            assertNull(text, (rejected as? RemoteControlConversationRoute.Reply)?.intentReview)
        }
        for (devices in listOf(emptyList(), listOf(tv.copy(actions = emptyList())), listOf(tv, tv.copy(id = "other", name = "寝室テレビ"))))
            assertNull((policy.route(raw, devices, nowMs = 1000) as? RemoteControlConversationRoute.Reply)?.intentReview)
        assertTrue(policy.route(raw, listOf(tv), hasAttachments = true, nowMs = 1000) is RemoteControlConversationRoute.Chat)
    }

    private fun schedulableLight(): RemoteControlDeviceInfo {
        val light = catalog.first()
        val off = RemoteControlActionInfo("off", "学習時の表示名", "学習時の表示名", light.revision, true, null,
            RemoteControlSemantic(RemoteControlSemanticKind.COMMAND, "消灯 / CH1"), false, IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        return light.copy(remoteModelId = RemoteModel.PANASONIC_HK9488.id, actions = listOf(off, light.actions.first().copy(name = "消灯")))
    }

    private fun RemoteControlDeviceInfo.withSonyButtons(vararg buttons: SonyTvOperation) = copy(actions = buttons.map { button ->
        val kind = if (button == SonyTvOperation.POWER) RemoteControlSemanticKind.TOGGLE else RemoteControlSemanticKind.COMMAND
        RemoteControlActionInfo(button.name, button.displayName, button.displayName, revision, true, null,
            RemoteControlSemantic(kind, button.displayName), false, IrSignalSource.SONY_TV_COMPATIBLE)
    })

    private fun device(id: String, name: String, category: String) = RemoteControlDeviceInfo(id, name, category, null, "revision-$id",
        listOf(RemoteControlActionInfo("power-$id", "電源", "電源", "revision-$id", true, null,
            RemoteControlSemantic(RemoteControlSemanticKind.UNKNOWN), false)), false)
}
