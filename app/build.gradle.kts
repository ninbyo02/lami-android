import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile
import com.android.build.api.variant.BuildConfigField
import com.android.build.api.artifact.SingleArtifact
import org.gradle.api.artifacts.ArtifactCollection
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.room)
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    id("kotlin-parcelize")
}

if (providers.gradleProperty("lami.emulatorChatSmoke").orNull == "true") {
    layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("emulator-chat-smoke/app"))
}

abstract class StageBundledAgentSkills : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDirectory: DirectoryProperty
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        project.sync {
            from(sourceDirectory) {
                include("web-search/SKILL.md", "web-search/references/**",
                    "google-calendar/SKILL.md", "google-calendar/references/**",
                    "device-motion/SKILL.md", "device-motion/references/**",
                    "link-test-payment/SKILL.md", "link-test-payment/references/**")
                into("skills")
            }
            into(outputDirectory)
            includeEmptyDirs = false
        }
    }
}

abstract class StageOzaki2Htp : DefaultTask() {
    @get:OutputDirectory
    abstract val libraries: DirectoryProperty
    @get:OutputDirectory
    abstract val assets: DirectoryProperty
}

abstract class StageStandardQairt : Exec() {
    @get:OutputDirectory
    abstract val libraries: DirectoryProperty
}

/** Native-library elements from runtime AARs are not matched by manifest merger keys. */
abstract class StripStandardReleaseFastRpcManifest : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @get:OutputFile
    abstract val outputManifest: RegularFileProperty

    @TaskAction
    fun strip() {
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }
        val document = factory.newDocumentBuilder().parse(mergedManifest.get().asFile)
        val libraries = document.getElementsByTagName("uses-native-library")
        var removed = 0
        for (index in libraries.length - 1 downTo 0) {
            val library = libraries.item(index) as org.w3c.dom.Element
            if (library.parentNode.nodeName == "application" &&
                library.getAttributeNS("http://schemas.android.com/apk/res/android", "name") == "libcdsprpc.so") {
                library.parentNode.removeChild(library)
                removed++
            }
        }
        val output = outputManifest.get().asFile
        output.parentFile.mkdirs()
        javax.xml.transform.TransformerFactory.newInstance().newTransformer().transform(
            javax.xml.transform.dom.DOMSource(document),
            javax.xml.transform.stream.StreamResult(output),
        )
        logger.lifecycle("standard_release_fast_rpc_declarations_removed=$removed")
    }
}

val stageBundledAgentSkills = tasks.register<StageBundledAgentSkills>("stageBundledAgentSkills") {
    sourceDirectory.set(rootProject.layout.projectDirectory.dir("skills"))
    outputDirectory.set(layout.buildDirectory.dir("generated/bundled-agent-skills/assets"))
}

room {
    schemaDirectory("$projectDir/schemas")
}

fun gitShaShort(): String {
    val stdout = ByteArrayOutputStream()
    return try {
        val result = providers.exec {
            commandLine("git", "rev-parse", "--short=7", "HEAD")
            isIgnoreExitValue = true
        }
        stdout.write(result.standardOutput.asBytes.get())
        stdout.toString().trim().takeIf { it.isNotBlank() } ?: ""
    } catch (e: Exception) {
        // .git がない配布物などで取得できない場合に備えて空文字にする
        ""
    }
}

fun resolveBuildPrNumber(): String {
    val fromProperty = providers.gradleProperty("buildPr").orNull?.trim().orEmpty()
    if (fromProperty.isNotEmpty()) return fromProperty

    val fromEnv = System.getenv("GITHUB_EVENT_NUMBER")?.trim().orEmpty()
    if (fromEnv.isNotEmpty()) return fromEnv

    return ""
}

val liteRtLmAndroidReleaseVersion = "0.11.0"
val liteRtLmAndroidDebugVersion = "0.11.0"
val liteRtLmAndroidNpuExperimentDebugVersion = "0.10.0"
val liteRtLmAndroidGalleryStackExperimentDebugVersion = "0.11.0"
val liteRtLmAndroidGalleryStackGpuProbeDebugVersion = "0.11.0"
val liteRtLmAndroidGpuRuntimeAlignmentProbeDebugVersion = "0.11.0"
val liteRtLmAndroidStandardGpuRuntimeMinimalProbeDebugVersion = "0.11.0"
val liteRtLmAndroidStandardGpuMinimalRuntimeCandidateDebugVersion = "0.11.0"
val liteRtLmAndroidStandardGpuNoConstraintProviderDebugVersion = "0.11.0"
val liteRtLmAndroidGalleryAlignedNpuProbeDebugVersion = "0.11.0"
val liteRtLmAndroidCustomBuildExperimentDebugVersion = "0.11.0"
val liteRtLmAndroidTrueEngineNpuProbeDebugVersion = "0.11.0"
val mediaPipeGenAiVersion = libs.versions.mediaPipeGenAi.get()
val legacyQnnVersion = libs.versions.legacyQnn.get()
// These experiments stage their own complete Qualcomm stack. Do not supplement
// it with a different generation of the Maven QNN runtime.
val stagedQnnRuntimeFlavors = setOf("customBuildExperiment", "trueEngineNpuProbe", "galleryStackExperiment",
    "galleryAlignedNpuProbe", "galleryStackGpuProbe", "gpuRuntimeAlignmentProbe")
val nativeRuntimeModules = setOf(
    "com.google.ai.edge.litertlm:litertlm-android",
    "com.google.mediapipe:tasks-genai",
    "com.qualcomm.qti:qnn-runtime",
    "com.qualcomm.qti:qnn-litert-delegate",
)
val verifyLiteRtLmVariantDependencies = tasks.register("verifyLiteRtLmVariantDependencies") {
    group = "verification"
    description = "Verifies the actual compile and runtime AARs of every enabled app variant."
}
val liteRtLmReports = providers.gradleProperty("lami.liteRtLmReportDir").map(::file)
    .orElse(layout.buildDirectory.dir("reports/litertlm").map { it.asFile })

fun Configuration.nativeRuntimeAars(): ArtifactCollection = incoming.artifactView {
    componentFilter { component ->
        component is ModuleComponentIdentifier && "${component.group}:${component.module}" in nativeRuntimeModules
    }
    attributes.attribute(Attribute.of("artifactType", String::class.java), "aar")
}.artifacts

fun checkedNativeRuntimeAars(configuration: Configuration, artifacts: ArtifactCollection,
                             expected: Map<String, String>): Map<ModuleComponentIdentifier, File> {
    val unresolved = configuration.incoming.resolutionResult.allDependencies.filterIsInstance<UnresolvedDependencyResult>()
    require(unresolved.isEmpty()) { "${configuration.name} has unresolved dependencies: ${unresolved.map { it.attempted }}" }
    val selected = artifacts.artifacts.map { it.id.componentIdentifier as ModuleComponentIdentifier to it.file }
    val versions = selected.associate { (id, _) -> "${id.group}:${id.module}" to id.version }
    require(selected.size == expected.size && versions == expected) {
        "${configuration.name} native runtime mismatch: expected $expected, resolved $versions"
    }
    return selected.toMap()
}

val genieXAndroidNdkVersion = "28.2.13676358"
val emulatorDspTest = providers.gradleProperty("lami.emulatorDspTest")
    .map { it.toBooleanStrict() }
    .orElse(false)
val standardNpuRuntimeEnabled = providers.gradleProperty("lami.standardNpuRuntimeEnabled")
    .map { it.toBooleanStrict() }
    .orElse(false)
val standardQairtSdk = providers.gradleProperty("lami.standardQairtSdkDir")
    .orElse(providers.environmentVariable("QAIRT_SDK_ROOT"))
    .orElse("${System.getProperty("user.home")}/compose/qairt/workspace/sdk/qairt/2.50.40.260831")
    .map(rootProject::file)
val standardQairtNativeInputs = providers.gradleProperty("lami.standardQairtNativeDir")
    .map(rootProject::file)
    .orElse(rootProject.file("artifacts/standard-qairt250/native"))
val standardDebugQairtEnabled = !providers.gradleProperty("lami.allowMissingQairt244Jni")
    .map { it.toBooleanStrict() }.orElse(false).get() ||
    standardQairtNativeInputs.get().resolve("SHA256SUMS").isFile
val standardQairtDebugJni = layout.buildDirectory.dir("generated/standardQairt250DebugJniLibs")
val standardQairtReleaseJni = layout.buildDirectory.dir("generated/standardQairt250ReleaseJniLibs")

val gpuIdlePrewarmDiagnostic = providers.gradleProperty("lami.gpuIdlePrewarmDiagnostic")
    .map { it.toBooleanStrict() }.orElse(false)
val imageBenchmark = providers.gradleProperty("lami.imageBenchmark")
    .map { it.toBooleanStrict() }.orElse(false)

val tokenizerOnlyDiagnostic = providers.gradleProperty("lami.tokenizerOnlyDiagnostic")
    .map { it.toBooleanStrict() }.orElse(false)
val tokenizerOnlyArtifactDir = providers.gradleProperty("lami.tokenizerOnlyArtifactDir")
val haasJniDir = providers.gradleProperty("lami.haasJniDir")
val tokenizerOnlyGpuEnabled = providers.gradleProperty("lami.tokenizerOnlyGpuEnabled").map { it.toBooleanStrict() }.orElse(true)
val tokenizerOnlyForceFallback = providers.gradleProperty("lami.tokenizerOnlyForceFallback").map { it.toBooleanStrict() }.orElse(false)
val tokenizerOnlyPackaged = tokenizerOnlyDiagnostic.get() || (tokenizerOnlyGpuEnabled.get() && tokenizerOnlyArtifactDir.isPresent)

val workspaceMcpOAuth = providers.gradleProperty("lami.workspaceMcpOAuth")
    .map { it.toBooleanStrict() }.orElse(false).get()
val hotmailClientId = providers.gradleProperty("lami.hotmailClientId").orNull.orEmpty().trim()
val hotmailSignatureHash = providers.gradleProperty("lami.hotmailSignatureHash").orNull.orEmpty().trim()
require(hotmailClientId.isEmpty() == hotmailSignatureHash.isEmpty()) {
    "Set lami.hotmailClientId and lami.hotmailSignatureHash together."
}
require(hotmailClientId.isEmpty() || Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}").matches(hotmailClientId)) {
    "lami.hotmailClientId must be the Microsoft Entra application (client) ID."
}
require(hotmailSignatureHash.isEmpty() || Regex("[A-Za-z0-9+/]{27}=").matches(hotmailSignatureHash)) {
    "lami.hotmailSignatureHash must be the Base64-encoded SHA-1 certificate hash."
}

android {

    namespace = "io.github.ninbyo02.lami"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    ndkVersion = genieXAndroidNdkVersion
    androidResources.noCompress += "tflite"
    packaging.resources.merges += setOf("META-INF/CONTRIBUTORS.md", "META-INF/LICENSE.md", "META-INF/NOTICE.md", "META-INF/NOTICE")

    defaultConfig {
        applicationId = if (workspaceMcpOAuth) "io.github.ninbyo02.lami.workspacemcp" else "io.github.ninbyo02.lami"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val gitSha = gitShaShort()
        val buildPrNumber = resolveBuildPrNumber()
        buildConfigField("Boolean", "GPU_IDLE_PREWARM_DIAGNOSTIC", "false")
        buildConfigField("Boolean", "STANDARD_GPU_OPENCL_RUNTIME", "false")
        buildConfigField("Boolean", "SVA_EMULATOR_TEST", "false")
        // Keep commit and PR identifiers as runtime fields so a metadata-only
        // change does not invalidate Kotlin's compile-time constant ABI.
        buildConfigField("String", "GIT_SHA", "String.valueOf(\"$gitSha\")")
        buildConfigField("String", "BUILD_PR_NUMBER", "String.valueOf(\"$buildPrNumber\")")
        buildConfigField("Boolean", "WORKSPACE_MCP_OAUTH", workspaceMcpOAuth.toString())
        buildConfigField("String", "HOTMAIL_CLIENT_ID", "\"$hotmailClientId\"")
        buildConfigField("String", "HOTMAIL_SIGNATURE_HASH", "\"$hotmailSignatureHash\"")
        manifestPlaceholders["lamiApplicationLabel"] = if (workspaceMcpOAuth) "Lami Workspace" else "@string/app_name"
        manifestPlaceholders["hotmailRedirectPath"] = "/${hotmailSignatureHash.ifEmpty { "unconfigured" }}"
        manifestPlaceholders["hotmailRedirectEnabled"] = hotmailClientId.isNotEmpty().toString()
        val generationSources = listOf("LamiSupertonicJapaneseText", "LamiSupertonicProsody", "LamiUniDicPronunciation",
            "JapaneseSpeechStream", "LamiSupertonicAudition", "SpeechTextBuilder", "ChatReplyPcm", "ChatReplyPacing",
            "SpeechJapaneseDateTime", "SpeechUnits", "VoiceAuditionTextChunks", "LamiJapaneseLoanwords", "JapaneseMorphology",
            "SpeechQualitySnapshot", "SpeechQualityWordBoundary", "LamiChatModelVoiceEngine",
            "JisX0213SpeechText", "LamiPostalPronunciation", "SpeechReadingIndex", "SpeechUnicode",
            "LamiContextualPronunciation", "ProtectedReadingBoundary", "QwenRealtimePhrasePolicy")
        val evaluatorSources = listOf("SpeechQualityPolicy", "SpeechQualityAuditor", "SpeechQualityUserReadings",
            "SpeechQualityUserAssessment", "SpeechQualityPhonemes", "SpeechQualityTransfer", "SpeechQualityStudy",
            "SpeechQualityEvidence", "SpeechQualityReadingScope", "SpeechQualityRecorder", "SpeechQualityRuntime", "SpeechQualityStore")
        fun speechDigest(names: List<String>, assets: List<String> = emptyList()): String {
            val digest = MessageDigest.getInstance("SHA-256")
            names.forEach { name -> digest.update(providers.fileContents(layout.projectDirectory.file(
                "src/main/java/io/github/ninbyo02/lami/tts/$name.kt")).asBytes.get()) }
            assets.forEach { name -> digest.update(providers.fileContents(layout.projectDirectory.file(name)).asBytes.get()) }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        val speechFrontend = when (val revision = speechDigest(generationSources, listOf(
            "postal/ja-address-reading.bin.gz", "names/ja-sudachi-full.bin.gz", "names/ja-jmnedict.bin.gz",
            "unidic/ja-pronunciation.bin.gz", "unidic/ja-cwj-202512.bin.gz",
        ).map { "src/main/resources/lami/tts/$it" })) {
            // Live avatar timing and resuming playback preserve the pronunciation rules.
            "0677594bc47cff3475473058a341a061a6b13ce9cb88540b3e78d808a233bfd7",
            "79ba0f1a18de4b8d0fd13203c92b8c9e4869a8dd88eaeaf222749a56e3aab075" ->
                "6392e3caf34f1a85448e626bb193a49992899dec1406c17cec1d3f678edb2569"
            // Preserve learned readings after the memory mapping and code summary changes.
            "307c6854f7ce2b9d6ae199846aaf3f88c6336e45da8b0f9236685a53889bfaba" ->
                "786a31c44cbe27eed209bd379e078c25bd73119c68f16aa5982561f028b8d9d3"
            // Retaining an idle GPU session for microphone capture preserves the pronunciation rules.
            "1e4da227bd91184ab81a9ef3ada10dec6dbf0c2b8d2b0e0d055d34b4903bc6bc" ->
                "29401b5024579e93404866c2657f66aa14d89700a3b1765e0d04b3c2261893e6"
            else -> revision
        }
        buildConfigField("String", "SPEECH_QUALITY_FRONTEND_SHA", "\"$speechFrontend\"")
        buildConfigField("String", "SPEECH_QUALITY_EVALUATOR_SHA", "\"${speechDigest(evaluatorSources,
            listOf("src/main/assets/speech_quality/phonemes/manifest.json", "src/main/assets/speech_quality/asr/manifest.json"))}\"")
        buildConfigField("String", "APP_SUBTITLE", "\"LAMI — Lightweight AI for Memory & Interaction\"")
        buildConfigField("String", "LITERTLM_ANDROID_VERSION", "\"$liteRtLmAndroidReleaseVersion\"")
        buildConfigField("String", "CURRENT_FLAVOR", "\"standard\"")
        buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "false")
        buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"none\"")
        buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "false")
        buildConfigField("Boolean", "STANDARD_NPU_RUNTIME_ENABLED", "false")
        buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "false")
        buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "false")
        buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "false")
        buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "false")
        buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "false")
        buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "false")
        buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "false")
        buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_FLAVOR", "false")
        buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_NATIVE_PAYLOAD_STAGED", "false")
        buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_ENTRYPOINT_ONLY_ENABLED", "false")
        buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_MODEL_ASSETS_ONLY_ENABLED", "false")
        buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_HELD_RUN_ONCE_ENABLED", "false")
        buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_NATIVE_EXECUTION_ENABLED", "false")
    }

    flavorDimensions += "dispatchExperiment"
    productFlavors {
        create("standard") {
            dimension = "dispatchExperiment"
            if (standardNpuRuntimeEnabled.get()) {
                applicationIdSuffix = ".npuvalidation"
            }
            buildConfigField("String", "CURRENT_FLAVOR", "\"standard\"")
            buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "false")
            buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"local SDK inputs; packaged only when lami.standardNpuRuntimeEnabled=true\"")
            buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "false")
            buildConfigField(
                "Boolean",
                "STANDARD_NPU_RUNTIME_ENABLED",
                standardNpuRuntimeEnabled.get().toString(),
            )
            buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "false")
            buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "false")
            buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "false")
            buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "false")
            buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "false")
            buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "false")
            buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "false")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_FLAVOR", "false")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_NATIVE_PAYLOAD_STAGED", "false")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_ENTRYPOINT_ONLY_ENABLED", "false")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_MODEL_ASSETS_ONLY_ENABLED", "false")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_HELD_RUN_ONCE_ENABLED", "false")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_NATIVE_EXECUTION_ENABLED", "false")
        }
        create("npuExperiment") {
            dimension = "dispatchExperiment"
            applicationIdSuffix = ".npu"
            versionNameSuffix = "-npuExperiment"
            buildConfigField("String", "CURRENT_FLAVOR", "\"npuExperiment\"")
            buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "true")
            buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"gallery-sm8750 detection-only staged in app/src/npuExperimentDebug/jniLibs/arm64-v8a\"")
            buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "true")
            buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "false")
            buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "false")
            buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "false")
            buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "false")
            buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "false")
            buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "false")
            buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "false")
        }
        create("galleryStackExperiment") {
            dimension = "dispatchExperiment"
            applicationIdSuffix = ".gallerynpu"
            versionNameSuffix = "-galleryStackExperiment"
            buildConfigField("String", "CURRENT_FLAVOR", "\"galleryStackExperiment\"")
            buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "true")
            buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"gallery-sm8750 full native stack staged in app/src/galleryStackExperimentDebug/jniLibs/arm64-v8a\"")
            buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "true")
            buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "true")
            buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "false")
            buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "false")
            buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "false")
            buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "false")
            buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "false")
            buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "false")
        }
        create("galleryStackGpuProbe") {
            dimension = "dispatchExperiment"
            applicationIdSuffix = ".gallerystackgpu"
            versionNameSuffix = "-galleryStackGpuProbe"
            buildConfigField("String", "CURRENT_FLAVOR", "\"galleryStackGpuProbe\"")
            buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "false")
            buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"dev-only Edge Gallery GPU stack probe staged in app/src/galleryStackGpuProbeDebug/jniLibs/arm64-v8a\"")
            buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "false")
            buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "false")
            buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "true")
            buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "false")
            buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "false")
            buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "false")
            buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "false")
            buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "false")
        }
        create("gpuRuntimeAlignmentProbe") {
            dimension = "dispatchExperiment"
            applicationIdSuffix = ".gpualignment"
            versionNameSuffix = "-gpuRuntimeAlignmentProbe"
            buildConfigField("String", "CURRENT_FLAVOR", "\"gpuRuntimeAlignmentProbe\"")
            buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "false")
            buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"dev-only GPU runtime alignment promotion candidate staged in app/src/gpuRuntimeAlignmentProbeDebug/jniLibs/arm64-v8a\"")
            buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "false")
            buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "false")
            buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "false")
            buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "true")
            buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "false")
            buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "false")
            buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "false")
            buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "false")
        }
        create("standardGpuRuntimeMinimalProbe") {
            dimension = "dispatchExperiment"
            applicationIdSuffix = ".gpuminimalprobe"
            versionNameSuffix = "-standardGpuRuntimeMinimalProbe"
            buildConfigField("String", "CURRENT_FLAVOR", "\"standardGpuRuntimeMinimalProbe\"")
            buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "false")
            buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"dev-only minimal GPU runtime probe using LiteRT/LiteRT-LM core pair only; source set app/src/standardGpuRuntimeMinimalProbeDebug/jniLibs/arm64-v8a is marker-only\"")
            buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "false")
            buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "false")
            buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "false")
            buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "false")
            buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "true")
            buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "false")
            buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "false")
            buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "false")
        }
        create("standardGpuMinimalRuntimeCandidate") {
            dimension = "dispatchExperiment"
            applicationIdSuffix = ".gpustandardminimal"
            versionNameSuffix = "-standardGpuMinimalRuntimeCandidate"
            buildConfigField("String", "CURRENT_FLAVOR", "\"standardGpuMinimalRuntimeCandidate\"")
            buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "false")
            buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"dev-only standard-like GPU minimal runtime candidate staged in app/src/standardGpuMinimalRuntimeCandidateDebug/jniLibs/arm64-v8a\"")
            buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "false")
            buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "false")
            buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "false")
            buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "false")
            buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "false")
            buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "true")
            buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "false")
            buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "false")
        }
        create("standardGpuNoConstraintProvider") {
            dimension = "dispatchExperiment"
            applicationIdSuffix = ".gpunoconstraint"
            versionNameSuffix = "-standardGpuNoConstraintProvider"
            buildConfigField("String", "CURRENT_FLAVOR", "\"standardGpuNoConstraintProvider\"")
            buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "false")
            buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"dev-only standard GPU runtime stack with only libGemmaModelConstraintProvider.so excluded by packaging\"")
            buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "false")
            buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "false")
            buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "false")
            buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "false")
            buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "false")
            buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "false")
            buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "true")
            buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "false")
        }
        create("galleryAlignedNpuProbe") {
            dimension = "dispatchExperiment"
            applicationIdSuffix = ".galleryprobe"
            versionNameSuffix = "-galleryAlignedNpuProbe"
            buildConfigField("String", "CURRENT_FLAVOR", "\"galleryAlignedNpuProbe\"")
            buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "true")
            buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"debug-only Gallery-aligned SM8750 native stack staged in app/src/galleryAlignedNpuProbeDebug/jniLibs/arm64-v8a\"")
            buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "true")
            buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "true")
            buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "false")
            buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "false")
            buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "false")
            buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "false")
            buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "false")
            buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "false")
        }
        create("customBuildExperiment") {
            dimension = "dispatchExperiment"
            applicationIdSuffix = ".customnpu"
            versionNameSuffix = "-customBuildExperiment"
            buildConfigField("String", "CURRENT_FLAVOR", "\"customBuildExperiment\"")
            buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "true")
            buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"custom LiteRT-LM v0.11.0 pinned-source native stack staged in app/src/customBuildExperimentDebug/jniLibs/arm64-v8a\"")
            buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "true")
            buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "false")
            buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "false")
            buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "false")
            buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "false")
            buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "false")
            buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "false")
            buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "true")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_FLAVOR", "true")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_NATIVE_PAYLOAD_STAGED", "true")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_ENTRYPOINT_ONLY_ENABLED", "false")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_MODEL_ASSETS_ONLY_ENABLED", "false")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_HELD_RUN_ONCE_ENABLED", "true")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_NATIVE_EXECUTION_ENABLED", "false")
        }
        create("trueEngineNpuProbe") {
            dimension = "dispatchExperiment"
            applicationIdSuffix = ".trueengineprobe"
            versionNameSuffix = "-trueEngineNpuProbe"
            buildConfigField("String", "CURRENT_FLAVOR", "\"trueEngineNpuProbe\"")
            buildConfigField("Boolean", "QUALCOMM_DISPATCH_EXPERIMENT", "false")
            buildConfigField("String", "DISPATCH_RUNTIME_SOURCE", "\"isolated true Engine NPU probe shell; native execution temporarily disabled after startup crash; stack path app/src/trueEngineNpuProbeDebug/jniLibs/arm64-v8a\"")
            buildConfigField("Boolean", "NPU_BACKEND_INSTANTIATE_PROBE_ALLOWED", "false")
            buildConfigField("Boolean", "GALLERY_STACK_EXPERIMENT", "false")
            buildConfigField("Boolean", "GALLERY_STACK_GPU_PROBE", "false")
            buildConfigField("Boolean", "RUNTIME_ALIGNMENT_PROBE", "false")
            buildConfigField("Boolean", "MINIMAL_RUNTIME_PROBE", "false")
            buildConfigField("Boolean", "STANDARD_GPU_MINIMAL_RUNTIME_CANDIDATE_FLAVOR", "false")
            buildConfigField("Boolean", "STANDARD_GPU_NO_CONSTRAINT_PROVIDER_FLAVOR", "false")
            buildConfigField("Boolean", "CUSTOM_BUILD_EXPERIMENT", "false")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_FLAVOR", "true")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_NATIVE_PAYLOAD_STAGED", "true")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_ENTRYPOINT_ONLY_ENABLED", "true")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_MODEL_ASSETS_ONLY_ENABLED", "true")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_HELD_RUN_ONCE_ENABLED", "true")
            buildConfigField("Boolean", "TRUE_ENGINE_NPU_PROBE_NATIVE_EXECUTION_ENABLED", "false")
        }
    }

    buildTypes {
        debug {

            // Optional isolated validation APK; the normal debug application ID is unchanged.
            providers.gradleProperty("lami.debugApplicationIdSuffix").orNull?.let { suffix ->
                require(Regex("\\.[a-z][a-z0-9_]*").matches(suffix)) { "Invalid debug application ID suffix" }
                applicationIdSuffix = suffix
            }
            if (emulatorDspTest.get()) {
                require(applicationIdSuffix == null || applicationIdSuffix == ".dspemu")
                require(!gpuIdlePrewarmDiagnostic.get() && !imageBenchmark.get())
                applicationIdSuffix = ".dspemu"
                versionNameSuffix = "-dsp-emulator-test"
                manifestPlaceholders["lamiApplicationLabel"] = "LAMI DSP Emulator Test"
                buildConfigField("Boolean", "SVA_EMULATOR_TEST", "true")
            }
            buildConfigField("String", "LITERTLM_ANDROID_VERSION", "\"$liteRtLmAndroidDebugVersion\"")
            if (gpuIdlePrewarmDiagnostic.get()) {
                applicationIdSuffix = ".gpuidleprewarm"
                versionNameSuffix = "-gpuIdlePrewarmDiagnostic"
            }
            if (imageBenchmark.get()) {
                applicationIdSuffix = ".imagebench"
                versionNameSuffix = "-imageBenchmark"
            }
        }
        release {
            // Verification builds are unsigned. Production signing is performed
            // only by the protected Android release workflow.
            signingConfig = null
            if (imageBenchmark.get()) {
                applicationIdSuffix = ".imagebench"
                versionNameSuffix = "-imageBenchmarkRelease"
            }

            buildConfigField("String", "LITERTLM_ANDROID_VERSION", "\"$liteRtLmAndroidReleaseVersion\"")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Robolectric changes JVM-wide security providers. OkHttp caches
            // the first TLS platform, so mixing Conscrypt on/off within a
            // worker can give it a trust manager from the wrong provider.
            it.systemProperty("robolectric.conscryptMode", "OFF")
        }
    }
    // The npuExperiment flavor compiles its factory against LiteRT-LM 0.10.0.
    val liteRtLm011Flavors = productFlavors.names - "npuExperiment"
    sourceSets {
        liteRtLm011Flavors.forEach { flavor ->
            maybeCreate(flavor).java.srcDir("src/liteRtLm011/java")
        }
        maybeCreate("standardDebug")
        maybeCreate("standardRelease").apply {
            if (standardNpuRuntimeEnabled.get()) {
                java.srcDir("src/standardNpuRuntime/java")
                manifest.srcFile("src/standardNpuRuntime/AndroidManifest.xml")
            }
        }
        getByName("debug") {
            jniLibs.srcDir(layout.buildDirectory.dir("generated/qnnDirectProbeDebugJniLibs"))
        }
        create("npuExperimentDebug") {
            jniLibs.srcDir("src/npuExperimentDebug/jniLibs")
        }
        create("galleryStackExperimentDebug") {
            java.srcDir("src/npuExperimentDebug/java")
            manifest.srcFile("src/npuExperimentDebug/AndroidManifest.xml")
            jniLibs.srcDir("src/galleryStackExperimentDebug/jniLibs")
        }
        create("galleryStackGpuProbeDebug") {
            jniLibs.srcDir("src/galleryStackGpuProbeDebug/jniLibs")
        }
        create("gpuRuntimeAlignmentProbeDebug") {
            jniLibs.srcDir("src/gpuRuntimeAlignmentProbeDebug/jniLibs")
        }
        create("standardGpuRuntimeMinimalProbeDebug") {
            jniLibs.srcDir("src/standardGpuRuntimeMinimalProbeDebug/jniLibs")
        }
        create("standardGpuMinimalRuntimeCandidateDebug") {
            // The staged pair is a byte-identical copy of the resolved AAR pair.
            // The verifier checks any staged copies; the AAR is the sole provider.
            jniLibs.setSrcDirs(emptyList<String>())
        }
        create("standardGpuNoConstraintProviderDebug") {
            jniLibs.srcDir("src/standardGpuNoConstraintProviderDebug/jniLibs")
        }
        create("galleryAlignedNpuProbeDebug") {
            java.srcDir("src/npuExperimentDebug/java")
            manifest.srcFile("src/npuExperimentDebug/AndroidManifest.xml")
            jniLibs.srcDir("src/galleryAlignedNpuProbeDebug/jniLibs")
        }
        create("customBuildExperimentDebug") {
            java.srcDir("src/npuExperimentDebug/java")
            java.srcDir("src/customBuildExperimentDebug/java")
            manifest.srcFile("src/customBuildExperimentDebug/AndroidManifest.xml")
            jniLibs.srcDir("src/customBuildExperimentDebug/jniLibs")
        }
        create("trueEngineNpuProbeDebug") {
            jniLibs.srcDir("src/trueEngineNpuProbeDebug/jniLibs")
        }
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { variantBuilder ->
        // New experimental flavors must not acquire a Release variant implicitly.
        if (variantBuilder.productFlavors != listOf("dispatchExperiment" to "standard")) {
            variantBuilder.enable = false
        }
    }
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(stageBundledAgentSkills, StageBundledAgentSkills::outputDirectory)
        val flavor = variant.productFlavors.firstOrNull { it.first == "dispatchExperiment" }?.second
        val gpuPrewarmDiagnosticVariant =
            flavor == "standard" && variant.buildType == "debug" && gpuIdlePrewarmDiagnostic.get()
        variant.buildConfigFields?.put(
            "GPU_IDLE_PREWARM_DIAGNOSTIC",
            BuildConfigField("boolean", gpuPrewarmDiagnosticVariant.toString(), "Isolated debug-only GPU idle-prewarm diagnostic"),
        )

        // Explicit local ARM64 artifact only; never bundled in release/default builds.
        val ozakiRustDir = providers.gradleProperty("lami.ozaki2RustArtifactDir").orNull
        val ozakiRustEnabled = flavor == "standard" && variant.buildType == "debug" && ozakiRustDir != null
        val ozakiAccelRequested = providers.gradleProperty("lami.ozaki2RustAccelerators").orNull == "true"
        require(!ozakiAccelRequested || ozakiRustDir != null) { "Set lami.ozaki2RustArtifactDir for accelerator JNI" }
        val ozakiAccelEnabled = ozakiRustEnabled && ozakiAccelRequested
        variant.buildConfigFields?.put("OZAKI2_RUST_GRID", BuildConfigField("Boolean", ozakiRustEnabled.toString(), "Opt-in exact signed Rust grid"))
        variant.buildConfigFields?.put("OZAKI2_RUST_ACCELERATORS", BuildConfigField("Boolean", ozakiAccelEnabled.toString(), "Explicit experimental OpenCL/QNN Rust grid"))
        val ozakiCpuLib = "liblami_ozaki2_rust_jni.so"
        val ozakiAccelLibs = setOf("liblami_ozaki2_rust_accel_jni.so", "libozaki_mobile.so", "libozaki_mobile_opencl.so", "libozaki_mobile_qnn.so")
        if (ozakiRustEnabled) {
            val artifact = rootProject.file(requireNotNull(ozakiRustDir)).resolve("jniLibs")
            val expected = (setOf(ozakiCpuLib) + if (ozakiAccelEnabled) ozakiAccelLibs else emptySet())
                .map { "arm64-v8a/$it" }.toSet()
            val actual = artifact.walkTopDown().filter { it.isFile }
                .map { it.relativeTo(artifact).invariantSeparatorsPath }.toSet()
            require(actual == expected) { "Build the matching isolated Ozaki2 ARM64 JNI artifact; unexpected or missing files" }
            variant.sources.jniLibs?.addStaticSourceDirectory(artifact.absolutePath)
        } else {
            variant.packaging.jniLibs.excludes.add("**/$ozakiCpuLib")
        }
        if (!ozakiAccelEnabled) ozakiAccelLibs.forEach { variant.packaging.jniLibs.excludes.add("**/$it") }

        val tokenizerComparison = flavor == "standard" && variant.buildType == "debug" && tokenizerOnlyDiagnostic.get()
        // Keep these packaging switches out of Kotlin's inlined constant ABI so
        // the enabled/disabled/re-enabled verification can reuse compiled code.
        variant.buildConfigFields?.put("TOKENIZER_ONLY_DIAGNOSTIC", BuildConfigField("Boolean", tokenizerComparison.toString(), "Diagnostic comparison only; never replaces counts"))
        val tokenizerGpu = flavor == "standard" && variant.buildType == "debug" &&
            !tokenizerComparison && tokenizerOnlyGpuEnabled.get() && tokenizerOnlyArtifactDir.isPresent
        variant.buildConfigFields?.put("TOKENIZER_ONLY_GPU_ENABLED", BuildConfigField("Boolean", tokenizerGpu.toString(), "Validated GPU recount with legacy fallback"))
        variant.buildConfigFields?.put("TOKENIZER_ONLY_FORCE_FALLBACK", BuildConfigField("Boolean", (tokenizerGpu && tokenizerOnlyForceFallback.get()).toString(), "Debug validation only"))
        if (tokenizerComparison || tokenizerGpu) {
            val artifact = file(tokenizerOnlyArtifactDir.orNull ?: error("Set lami.tokenizerOnlyArtifactDir to the verified tokenizer build output"))
            require(File(artifact, "jniLibs/arm64-v8a/liblami_tokenizer_only.so").isFile) { "Build tokenizer-only JNI first" }
            variant.sources.jniLibs?.addStaticSourceDirectory(File(artifact, "jniLibs").absolutePath)
            variant.sources.assets?.addStaticSourceDirectory(File(artifact, "notices").absolutePath)
        } else {
            variant.packaging.jniLibs.excludes.add("**/liblami_tokenizer_only.so")
        }

        // GenieX opens its plugins and the Hexagon skel from nativeLibraryDir.
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
        val bundledStandardQairt = flavor == "standard" && when (variant.buildType) {
            "debug" -> standardDebugQairtEnabled
            "release" -> standardNpuRuntimeEnabled.get()
            else -> false
        }
        if (bundledStandardQairt) {
            variant.packaging.jniLibs.keepDebugSymbols.addAll(listOf(
                "**/libQnn*.so", "**/libqnn_delegate_jni.so", "**/libLiteRt*.so",
                "**/libGemmaModelConstraintProvider.so", "**/liblitertlm_jni.so", "**/liblami_qairt244_npu_jni.so",
            ))
            if (variant.buildType == "debug") {
                // The integrated build checks the packaged Sherpa libraries against their AAR.
                variant.packaging.jniLibs.keepDebugSymbols.addAll(listOf(
                    "**/libonnxruntime.so", "**/libsherpa-onnx-jni.so",
                ))
            }
        }
        if (
            variant.buildType == "release" &&
            flavor == "standard" &&
            !standardNpuRuntimeEnabled.get()
        ) {
            val withoutFastRpc = tasks.register<StripStandardReleaseFastRpcManifest>(
                "stripStandardReleaseFastRpcManifest",
            )
            variant.artifacts.use(withoutFastRpc).wiredWithFiles(
                StripStandardReleaseFastRpcManifest::mergedManifest,
                StripStandardReleaseFastRpcManifest::outputManifest,
            ).toTransform(SingleArtifact.MERGED_MANIFEST)
            listOf(
                "**/libLiteRtDispatch_Qualcomm.so",
                "**/libLiteRtCompilerPlugin_Qualcomm.so",
                "**/libGemmaModelConstraintProvider.so",
                "**/libQnn*.so",
                "**/libqnn_*.so",
                "**/liblami_qairt244_npu_jni.so",
            ).forEach { pattern ->
                variant.packaging.jniLibs.excludes.add(pattern)
            }
        }
        if (variant.buildType == "debug" && flavor == "standardGpuMinimalRuntimeCandidate") {
            listOf(
                "**/libLiteRtDispatch_Qualcomm.so",
                "**/libLiteRtCompilerPlugin_Qualcomm.so",
                "**/libGemmaModelConstraintProvider.so",
                "**/libQnn*.so",
                "**/libqnn_*.so",
            ).forEach { pattern ->
                variant.packaging.jniLibs.excludes.add(pattern)
            }
        }
        if (variant.buildType == "debug" && flavor == "standardGpuNoConstraintProvider") {
            variant.packaging.jniLibs.excludes.add("**/libGemmaModelConstraintProvider.so")
        }
        val liteRtLmVersion = when {
            variant.buildType == "debug" && flavor == "customBuildExperiment" -> liteRtLmAndroidCustomBuildExperimentDebugVersion
            variant.buildType == "debug" && flavor == "trueEngineNpuProbe" -> liteRtLmAndroidTrueEngineNpuProbeDebugVersion
            variant.buildType == "debug" && flavor == "galleryAlignedNpuProbe" -> liteRtLmAndroidGalleryAlignedNpuProbeDebugVersion
            variant.buildType == "debug" && flavor == "standardGpuNoConstraintProvider" -> liteRtLmAndroidStandardGpuNoConstraintProviderDebugVersion
            variant.buildType == "debug" && flavor == "standardGpuMinimalRuntimeCandidate" -> liteRtLmAndroidStandardGpuMinimalRuntimeCandidateDebugVersion
            variant.buildType == "debug" && flavor == "standardGpuRuntimeMinimalProbe" -> liteRtLmAndroidStandardGpuRuntimeMinimalProbeDebugVersion
            variant.buildType == "debug" && flavor == "gpuRuntimeAlignmentProbe" -> liteRtLmAndroidGpuRuntimeAlignmentProbeDebugVersion
            variant.buildType == "debug" && flavor == "galleryStackGpuProbe" -> liteRtLmAndroidGalleryStackGpuProbeDebugVersion
            variant.buildType == "debug" && flavor == "galleryStackExperiment" -> liteRtLmAndroidGalleryStackExperimentDebugVersion
            variant.buildType == "debug" && flavor == "npuExperiment" -> liteRtLmAndroidNpuExperimentDebugVersion
            variant.buildType == "debug" -> liteRtLmAndroidDebugVersion
            else -> liteRtLmAndroidReleaseVersion
        }
        variant.buildConfigFields?.put(
            "LITERTLM_ANDROID_VERSION",
            BuildConfigField("String", "\"$liteRtLmVersion\"", "Resolved LiteRT-LM Android dependency version for this variant"),
        )

        val capitalized = variant.name.replaceFirstChar(Char::uppercaseChar)
        val expectedRuntime = mutableMapOf(
            "com.google.ai.edge.litertlm:litertlm-android" to liteRtLmVersion,
            "com.google.mediapipe:tasks-genai" to mediaPipeGenAiVersion,
        )
        if (flavor != "standard") {
            expectedRuntime["com.qualcomm.qti:qnn-litert-delegate"] = legacyQnnVersion
            if (flavor !in stagedQnnRuntimeFlavors) expectedRuntime["com.qualcomm.qti:qnn-runtime"] = legacyQnnVersion
        }
        if (bundledStandardQairt || flavor in setOf("customBuildExperiment", "trueEngineNpuProbe")) {
            val contract = groovy.json.JsonSlurper().parse(rootProject.file("config/standard_qairt250_runtime.json")) as Map<*, *>
            require(liteRtLmVersion == contract["litert_lm_version"]) {
                "${variant.name} requires the LiteRT-LM JVM API used to build the pinned native runtime."
            }
        }
        val compileAars = variant.compileConfiguration.nativeRuntimeAars()
        val runtimeAars = variant.runtimeConfiguration.nativeRuntimeAars()
        val verifier = rootProject.file("scripts/verify_litertlm_variant.py")
        val report = liteRtLmReports.map { it.resolve("${variant.name}.json") }
        val ndk = androidComponents.sdkComponents.ndkDirectory
        val verifyDependencies = tasks.register("verify${capitalized}LiteRtLmDependencies") {
            group = "verification"
            inputs.file(verifier)
            doLast {
                require(variant.packaging.jniLibs.pickFirsts.get().isEmpty()) {
                    "${variant.name} must explicitly select native library providers instead of using pickFirst."
                }
                val compile = checkedNativeRuntimeAars(variant.compileConfiguration, compileAars, expectedRuntime)
                val runtime = checkedNativeRuntimeAars(variant.runtimeConfiguration, runtimeAars, expectedRuntime)
                require(compile == runtime) { "${variant.name} compile and runtime resolve different native AARs" }
                exec {
                    commandLine(listOf("python3", verifier, "dependencies", "--variant", variant.name,
                        "--ndk", ndk.get().asFile, "--report", report.get()) +
                        runtime.entries.flatMap { (id, file) -> listOf("--aar", "${id.group}:${id.module}:${id.version}=$file") })
                }
            }
        }
        verifyLiteRtLmVariantDependencies.configure { dependsOn(verifyDependencies) }
        tasks.matching { it.name == "merge${capitalized}NativeLibs" }.configureEach { dependsOn(verifyDependencies) }

        val merged = variant.artifacts.get(SingleArtifact.MERGED_NATIVE_LIBS)
        fun nativeVerificationCommand(): List<Any> {
            val command = mutableListOf<Any>("python3", verifier, "verify", "--report", report.get(),
                "--merged", merged.get().asFile, "--ndk", ndk.get().asFile, "--min-sdk", variant.minSdk.apiLevel)
            if (bundledStandardQairt) {
                command.addAll(listOf("--overlay-dir", (if (variant.buildType == "debug") standardQairtDebugJni else standardQairtReleaseJni).get().asFile,
                    "--overlay-aar", standardQairtSdk.get().resolve("lib/android/qtld-release.aar")))
            } else if (flavor != "standard") {
                command.addAll(listOf("--overlay-dir", file("src/${variant.name}/jniLibs")))
                if (flavor == "standardGpuMinimalRuntimeCandidate") command.add("--identical-overlay")
            }
            command.addAll(variant.packaging.jniLibs.excludes.get().flatMap { listOf("--exclude", it) })
            command.addAll(variant.packaging.jniLibs.keepDebugSymbols.get().flatMap { listOf("--keep-symbols", it) })
            return command
        }

        tasks.register("verify${capitalized}LiteRtLmNativeMerge") {
            group = "verification"
            dependsOn(verifyDependencies)
            inputs.dir(merged)
            doLast { exec { commandLine(nativeVerificationCommand()) } }
        }
        val apkDirectory = variant.artifacts.get(SingleArtifact.APK)
        val apkLoader = variant.artifacts.getBuiltArtifactsLoader()
        val verifyApk = tasks.register("verify${capitalized}LiteRtLmApk") {
            group = "verification"
            dependsOn(verifyDependencies)
            inputs.dir(merged)
            inputs.dir(apkDirectory)
            doLast {
                val apks = requireNotNull(apkLoader.load(apkDirectory.get())).elements
                require(apks.isNotEmpty()) { "No APK was built for ${variant.name}" }
                apks.forEach { apk -> exec { commandLine(nativeVerificationCommand() + listOf("--artifact", apk.outputFile)) } }
            }
        }
        tasks.matching { it.name == "assemble$capitalized" }.configureEach { dependsOn(verifyApk) }
        if (variant.buildType == "release") {
            val bundle = variant.artifacts.get(SingleArtifact.BUNDLE)
            val verifyBundle = tasks.register("verify${capitalized}LiteRtLmBundle") {
                group = "verification"
                dependsOn(verifyDependencies)
                inputs.dir(merged)
                inputs.file(bundle)
                doLast { exec { commandLine(nativeVerificationCommand() + listOf("--artifact", bundle.get().asFile)) } }
            }
            tasks.matching { it.name == "bundle$capitalized" }.configureEach { dependsOn(verifyBundle) }
        }
    }
}

configurations.matching { configuration ->
    configuration.name.startsWith("standardRelease")
}.configureEach {
    resolutionStrategy.force("com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidReleaseVersion")
}

configurations.matching { configuration ->
    configuration.name.startsWith("standardDebug") || configuration.name.startsWith("standardRelease")
}.configureEach {
    exclude(group = "com.qualcomm.qti", module = "qnn-runtime")
    exclude(group = "com.qualcomm.qti", module = "qnn-litert-delegate")
}

// Keep experiments that stage a Qualcomm runtime isolated from the Maven SDK.
configurations.matching { configuration ->
    stagedQnnRuntimeFlavors.any { configuration.name.startsWith(it) }
}.configureEach {
    exclude(group = "com.qualcomm.qti", module = "qnn-runtime")
}

val qnnNpuArm64LibDir = layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a")
val requiredQnnRuntimeLibs = listOf(
    "libQnnSystem.so",
    "libQnnHtp.so",
    "libQnnHtpPrepare.so",
)
val qnnNpuDispatchExactLib = "libLiteRtDispatch_Qualcomm.so"
val qnnNpuDispatchCandidateNames = listOf(
    qnnNpuDispatchExactLib,
    "libLiteRtDispatchQualcomm.so",
    "liblitert_dispatch_qualcomm.so",
    "libLiteRtDispatch.so",
    "liblitert_dispatch.so",
)
val qnnNpuModelNameMarkers = listOf("qualcomm", "qnn", "npu", "sm8750", "snapdragon", "htp", "qcs")

fun collectQnnNpuNativeLibStatus(): QnnNpuNativeLibStatus {
    val libDir = qnnNpuArm64LibDir.asFile
    val libraries = libDir.listFiles()
        ?.filter { it.isFile && it.extension == "so" }
        ?.map(File::getName)
        ?.sorted()
        .orEmpty()
    val missingRuntimeLibs = requiredQnnRuntimeLibs.filterNot(libraries::contains)
    val hasHtpVariant = libraries.any { it.startsWith("libQnnHtpV") && it.endsWith(".so") }
    val dispatchCandidates = libraries.filter { name ->
        val lower = name.lowercase()
        qnnNpuDispatchCandidateNames.any { it.equals(name, ignoreCase = true) } ||
            "dispatch" in lower ||
            "litertdispatch" in lower ||
            (("qualcomm" in lower || "qnn" in lower) && "dispatch" in lower)
    }
    return QnnNpuNativeLibStatus(
        libDir = libDir,
        libraries = libraries,
        missingRuntimeLibs = missingRuntimeLibs,
        hasHtpVariant = hasHtpVariant,
        dispatchCandidates = dispatchCandidates,
    )
}

data class QnnNpuNativeLibStatus(
    val libDir: File,
    val libraries: List<String>,
    val missingRuntimeLibs: List<String>,
    val hasHtpVariant: Boolean,
    val dispatchCandidates: List<String>,
) {
    val ready: Boolean
        get() = missingRuntimeLibs.isEmpty() && hasHtpVariant && dispatchCandidates.isNotEmpty()
}

fun collectQnnNpuModelStatus(modelPath: String?): QnnNpuModelStatus {
    val fileName = modelPath?.substringAfterLast('/')?.trim().orEmpty()
    if (fileName.isBlank()) {
        return QnnNpuModelStatus(
            fileName = "",
            isLiteRtLm = false,
            matchedMarkers = emptyList(),
        )
    }
    val lowerName = fileName.lowercase()
    return QnnNpuModelStatus(
        fileName = fileName,
        isLiteRtLm = lowerName.endsWith(".litertlm"),
        matchedMarkers = qnnNpuModelNameMarkers.filter(lowerName::contains),
    )
}

data class QnnNpuModelStatus(
    val fileName: String,
    val isLiteRtLm: Boolean,
    val matchedMarkers: List<String>,
) {
    val ready: Boolean
        get() = isLiteRtLm && matchedMarkers.isNotEmpty()
}

tasks.register("printQnnNpuNativeLibStatus") {
    group = "verification"
    description = "Prints local Qualcomm QNN/NPU native library readiness for LiteRT-LM."
    doLast {
        val status = collectQnnNpuNativeLibStatus()

        println("QNN/NPU native library directory: ${status.libDir.absolutePath}")
        println("Packaged .so candidates: ${status.libraries.ifEmpty { listOf("none") }.joinToString(", ")}")
        println("Required QAIRT runtime libs: ${if (status.missingRuntimeLibs.isEmpty()) "present" else "missing ${status.missingRuntimeLibs.joinToString(", ")}"}")
        println("Required HTP skel/variant lib: ${if (status.hasHtpVariant) "present" else "missing libQnnHtpV*.so"}")
        println("LiteRT Qualcomm dispatch API lib: ${status.dispatchCandidates.ifEmpty { listOf("missing") }.joinToString(", ")}")
        println("LiteRT Qualcomm dispatch API exact match: ${status.dispatchCandidates.any { it.equals(qnnNpuDispatchExactLib, ignoreCase = true) }}")
        println("Readiness: ${if (status.ready) "candidate-ready" else "blocked"}")
    }
}

tasks.register("printQnnNpuReadiness") {
    group = "verification"
    description = "Prints Qualcomm QNN/NPU library and model readiness. Pass -PqnnNpuModelPath=/path/to/model.litertlm."
    doLast {
        val nativeLibStatus = collectQnnNpuNativeLibStatus()
        val modelStatus = collectQnnNpuModelStatus(
            providers.gradleProperty("qnnNpuModelPath").orNull
                ?: System.getenv("QNN_NPU_MODEL_PATH")?.trim(),
        )
        val blockers = buildList {
            if (!nativeLibStatus.ready) add("native-libs")
            if (!modelStatus.ready) add("soc-specific-model")
        }
        println("QNN/NPU native library readiness: ${if (nativeLibStatus.ready) "candidate-ready" else "blocked"}")
        println("QNN/NPU model file: ${modelStatus.fileName.ifBlank { "missing" }}")
        println("QNN/NPU model litertlm: ${modelStatus.isLiteRtLm}")
        println("QNN/NPU model markers: ${modelStatus.matchedMarkers.ifEmpty { listOf("none") }.joinToString(", ")}")
        println("QNN/NPU readiness: ${if (blockers.isEmpty()) "candidate-ready" else "blocked-until-${blockers.joinToString("-")}"}")
    }
}

val qnnDirectProbeDebugJniSource = layout.projectDirectory.file("src/debug/cpp/qnn_direct_probe_debug.cpp")
val npuPersistentHolderStubDebugJniSource =
    layout.projectDirectory.file("src/debug/cpp/lami_npu_persistent_holder_stub.cpp")
val trueEngineNpuProbeDebugNativePayloadSource =
    layout.projectDirectory.file("src/trueEngineNpuProbeDebug/cpp/lami_true_engine_npu_probe_payload.cpp")
val qnnDirectProbeDebugJniOutputDir = layout.buildDirectory.dir("generated/qnnDirectProbeDebugJniLibs/arm64-v8a")
val trueEngineNpuProbeDebugNativePayloadOutputDir =
    layout.projectDirectory.dir("src/trueEngineNpuProbeDebug/jniLibs/arm64-v8a")
val qairt244AppJniSmokeSource = layout.projectDirectory.file("src/customBuildExperimentDebug/cpp/lami_qairt244_smoke.cpp")
val qairt244AppJniSmokeOutputDir = layout.projectDirectory.dir("src/customBuildExperimentDebug/jniLibs/arm64-v8a")
val qairt244StandardDebugNativeSourceDir = layout.projectDirectory.dir("src/customBuildExperimentDebug/jniLibs/arm64-v8a")
val qairt244NativeRunEditablePromptSymbol =
    "Java_io_github_ninbyo02_lami_ui_screens_home_Qairt244ShortMultitokenSmoke_nativeRunEditablePrompt"
val qairt244NativeRunEditablePromptSymbolRegex =
    Regex("\\bGLOBAL\\b.*\\bDEFAULT\\b.*\\b" + Regex.escape(qairt244NativeRunEditablePromptSymbol) + "\\b")

fun findAndroidNdkClang(): File? {
    val explicitNdk = listOfNotNull(
        System.getenv("ANDROID_NDK_HOME")?.trim()?.takeIf { it.isNotEmpty() },
        System.getenv("ANDROID_NDK_ROOT")?.trim()?.takeIf { it.isNotEmpty() },
    ).map(::File)
    explicitNdk
        .map { ndkDir -> File(ndkDir, "toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android34-clang++") }
        .firstOrNull { it.isFile }
        ?.let { return it }

    val localProperties = Properties()
    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.isFile) {
        localPropertiesFile.inputStream().use { input -> localProperties.load(input) }
    }
    val sdkDir = localProperties.getProperty("sdk.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
        ?: System.getenv("ANDROID_HOME")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
        ?: System.getenv("ANDROID_SDK_ROOT")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
    return sdkDir
        ?.resolve("ndk")
        ?.listFiles()
        ?.sortedByDescending(File::getName)
        ?.map { ndkDir -> File(ndkDir, "toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android34-clang++") }
        ?.firstOrNull { it.isFile }
}

tasks.register("buildQnnDirectProbeDebugJni") {
    group = "build"
    description = "Builds the debug-only QNN direct probe JNI library."
    inputs.file(qnnDirectProbeDebugJniSource)
    outputs.file(qnnDirectProbeDebugJniOutputDir.map { it.file("libqnn_direct_probe_debug.so") })

    doLast {
        val outputDir = qnnDirectProbeDebugJniOutputDir.get().asFile
        outputDir.mkdirs()
        val outputFile = File(outputDir, "libqnn_direct_probe_debug.so")
        val clangArgs = listOf(
            "-shared",
            "-fPIC",
            "-std=c++17",
            "-fno-exceptions",
            "-fno-rtti",
            "-O0",
            "-g",
            "-Wall",
            "-Wextra",
            "-nostdlib++",
            "-Wl,--build-id=sha1",
        )
        val localClang = findAndroidNdkClang()
        if (localClang != null) {
            exec {
                commandLine(
                    listOf(localClang.absolutePath) +
                        clangArgs +
                        listOf(
                            qnnDirectProbeDebugJniSource.asFile.absolutePath,
                            "-o",
                            outputFile.absolutePath,
                            "-llog",
                            "-ldl",
                        ),
                )
            }
        } else {
            val uid = runCatching { Files.getAttribute(projectDir.toPath(), "unix:uid").toString() }
                .getOrDefault("1000")
            val gid = runCatching { Files.getAttribute(projectDir.toPath(), "unix:gid").toString() }
                .getOrDefault("1000")
            exec {
                commandLine(
                    listOf(
                        "docker",
                        "run",
                        "--rm",
                        "--user",
                        "$uid:$gid",
                        "-v",
                        "${projectDir.parentFile.absolutePath}:/work",
                        "-w",
                        "/work/${projectDir.name}",
                        "litert-build:ubuntu22",
                        "/opt/android-sdk/ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android34-clang++",
                    ) +
                        clangArgs +
                        listOf(
                            "src/debug/cpp/qnn_direct_probe_debug.cpp",
                            "-o",
                            "build/generated/qnnDirectProbeDebugJniLibs/arm64-v8a/libqnn_direct_probe_debug.so",
                            "-llog",
                            "-ldl",
                        ),
                )
            }
        }
        exec {
            commandLine("readelf", "-d", outputFile.absolutePath)
            isIgnoreExitValue = true
        }
    }
}

tasks.register("buildNpuPersistentHolderStubDebugJni") {
    group = "build"
    description = "Builds the debug-only NPU persistent holder JNI stub library."
    inputs.file(npuPersistentHolderStubDebugJniSource)
    outputs.file(qnnDirectProbeDebugJniOutputDir.map { it.file("liblami_npu_persistent_holder_stub.so") })

    doLast {
        val outputDir = qnnDirectProbeDebugJniOutputDir.get().asFile
        outputDir.mkdirs()
        val outputFile = File(outputDir, "liblami_npu_persistent_holder_stub.so")
        val clangArgs = listOf(
            "-shared",
            "-fPIC",
            "-std=c++17",
            "-fno-exceptions",
            "-fno-rtti",
            "-O0",
            "-g",
            "-Wall",
            "-Wextra",
            "-nostdlib++",
            "-Wl,--build-id=sha1",
        )
        val localClang = findAndroidNdkClang()
        if (localClang != null) {
            exec {
                commandLine(
                    listOf(localClang.absolutePath) +
                        clangArgs +
                        listOf(
                            npuPersistentHolderStubDebugJniSource.asFile.absolutePath,
                            "-o",
                            outputFile.absolutePath,
                        ),
                )
            }
        } else {
            val uid = runCatching { Files.getAttribute(projectDir.toPath(), "unix:uid").toString() }
                .getOrDefault("1000")
            val gid = runCatching { Files.getAttribute(projectDir.toPath(), "unix:gid").toString() }
                .getOrDefault("1000")
            exec {
                commandLine(
                    listOf(
                        "docker",
                        "run",
                        "--rm",
                        "--user",
                        "$uid:$gid",
                        "-v",
                        "${projectDir.parentFile.absolutePath}:/work",
                        "-w",
                        "/work/${projectDir.name}",
                        "litert-build:ubuntu22",
                        "/opt/android-sdk/ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android34-clang++",
                    ) +
                        clangArgs +
                        listOf(
                            "src/debug/cpp/lami_npu_persistent_holder_stub.cpp",
                            "-o",
                            "build/generated/qnnDirectProbeDebugJniLibs/arm64-v8a/liblami_npu_persistent_holder_stub.so",
                        ),
                )
            }
        }
        exec {
            commandLine("readelf", "-d", outputFile.absolutePath)
            isIgnoreExitValue = true
        }
    }
}

tasks.register("buildQairt244AppJniSmokeCustomBuildExperimentDebugJni") {
    group = "build"
    description = "Builds the customBuildExperimentDebug-only QAIRT 2.44 app JNI logcat smoke library."
    inputs.file(qairt244AppJniSmokeSource)
    outputs.file(qairt244AppJniSmokeOutputDir.file("liblami_qairt244_smoke.so"))

    doLast {
        val outputDir = qairt244AppJniSmokeOutputDir.asFile
        outputDir.mkdirs()
        val outputFile = File(outputDir, "liblami_qairt244_smoke.so")
        val clangArgs = listOf(
            "-shared",
            "-fPIC",
            "-std=c++17",
            "-fno-exceptions",
            "-fno-rtti",
            "-O0",
            "-g",
            "-Wall",
            "-Wextra",
            "-nostdlib++",
            "-Wl,--build-id=sha1",
        )
        val localClang = findAndroidNdkClang()
        if (localClang != null) {
            exec {
                commandLine(
                    listOf(localClang.absolutePath) +
                        clangArgs +
                        listOf(
                            qairt244AppJniSmokeSource.asFile.absolutePath,
                            "-o",
                            outputFile.absolutePath,
                            "-llog",
                        ),
                )
            }
        } else {
            val uid = runCatching { Files.getAttribute(projectDir.toPath(), "unix:uid").toString() }
                .getOrDefault("1000")
            val gid = runCatching { Files.getAttribute(projectDir.toPath(), "unix:gid").toString() }
                .getOrDefault("1000")
            exec {
                commandLine(
                    listOf(
                        "docker",
                        "run",
                        "--rm",
                        "--user",
                        "$uid:$gid",
                        "-v",
                        "${projectDir.parentFile.absolutePath}:/work",
                        "-w",
                        "/work/${projectDir.name}",
                        "litert-build:ubuntu22",
                        "/opt/android-sdk/ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android34-clang++",
                    ) +
                        clangArgs +
                        listOf(
                            "src/customBuildExperimentDebug/cpp/lami_qairt244_smoke.cpp",
                            "-o",
                            "src/customBuildExperimentDebug/jniLibs/arm64-v8a/liblami_qairt244_smoke.so",
                            "-llog",
                        ),
                )
            }
        }
        exec {
            commandLine("readelf", "-d", outputFile.absolutePath)
            isIgnoreExitValue = true
        }
    }
}

tasks.register("stageTrueEngineNpuProbeDebugNativeLibs") {
    group = "build"
    description = "Stages trueEngineNpuProbeDebug-only native payloads for create/close-only execution."
    inputs.file(trueEngineNpuProbeDebugNativePayloadSource)
    inputs.files(
        fileTree(qairt244StandardDebugNativeSourceDir) {
            include("*.so")
            exclude("liblami_qairt244_smoke.so")
        },
    )
    outputs.file(trueEngineNpuProbeDebugNativePayloadOutputDir.file("liblami_true_engine_npu_probe_payload.so"))
    outputs.files(
        fileTree(trueEngineNpuProbeDebugNativePayloadOutputDir) {
            include("*.so")
        },
    )

    doLast {
        val outputDir = trueEngineNpuProbeDebugNativePayloadOutputDir.asFile
        outputDir.mkdirs()
        delete(
            fileTree(outputDir) {
                include("*.so")
            },
        )
        copy {
            from(qairt244StandardDebugNativeSourceDir) {
                include("*.so")
                exclude("liblami_qairt244_smoke.so")
            }
            into(outputDir)
        }
        val outputFile = File(outputDir, "liblami_true_engine_npu_probe_payload.so")
        val clangArgs = listOf(
            "-shared",
            "-fPIC",
            "-std=c++17",
            "-fno-exceptions",
            "-fno-rtti",
            "-O0",
            "-g",
            "-Wall",
            "-Wextra",
            "-nostdlib++",
            "-Wl,--build-id=sha1",
        )
        val localClang = findAndroidNdkClang()
        if (localClang != null) {
            exec {
                commandLine(
                    listOf(localClang.absolutePath) +
                        clangArgs +
                        listOf(
                            trueEngineNpuProbeDebugNativePayloadSource.asFile.absolutePath,
                            "-o",
                            outputFile.absolutePath,
                        ),
                )
            }
        } else {
            val uid = runCatching { Files.getAttribute(projectDir.toPath(), "unix:uid").toString() }
                .getOrDefault("1000")
            val gid = runCatching { Files.getAttribute(projectDir.toPath(), "unix:gid").toString() }
                .getOrDefault("1000")
            exec {
                commandLine(
                    listOf(
                        "docker",
                        "run",
                        "--rm",
                        "--user",
                        "$uid:$gid",
                        "-v",
                        "${projectDir.parentFile.absolutePath}:/work",
                        "-w",
                        "/work/${projectDir.name}",
                        "litert-build:ubuntu22",
                        "/opt/android-sdk/ndk/28.1.13356709/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android34-clang++",
                    ) +
                        clangArgs +
                        listOf(
                            "src/trueEngineNpuProbeDebug/cpp/lami_true_engine_npu_probe_payload.cpp",
                            "-o",
                            "src/trueEngineNpuProbeDebug/jniLibs/arm64-v8a/liblami_true_engine_npu_probe_payload.so",
                        ),
                )
            }
        }
        exec {
            commandLine("readelf", "-d", outputFile.absolutePath)
            isIgnoreExitValue = true
        }
    }
}

val standardQairtManifest = rootProject.file("config/standard_qairt250_runtime.json")
val standardQairtStager = rootProject.file("scripts/stage_standard_qairt250.py")
val standardQairtSdkPaths = ((groovy.json.JsonSlurper().parse(standardQairtManifest) as Map<*, *>)["sdk"] as Map<*, *>)
    .keys.map { it as String } + "include/QNN/QnnSdkBuildId.h"
val ozaki2HtpContext = providers.gradleProperty("lami.ozaki2HtpContext").map(rootProject::file).orNull
    ?: rootProject.file("artifacts/ozaki2/sm8750_htp_context.bin").takeIf(File::isFile)

androidComponents.onVariants(androidComponents.selector().withFlavor("dispatchExperiment" to "standard")) { variant ->
    val enabled = when (variant.buildType) {
        "debug" -> standardDebugQairtEnabled
        "release" -> standardNpuRuntimeEnabled.get()
        else -> false
    }
    if (!enabled) return@onVariants

    val capitalized = variant.name.replaceFirstChar(Char::uppercaseChar)
    val output = if (variant.buildType == "debug") standardQairtDebugJni else standardQairtReleaseJni
    val stageRuntime = tasks.register<StageStandardQairt>("stage${capitalized}Qairt250NativeLibs") {
        group = "build"
        inputs.file(standardQairtStager)
        inputs.file(standardQairtManifest)
        inputs.files(standardQairtSdk.map { sdk -> standardQairtSdkPaths.map(sdk::resolve) })
        inputs.dir(standardQairtNativeInputs)
        libraries.set(output)
        doFirst {
            commandLine("python3", standardQairtStager, "--sdk", standardQairtSdk.get(),
                "--native", standardQairtNativeInputs.get(), "--output", libraries.get().asFile)
        }
    }
    // Register the producer with AGP so incremental builds track the selected variant's JNI inputs.
    variant.sources.jniLibs?.addGeneratedSourceDirectory(stageRuntime, StageStandardQairt::libraries)

    if (ozaki2HtpContext != null) {
        val source = layout.projectDirectory.file("src/main/cpp/lami_ozaki2_htp.cpp")
        val generated = layout.buildDirectory.dir("generated/ozaki2Htp/${variant.name}")
        val stageOzaki2 = tasks.register<StageOzaki2Htp>("stage${capitalized}Ozaki2Htp") {
            inputs.file(source)
            inputs.file(ozaki2HtpContext)
            inputs.dir(standardQairtSdk.map { it.resolve("include/QNN") })
            inputs.property("ndkVersion", genieXAndroidNdkVersion)
            libraries.set(generated.map { it.dir("jniLibs") })
            assets.set(generated.map { it.dir("assets") })
            doLast {
                val digest = MessageDigest.getInstance("SHA-256").digest(ozaki2HtpContext.readBytes())
                    .joinToString("") { "%02x".format(it) }
                require(digest == "3b846ab615630032549b8885da28672aef397d0f986583e86006920fded3431e") {
                    "Ozaki2 requires the verified SM8750 tile_q8out16 HTP context from lami-ozaki2."
                }
                val library = libraries.get().file("arm64-v8a/liblami_ozaki2_htp_jni.so").asFile
                library.parentFile.mkdirs()
                val compiler = genieXAndroidNdk.get().asFile.resolve("toolchains/llvm/prebuilt").listFiles().orEmpty()
                    .flatMap { listOf(it.resolve("bin/clang++"), it.resolve("bin/clang++.exe")) }
                    .firstOrNull(File::isFile) ?: error("Android NDK C++ compiler required for Ozaki2 HTP")
                exec {
                    commandLine(compiler.absolutePath, "--target=aarch64-linux-android34", "-shared", "-fPIC", "-std=c++17",
                        "-O2", "-Wall", "-Wextra", "-Werror", "-fvisibility=hidden", "-static-libstdc++", "-Wl,-z,max-page-size=16384",
                        "-I${standardQairtSdk.get().resolve("include/QNN")}", source.asFile.absolutePath,
                        "-llog", "-ldl", "-o", library.absolutePath)
                }
                ozaki2HtpContext.copyTo(assets.get().file("ozaki2/sm8750_htp_context.bin").asFile, overwrite = true)
            }
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(stageOzaki2, StageOzaki2Htp::libraries)
        variant.sources.assets?.addGeneratedSourceDirectory(stageOzaki2, StageOzaki2Htp::assets)
    }

    val apkDirectory = variant.artifacts.get(SingleArtifact.APK)
    val loader = variant.artifacts.getBuiltArtifactsLoader()
    val verifyRuntime = tasks.register("verify${capitalized}Qairt250Apk") {
        group = "verification"
        inputs.dir(apkDirectory)
        doLast {
            val apks = requireNotNull(loader.load(apkDirectory.get())).elements
            require(apks.isNotEmpty()) { "No APK was built for ${variant.name}" }
            apks.forEach { apk ->
                exec {
                    commandLine("python3", standardQairtStager, "--sdk", standardQairtSdk.get(),
                        "--native", standardQairtNativeInputs.get(), "--apk", apk.outputFile)
                }
                if (ozaki2HtpContext != null) ZipFile(apk.outputFile).use { zip ->
                    require(zip.getEntry("assets/ozaki2/sm8750_htp_context.bin")?.size == 45_056L &&
                        zip.getEntry("lib/arm64-v8a/liblami_ozaki2_htp_jni.so") != null) { "Ozaki2 HTP files are missing from the APK" }
                }
            }
        }
    }
    tasks.matching { it.name == "assemble$capitalized" }.configureEach { dependsOn(verifyRuntime) }
}

tasks.matching { it.name == "mergeDebugJniLibFolders" }.configureEach {
    dependsOn("buildQnnDirectProbeDebugJni")
    dependsOn("buildNpuPersistentHolderStubDebugJni")
}

tasks.matching {
        it.name == "mergeStandardDebugJniLibFolders" ||
        it.name == "mergeNpuExperimentDebugJniLibFolders" ||
        it.name == "mergeGalleryStackExperimentDebugJniLibFolders" ||
        it.name == "mergeGalleryAlignedNpuProbeDebugJniLibFolders" ||
        it.name == "mergeCustomBuildExperimentDebugJniLibFolders"
}.configureEach {
    dependsOn("buildQnnDirectProbeDebugJni")
    dependsOn("buildNpuPersistentHolderStubDebugJni")
}

tasks.matching { it.name == "mergeTrueEngineNpuProbeDebugJniLibFolders" }.configureEach {
    dependsOn("stageTrueEngineNpuProbeDebugNativeLibs")
}

tasks.register("verifyQairt244CustomBuildExperimentDebugNativeLibs") {
    group = "verification"
    description = "Verifies customBuildExperimentDebug uses separated qairt244 NPU JNI with the editable prompt JNI symbol."
    inputs.file(qairt244StandardDebugNativeSourceDir.file("liblami_qairt244_npu_jni.so"))

    doLast {
        val litertLmJni = qairt244StandardDebugNativeSourceDir.file("liblami_qairt244_npu_jni.so").asFile
        require(litertLmJni.isFile) {
            "customBuildExperimentDebug requires staged qairt244 separated liblami_qairt244_npu_jni.so. " +
                "Run build-qairt244-custom-jni and stage-qairt244-custom-jni before install. Missing: ${litertLmJni.absolutePath}"
        }
        val symbolOutput = ByteArrayOutputStream()
        val symbolError = ByteArrayOutputStream()
        val symbolResult = exec {
            commandLine("readelf", "-Ws", litertLmJni.absolutePath)
            standardOutput = symbolOutput
            errorOutput = symbolError
            isIgnoreExitValue = true
        }
        val symbols = symbolOutput.toString()
        require(
            symbolResult.exitValue == 0 &&
                qairt244NativeRunEditablePromptSymbolRegex.containsMatchIn(symbols),
        ) {
            "customBuildExperimentDebug requires qairt244 separated liblami_qairt244_npu_jni.so exporting the GLOBAL JNI editable prompt symbol. " +
                "Run build-qairt244-custom-jni and stage-qairt244-custom-jni to avoid runtime UnsatisfiedLinkError. " +
                "expectedSymbol=$qairt244NativeRunEditablePromptSymbol file=${litertLmJni.absolutePath} " +
                "readelf_error=${symbolError.toString().take(400)}"
        }
        val stringsOutput = ByteArrayOutputStream()
        val stringsError = ByteArrayOutputStream()
        val stringsResult = exec {
            commandLine("strings", litertLmJni.absolutePath)
            standardOutput = stringsOutput
            errorOutput = stringsError
            isIgnoreExitValue = true
        }
        val nativeStrings = stringsOutput.toString()
        val stableSamplerMarkers = listOf(
            "sampler_config_profile=lami_stable_v1",
            "sampler_top_k=40",
            "sampler_top_p=0.9",
            "sampler_temperature=0.3",
            "sampler_seed=42",
            "thinking_control=raw_prompt_answer_only",
        )
        require(
            stringsResult.exitValue == 0 &&
                stableSamplerMarkers.all(nativeStrings::contains),
        ) {
            "customBuildExperimentDebug requires stable NPU sampler markers. " +
                "missing=${stableSamplerMarkers.filterNot(nativeStrings::contains)} " +
                "file=${litertLmJni.absolutePath} strings_error=${stringsError.toString().take(400)}"
        }
    }
}

tasks.matching {
    it.name == "mergeCustomBuildExperimentDebugJniLibFolders"
}.configureEach {
    dependsOn("buildQairt244AppJniSmokeCustomBuildExperimentDebugJni")
    dependsOn("verifyQairt244CustomBuildExperimentDebugNativeLibs")
}

tasks.register("verifyQairt244CustomBuildExperimentDebugApkNpuJni") {
    group = "verification"
    description = "Verifies the packaged custom NPU JNI is byte-identical to the staged stable-sampler artifact."
    dependsOn("assembleCustomBuildExperimentDebug")

    doLast {
        val stagedJni = qairt244StandardDebugNativeSourceDir
            .file("liblami_qairt244_npu_jni.so")
            .asFile
        require(stagedJni.isFile) {
            "staged custom NPU JNI is missing: ${stagedJni.absolutePath}"
        }
        val apkCandidates = fileTree(
            layout.buildDirectory.dir("outputs/apk/customBuildExperiment/debug"),
        ) {
            include("*.apk")
        }.files.sortedBy(File::getName)
        require(apkCandidates.size == 1) {
            "expected one customBuildExperimentDebug APK, found=${apkCandidates.map(File::getName)}"
        }
        val apk = apkCandidates.single()
        val apkJniBytes = ZipFile(apk).use { zip ->
            val entry = zip.getEntry("lib/arm64-v8a/liblami_qairt244_npu_jni.so")
                ?: error("packaged custom NPU JNI is missing from ${apk.absolutePath}")
            zip.getInputStream(entry).use { it.readBytes() }
        }
        val stagedJniBytes = stagedJni.readBytes()
        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { byte -> "%02x".format(byte) }
        val stagedSha256 = sha256(stagedJniBytes)
        val apkSha256 = sha256(apkJniBytes)
        require(stagedJniBytes.contentEquals(apkJniBytes)) {
            "packaged custom NPU JNI differs from staged artifact: " +
                "staged_sha256=$stagedSha256 apk_sha256=$apkSha256 apk=${apk.absolutePath}"
        }
        logger.lifecycle(
            "qairt244_custom_apk_npu_jni_verified=true sha256=$apkSha256 apk=${apk.absolutePath}",
        )
    }
}

tasks.register("dumpStandardDebugApkNativeLibs") {
    group = "verification"
    description = "Dumps final standardDebug APK arm64-v8a native libraries with size, sha256, and likely source."
    dependsOn("assembleStandardDebug")

    doLast {
        exec {
            commandLine(
                "bash",
                rootProject.file("scripts/dump_standard_debug_apk_native_libs.sh").absolutePath,
                layout.buildDirectory.file("outputs/apk/standard/debug/app-standard-debug.apk").get().asFile.absolutePath,
            )
        }
    }
}

tasks.register("compareStandardDebugApkNativeLibsWithEdgeGallery") {
    group = "verification"
    description = "Compares Edge Gallery APK arm64-v8a native libraries with LAMI standardDebug."
    dependsOn("assembleStandardDebug")

    doLast {
        val edgeGalleryApk = providers.gradleProperty("edgeGalleryApk").orNull
            ?: System.getenv("EDGE_GALLERY_APK")?.trim()
        require(!edgeGalleryApk.isNullOrBlank()) {
            "Set -PedgeGalleryApk=/path/to/gallery.apk or EDGE_GALLERY_APK=/path/to/gallery.apk"
        }
        exec {
            commandLine(
                "bash",
                rootProject.file("scripts/compare_edge_gallery_lami_apk_native_libs.sh").absolutePath,
                edgeGalleryApk,
                layout.buildDirectory.file("outputs/apk/standard/debug/app-standard-debug.apk").get().asFile.absolutePath,
            )
        }
    }
}

afterEvaluate {
    if (tasks.findByName("compileDebugKotlin") == null && tasks.findByName("compileStandardDebugKotlin") != null) {
        tasks.register("compileDebugKotlin") {
            group = "build"
            description = "Compatibility alias for the standard debug Kotlin compile task."
            dependsOn("compileStandardDebugKotlin")
        }
    }
    if (tasks.findByName("assembleDebug") == null && tasks.findByName("assembleStandardDebug") != null) {
        tasks.register("assembleDebug") {
            group = "build"
            description = "Compatibility alias for the standard debug assemble task."
            dependsOn("assembleStandardDebug")
        }
    }
}

tasks.register("copyQnnNpuNativeLibsFromQairt") {
    group = "setup"
    description = "Copies local QAIRT and LiteRT Qualcomm dispatch libraries into app/src/main/jniLibs/arm64-v8a."
    doLast {
        val qairtRoot = System.getenv("QAIRT_ROOT")?.trim().orEmpty()
        require(qairtRoot.isNotEmpty()) {
            "QAIRT_ROOT is required. Example: QAIRT_ROOT=~/qairt/2.34.0.250424 ./gradlew :app:copyQnnNpuNativeLibsFromQairt"
        }
        val qairtLibDir = File(qairtRoot).resolve("lib/aarch64-android")
        require(qairtLibDir.isDirectory) {
            "QAIRT Android library directory not found: ${qairtLibDir.absolutePath}"
        }

        val targetDir = qnnNpuArm64LibDir.asFile
        targetDir.mkdirs()
        val qairtLibraries = qairtLibDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.extension == "so" &&
                    (file.name in requiredQnnRuntimeLibs ||
                        file.name.startsWith("libQnnHtpV") ||
                        file.name.contains("skel", ignoreCase = true))
            }
            .orEmpty()
        require(qairtLibraries.isNotEmpty()) {
            "No QNN/HTP runtime libraries found in ${qairtLibDir.absolutePath}"
        }
        copy {
            from(qairtLibraries)
            into(targetDir)
        }

        val dispatchPath = providers.gradleProperty("litertQualcommDispatchSo").orNull
            ?: System.getenv("LITERT_QUALCOMM_DISPATCH_SO")?.trim()
        if (!dispatchPath.isNullOrBlank()) {
            val dispatchFile = File(dispatchPath)
            require(dispatchFile.isFile && dispatchFile.extension == "so") {
                "LiteRT Qualcomm dispatch API library not found: ${dispatchFile.absolutePath}"
            }
            copy {
                from(dispatchFile)
                into(targetDir)
            }
        } else {
            println("LiteRT Qualcomm dispatch API library not copied. Set -PlitertQualcommDispatchSo=/path/to/lib...so or LITERT_QUALCOMM_DISPATCH_SO.")
        }
        println("Copied ${qairtLibraries.size} QAIRT libraries into ${targetDir.absolutePath}")
    }
}

tasks.matching { task ->
    task.name.startsWith("merge") && task.name.endsWith("DebugJniLibFolders")
}.configureEach {
    dependsOn("buildQnnDirectProbeDebugJni")
    dependsOn("buildNpuPersistentHolderStubDebugJni")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}


// Keep the pinned GenieX runtime and device libraries, and rebuild its projector
// scheduler and llama.cpp plugin with the OpenCL fallback.
val genieXAndroidAar by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val genieXNativeBuildScript = rootProject.layout.projectDirectory.file("scripts/build_geniex_android_replacements.py")
val genieXNativePatches = rootProject.layout.projectDirectory.dir("patches/geniex-0.10.0")
val genieXNativeSourceCache = layout.buildDirectory.dir("intermediates/geniex/source-archives")
val genieXPatchedLibraries = layout.buildDirectory.dir("generated/geniex-native/arm64-v8a")
val genieXNativeReplacements = listOf("libgeniex_plugin_llama_cpp.so", "libmtmd.so")
val genieXAndroidNdk = androidComponents.sdkComponents.ndkDirectory
val genieXBuildJobs = gradle.startParameter.maxWorkerCount.coerceIn(1, 8)
val buildGenieXNative by tasks.registering(Exec::class) {
    inputs.files(genieXAndroidAar)
    inputs.file(genieXNativeBuildScript)
    inputs.dir(genieXNativePatches)
    inputs.property("ndkVersion", genieXAndroidNdkVersion)
    outputs.files(genieXPatchedLibraries.map { dir -> genieXNativeReplacements.map { dir.file(it) } })
    doFirst {
        commandLine(
            "python3", genieXNativeBuildScript.asFile.absolutePath,
            "--aar", genieXAndroidAar.singleFile.absolutePath,
            "--ndk", genieXAndroidNdk.get().asFile.absolutePath,
            "--source-cache", genieXNativeSourceCache.get().asFile.absolutePath,
            "--output", genieXPatchedLibraries.get().asFile.absolutePath,
            "--jobs", genieXBuildJobs.toString(),
        )
    }
}
val packageGenieXAndroid by tasks.registering(Zip::class) {
    dependsOn(buildGenieXNative)
    archiveFileName.set("geniex-android-llama.aar")
    destinationDirectory.set(layout.buildDirectory.dir("generated/geniex"))
    from({ zipTree(genieXAndroidAar.singleFile) }) {
        // LiteRT owns the app's libQnn* libraries.
        exclude("jni/**/libQnn*.so")
        exclude(genieXNativeReplacements.map { "jni/arm64-v8a/$it" })
    }
    from(genieXPatchedLibraries) {
        into("jni/arm64-v8a")
        include(genieXNativeReplacements)
    }
}

val verifyTokenizerOnlyDiagnosticArtifact by tasks.registering {
    onlyIf { tokenizerOnlyPackaged }
    doLast {
        val artifact = file(tokenizerOnlyArtifactDir.get())
        val manifestFile = File(artifact, "manifest.json")
        val manifest = groovy.json.JsonSlurper().parse(manifestFile) as Map<*, *>
        require(manifest["sentencepiece_commit"] == "31646a467d2051eb904e0b45de3a73e91fe1c1e3")
        require(manifest["abi"] == "arm64-v8a")
        val files = File(artifact, "jniLibs").walkTopDown().filter { it.isFile }.map { it.relativeTo(File(artifact, "jniLibs")).invariantSeparatorsPath }.toSet()
        require(files == setOf("arm64-v8a/liblami_tokenizer_only.so")) { "Tokenizer artifact must contain only its own library" }
        val library = File(artifact, "jniLibs/arm64-v8a/liblami_tokenizer_only.so")
        val actual = MessageDigest.getInstance("SHA-256").digest(library.readBytes()).joinToString("") { "%02x".format(it) }
        require(manifest["sha256"] == actual) { "Tokenizer JNI checksum mismatch" }
        require(File(artifact, "notices/tokenizer_only/LICENSE").isFile) { "Tokenizer license missing" }
    }
}
tasks.matching { it.name == "mergeStandardDebugNativeLibs" || it.name == "mergeStandardDebugAssets" }.configureEach {
    dependsOn(verifyTokenizerOnlyDiagnosticArtifact)
}

// AGP's merged folder tasks must invalidate when this optional external input
// is enabled/disabled, even when their conventional source-set paths are unchanged.
tasks.matching { it.name == "mergeStandardDebugJniLibFolders" || it.name == "mergeStandardDebugAssets" }.configureEach {
    inputs.property("tokenizerOnlyPackaged", tokenizerOnlyPackaged)
    if (tokenizerOnlyPackaged) {
        val subdirectory = if (name == "mergeStandardDebugAssets") "notices" else "jniLibs"
        inputs.dir(file(tokenizerOnlyArtifactDir.get()).resolve(subdirectory))
    }
}

val voiceAuditionRuntimeScript = rootProject.layout.projectDirectory.file("scripts/prepare_voice_audition_runtime.py")
val localStreamingSherpa = rootProject.layout.projectDirectory
    .file("artifacts/voice-audition/sherpa-onnx-1.13.6-lami-stream.aar").asFile
val localAutoLanguageSherpa = rootProject.layout.projectDirectory
    .file("artifacts/voice-audition/sherpa-onnx-1.13.6-lami-stream-gpu6.aar").asFile
val localGpuStreamingSherpa = rootProject.layout.projectDirectory
    .file("artifacts/voice-audition/sherpa-onnx-1.13.6-lami-stream-gpu5.aar").asFile
val localVoiceAuditionSherpas = listOf(localAutoLanguageSherpa, localGpuStreamingSherpa, localStreamingSherpa)
val voiceAuditionSherpaOverride = providers.gradleProperty("lami.voiceAuditionSherpaAar").map { rootProject.file(it) }
    .orElse(providers.provider {
        localVoiceAuditionSherpas.firstOrNull { it.isFile } ?: runCatching {
            // Linked worktrees can share the main checkout's locally built voice runtime.
            val commonDir = providers.exec {
                commandLine("git", "rev-parse", "--path-format=absolute", "--git-common-dir")
                isIgnoreExitValue = true
            }.standardOutput.asText.get().trim()
            val checkout = File(commonDir).takeIf { it.name == ".git" && it.isDirectory }?.parentFile
            checkout?.let { directory ->
                localVoiceAuditionSherpas.map { directory.resolve("artifacts/voice-audition/${it.name}") }
                    .firstOrNull { it.isFile }
            }
        }.getOrNull()
    })
val voiceAuditionSherpaAar = layout.buildDirectory.file("generated/voice-audition/sherpa-onnx-1.13.6.aar")
val prepareVoiceAuditionRuntime by tasks.registering(Exec::class) {
    inputs.file(voiceAuditionRuntimeScript)
    inputs.files(voiceAuditionSherpaOverride.map { listOf(it) }.orElse(emptyList()))
    outputs.file(voiceAuditionSherpaAar)
    doFirst {
        val args = mutableListOf(
            "python3", voiceAuditionRuntimeScript.asFile.absolutePath,
            "--output", voiceAuditionSherpaAar.get().asFile.absolutePath,
        )
        voiceAuditionSherpaOverride.orNull?.let { args.addAll(listOf("--override", it.absolutePath)) }
        commandLine(args)
    }
}

val haasJniRoot = layout.buildDirectory.dir("generated/haasAsrJniLibs")
val haasAsrBuilder = rootProject.layout.projectDirectory.file("scripts/voice/build_haas_asr_android.sh")
val haasAbis = listOf("arm64-v8a", "x86_64")
val buildHaasAsrJni by tasks.registering(Exec::class) {
    inputs.files(haasAsrBuilder, layout.projectDirectory.file("src/main/cpp/lami_haas_asr.cpp"),
        layout.projectDirectory.file("src/main/cpp/lami_litert_gpu.h"))
    inputs.property("ndkVersion", genieXAndroidNdkVersion)
    outputs.files(haasJniRoot.map { directory ->
        haasAbis.map { abi -> directory.file("$abi/liblami_haas_asr_jni.so") }
    })
    doFirst {
        commandLine("bash", haasAsrBuilder.asFile.absolutePath,
            genieXAndroidNdk.get().asFile.absolutePath, haasJniRoot.get().asFile.absolutePath)
    }
}
val suppliedHaasJni = haasJniDir.orNull?.let { path ->
    file(path).also { directory ->
        require(haasAbis.any { directory.resolve("$it/liblami_haas_asr_jni.so").isFile }) {
            "Build the Haas JNI before setting lami.haasJniDir"
        }
    }
}
if (suppliedHaasJni != null) {
    android.sourceSets.getByName("main").jniLibs.srcDir(suppliedHaasJni)
} else {
    android.sourceSets.getByName("main").jniLibs.srcDir(haasJniRoot)
    tasks.matching { it.name.endsWith("JniLibFolders") || it.name.endsWith("NativeLibs") }.configureEach {
        dependsOn(buildHaasAsrJni)
    }
}

val voiceAuditionJniRoot = layout.buildDirectory.dir("generated/voiceAuditionJniLibs")
val speechQualityAssets = layout.buildDirectory.dir("generated/speechQualityAssets")
val speechQualityManifest = layout.projectDirectory.file("src/main/assets/speech_quality/asr/manifest.json")
val speechQualityAssetScript = rootProject.layout.projectDirectory.file("scripts/prepare_speech_quality_assets.py")
val speechQualityOfflineBuild = gradle.startParameter.isOffline
val prepareSpeechQualityAssets by tasks.registering(Exec::class) {
    inputs.files(speechQualityManifest, speechQualityAssetScript)
    outputs.dir(speechQualityAssets)
    doFirst {
        val args = mutableListOf("python3", speechQualityAssetScript.asFile.absolutePath,
            "--manifest", speechQualityManifest.asFile.absolutePath,
            "--cache", rootProject.layout.projectDirectory.dir("artifacts/speech-quality-asr").asFile.absolutePath,
            "--output", speechQualityAssets.get().dir("speech_quality/asr").asFile.absolutePath)
        if (speechQualityOfflineBuild) args += "--offline"
        commandLine(args)
    }
}
android.sourceSets.getByName("main").assets.srcDir(speechQualityAssets)
tasks.named("preBuild").configure { dependsOn(prepareSpeechQualityAssets) }
val speechPhonemeAssets = layout.buildDirectory.dir("generated/speechPhonemeAssets")
val prepareSpeechPhonemeAssets by tasks.registering(Exec::class) {
    val manifest = layout.projectDirectory.file("src/main/assets/speech_quality/phonemes/manifest.json")
    inputs.files(manifest, speechQualityAssetScript)
    outputs.dir(speechPhonemeAssets)
    doFirst {
        val args = mutableListOf("python3", speechQualityAssetScript.asFile.absolutePath,
            "--manifest", manifest.asFile.absolutePath,
            "--cache", rootProject.layout.projectDirectory.dir("artifacts/speech-quality-phonemes").asFile.absolutePath,
            "--output", speechPhonemeAssets.get().dir("speech_quality/phonemes").asFile.absolutePath)
        if (speechQualityOfflineBuild) args += "--offline"
        commandLine(args)
    }
}
android.sourceSets.getByName("main").assets.srcDir(speechPhonemeAssets)
tasks.named("preBuild").configure { dependsOn(prepareSpeechPhonemeAssets) }
val wakeWordAssets = layout.buildDirectory.dir("generated/wakeWordAssets")
val prepareWakeWordAssets by tasks.registering(Exec::class) {
    val manifest = layout.projectDirectory.file("src/main/assets/wake_word/manifest.json")
    inputs.files(manifest, speechQualityAssetScript)
    outputs.dir(wakeWordAssets)
    doFirst {
        val args = mutableListOf("python3", speechQualityAssetScript.asFile.absolutePath,
            "--manifest", manifest.asFile.absolutePath,
            "--cache", rootProject.layout.projectDirectory.dir("artifacts/wake-word-ja").asFile.absolutePath,
            "--output", wakeWordAssets.get().dir("wake_word").asFile.absolutePath)
        if (speechQualityOfflineBuild) args += "--offline"
        commandLine(args)
    }
}
android.sourceSets.getByName("main").assets.srcDir(wakeWordAssets)
tasks.named("preBuild").configure { dependsOn(prepareWakeWordAssets) }

// Only the small, open-source enrollment helper belongs in the isolated shell process's
// classpath. Qualcomm's runtime, models and libraries are obtained from the device at runtime.
val svaAndroidJar = androidComponents.sdkComponents.sdkDirectory.map { it.file("platforms/android-36/android.jar") }
val compileSvaTrainer by tasks.registering(JavaCompile::class) {
    source(fileTree("src/svaTrainer/java") { include("**/*.java") })
    classpath = files(svaAndroidJar)
    options.release.set(11)
    destinationDirectory.set(layout.buildDirectory.dir("intermediates/svaTrainer/classes"))
}
val jarSvaTrainerClasses by tasks.registering(Jar::class) {
    from(compileSvaTrainer.flatMap { it.destinationDirectory })
    archiveFileName.set("trainer-classes.jar")
    destinationDirectory.set(layout.buildDirectory.dir("intermediates/svaTrainer"))
}
val svaTrainerAssets = layout.buildDirectory.dir("generated/svaTrainerAssets")
val prepareSvaTrainer by tasks.registering(Exec::class) {
    inputs.file(jarSvaTrainerClasses.flatMap { it.archiveFile })
    inputs.file(svaAndroidJar)
    outputs.dir(svaTrainerAssets)
    doFirst {
        val sdk = androidComponents.sdkComponents.sdkDirectory.get().asFile
        val d8 = sdk.resolve("build-tools/36.0.0").resolve(if (System.getProperty("os.name").startsWith("Windows")) "d8.bat" else "d8")
        val output = svaTrainerAssets.get().file("sva/trainer.jar").asFile
        output.parentFile.mkdirs()
        commandLine(d8, "--min-api", "34", "--lib", svaAndroidJar.get().asFile, "--output", output,
            jarSvaTrainerClasses.get().archiveFile.get().asFile)
    }
}
android.sourceSets.getByName("main").assets.srcDir(svaTrainerAssets)
tasks.named("preBuild").configure { dependsOn(prepareSvaTrainer) }

val smartTurnAssets = layout.buildDirectory.dir("generated/smartTurnAssets")
val prepareSmartTurnAssets by tasks.registering(Exec::class) {
    val manifest = layout.projectDirectory.file("src/main/assets/smart_turn/manifest.json")
    inputs.files(manifest, speechQualityAssetScript)
    outputs.dir(smartTurnAssets)
    doFirst {
        val args = mutableListOf(
            "python3", speechQualityAssetScript.asFile.absolutePath,
            "--manifest", manifest.asFile.absolutePath,
            "--cache", rootProject.layout.projectDirectory.dir("artifacts/smart-turn-model").asFile.absolutePath,
            "--output", smartTurnAssets.get().dir("smart_turn").asFile.absolutePath,
        )
        if (speechQualityOfflineBuild) args += "--offline"
        commandLine(args)
    }
}
android.sourceSets.getByName("main").assets.srcDir(smartTurnAssets)
tasks.named("preBuild").configure { dependsOn(prepareSmartTurnAssets) }
val liveSpeakerAssets = layout.buildDirectory.dir("generated/liveSpeakerAssets")
val prepareLiveSpeakerAssets by tasks.registering(Exec::class) {
    val manifest = layout.projectDirectory.file("src/main/assets/live_speaker/manifest.json")
    inputs.files(manifest, speechQualityAssetScript)
    outputs.dir(liveSpeakerAssets)
    doFirst {
        val args = mutableListOf(
            "python3", speechQualityAssetScript.asFile.absolutePath,
            "--manifest", manifest.asFile.absolutePath,
            "--cache", rootProject.layout.projectDirectory.dir("artifacts/live-speaker-model").asFile.absolutePath,
            "--output", liveSpeakerAssets.get().dir("live_speaker").asFile.absolutePath,
        )
        if (speechQualityOfflineBuild) args += "--offline"
        commandLine(args)
    }
}
android.sourceSets.getByName("main").assets.srcDir(liveSpeakerAssets)
tasks.named("preBuild").configure { dependsOn(prepareLiveSpeakerAssets) }
android.sourceSets.getByName("main").jniLibs.srcDir(voiceAuditionJniRoot)
val buildVoiceAuditionJni by tasks.registering {
    val kokoroSource = layout.projectDirectory.file("src/main/cpp/lami_kokoro_scratch_ort.cpp")
    val matrixSource = layout.projectDirectory.file("src/main/cpp/lami_voice_matrix.cpp")
    val qwenLiteRtSource = layout.projectDirectory.file("src/main/cpp/lami_qwen_litert_decoder.cpp")
    val qwenStatefulLiteRtSource = layout.projectDirectory.file("src/main/cpp/lami_qwen_litert_stateful_decoder.cpp")
    val speechPhonemeSource = layout.projectDirectory.file("src/main/cpp/lami_speech_phonemes.cpp")
    val smartTurnSource = layout.projectDirectory.file("src/main/cpp/lami_smart_turn.cpp")
    val smartTurnFeatures = layout.projectDirectory.file("src/main/cpp/lami_smart_turn_features.h")
    val liveSpeakerIsolationSource = layout.projectDirectory.file("src/main/cpp/lami_live_speaker_isolation.cpp")
    inputs.files(kokoroSource, matrixSource, qwenLiteRtSource, qwenStatefulLiteRtSource, speechPhonemeSource,
        smartTurnSource, smartTurnFeatures, liveSpeakerIsolationSource)
    inputs.dir(layout.projectDirectory.dir("src/main/cpp/ort27"))
    inputs.property("ndkVersion", genieXAndroidNdkVersion)
    val targets = mapOf("arm64-v8a" to "aarch64", "x86_64" to "x86_64")
    outputs.files(voiceAuditionJniRoot.map { directory ->
        targets.keys.flatMap { abi ->
            listOf("lami_kokoro_scratch", "lami_voice_matrix", "lami_qwen_litert_decoder", "lami_qwen_litert_stateful_decoder",
                "lami_speech_phonemes", "lami_smart_turn", "lami_live_speaker_isolation")
                .map { directory.file("$abi/lib$it.so") }
        }
    })
    doLast {
        val ndk = genieXAndroidNdk.get().asFile
        val compiler = ndk.resolve("toolchains/llvm/prebuilt").listFiles().orEmpty()
            .flatMap { listOf(it.resolve("bin/clang++"), it.resolve("bin/clang++.exe")) }
            .firstOrNull { it.isFile }
            ?: error("Android NDK C++ compiler required for voice audition")
        for ((abi, target) in targets) {
            val outputDir = voiceAuditionJniRoot.get().dir(abi).asFile
            outputDir.mkdirs()
            exec {
                commandLine(compiler.absolutePath, "--target=$target-linux-android34", "-shared", "-fPIC", "-std=c++17", "-O3",
                    "-fvisibility=hidden", "-fvisibility-inlines-hidden", "-Wl,--exclude-libs,ALL",
                    "-static-libstdc++", "-Wl,-z,max-page-size=16384", "-ldl", "-landroid",
                    smartTurnSource.asFile.absolutePath, "-o", outputDir.resolve("liblami_smart_turn.so").absolutePath)
            }
            exec {
                commandLine(compiler.absolutePath, "--target=$target-linux-android34", "-shared", "-fPIC", "-std=c++17", "-O2",
                    "-fvisibility=hidden", "-fvisibility-inlines-hidden", "-Wl,--exclude-libs,ALL",
                    "-static-libstdc++", "-Wl,-z,max-page-size=16384", "-ldl", "-landroid",
                    liveSpeakerIsolationSource.asFile.absolutePath, "-o", outputDir.resolve("liblami_live_speaker_isolation.so").absolutePath)
            }
            exec {
                commandLine(compiler.absolutePath, "--target=$target-linux-android34", "-shared", "-fPIC", "-std=c++17", "-O2",
                    "-fvisibility=hidden", "-fvisibility-inlines-hidden", "-Wl,--exclude-libs,ALL",
                    "-static-libstdc++", "-Wl,-z,max-page-size=16384", "-ldl",
                    speechPhonemeSource.asFile.absolutePath, "-o", outputDir.resolve("liblami_speech_phonemes.so").absolutePath)
            }
            exec {
                commandLine(
                    compiler.absolutePath, "--target=$target-linux-android34", "-shared", "-fPIC", "-std=c++17", "-O2",
                    "-fvisibility=hidden", "-fvisibility-inlines-hidden", "-Wl,--exclude-libs,ALL",
                    "-static-libstdc++", "-Wl,-z,max-page-size=16384", "-ldl",
                    kokoroSource.asFile.absolutePath, "-o", outputDir.resolve("liblami_kokoro_scratch.so").absolutePath,
                )
            }
            exec {
                commandLine(
                    compiler.absolutePath, "--target=$target-linux-android34", "-shared", "-fPIC", "-std=c++17", "-O3",
                    "-ffp-contract=off", "-fno-fast-math", "-fno-exceptions", "-fno-rtti", "-nostdlib++",
                    "-Wl,--build-id=sha1", "-Wl,-z,max-page-size=16384",
                    matrixSource.asFile.absolutePath, "-o", outputDir.resolve("liblami_voice_matrix.so").absolutePath,
                )
            }
            exec {
                commandLine(
                    compiler.absolutePath, "--target=$target-linux-android34", "-shared", "-fPIC", "-std=c++17", "-O2",
                    "-fvisibility=hidden", "-fvisibility-inlines-hidden", "-Wl,--exclude-libs,ALL",
                    "-static-libstdc++", "-Wl,-z,max-page-size=16384", "-ldl",
                    qwenLiteRtSource.asFile.absolutePath, "-o", outputDir.resolve("liblami_qwen_litert_decoder.so").absolutePath,
                )
            }
            exec {
                commandLine(
                    compiler.absolutePath, "--target=$target-linux-android34", "-shared", "-fPIC", "-std=c++17", "-O2",
                    "-fvisibility=hidden", "-fvisibility-inlines-hidden", "-Wl,--exclude-libs,ALL",
                    "-static-libstdc++", "-Wl,-z,max-page-size=16384", "-ldl",
                    qwenStatefulLiteRtSource.asFile.absolutePath, "-o", outputDir.resolve("liblami_qwen_litert_stateful_decoder.so").absolutePath,
                )
            }
        }
    }
}
tasks.matching { it.name.endsWith("JniLibFolders") || it.name.endsWith("NativeLibs") }.configureEach {
    dependsOn(buildVoiceAuditionJni)
}

val qwenBf16Builder = rootProject.layout.projectDirectory.file("scripts/voice/build_qwen3_tts_bf16_android.py")
val qwenBf16Sources = rootProject.layout.projectDirectory.dir("scripts/voice/qwen3_tts_bf16_runner")
val qwenBf16Linear = rootProject.layout.projectDirectory.file("scripts/voice/qwen3_tts_bf16_linear.h")
val qwenBf16Prebuilt = providers.gradleProperty("lami.qwenBf16RuntimeSo").map { rootProject.file(it) }
val qwenBf16PrebuiltSha = providers.gradleProperty("lami.qwenBf16RuntimeSha256").orElse("")
val qwenBf16Checkout = providers.gradleProperty("lami.qwenBf16ExecuTorchSource").map { rootProject.file(it) }
val qwenBf16Fetch = providers.gradleProperty("lami.qwenBf16FetchSource").map(String::toBooleanStrict).orElse(false)
val qwenBf16CodegenPython = providers.gradleProperty("lami.qwenBf16Python").orElse("python3")
val qwenBf16Work = layout.buildDirectory.dir("intermediates/qwen-bf16-native")
val qwenBf16JniRoot = layout.buildDirectory.dir("generated/qwenBf16JniLibs")
android.sourceSets.getByName("main").jniLibs.srcDir(qwenBf16JniRoot)

val prepareQwenBf16Runtime by tasks.registering(Exec::class) {
    description = "Builds or verifies the isolated arm64 Qwen BF16 Code Predictor JNI library."
    inputs.file(qwenBf16Builder)
    inputs.files(qwenBf16Linear, qwenBf16Sources.file("CMakeLists.txt"), qwenBf16Sources.file("runner.cpp"))
    inputs.files(qwenBf16Prebuilt.map { listOf(it) }.orElse(emptyList()))
    inputs.property("prebuiltSha256", qwenBf16PrebuiltSha)
    inputs.property("checkoutPath", qwenBf16Checkout.map { it.absolutePath }.orElse(""))
    inputs.property("fetchSource", qwenBf16Fetch)
    inputs.property("codegenPython", qwenBf16CodegenPython)
    inputs.property("ndkVersion", genieXAndroidNdkVersion)
    outputs.dir(qwenBf16JniRoot)
    localState.register(qwenBf16Work)
    doFirst {
        val args = mutableListOf(
            "python3", qwenBf16Builder.asFile.absolutePath,
            "--work", qwenBf16Work.get().asFile.absolutePath,
            "--output", qwenBf16JniRoot.get().asFile.absolutePath,
        )
        qwenBf16Prebuilt.orNull?.let { args.addAll(listOf("--prebuilt", it.absolutePath)) }
        qwenBf16PrebuiltSha.get().takeIf { it.isNotEmpty() }?.let { args.addAll(listOf("--prebuilt-sha256", it)) }
        qwenBf16Checkout.orNull?.let { args.addAll(listOf("--executorch-source", it.absolutePath)) }
        if (qwenBf16Fetch.get()) args.add("--fetch-source")
        if (qwenBf16Prebuilt.isPresent || qwenBf16Checkout.isPresent || qwenBf16Fetch.get()) {
            args.addAll(listOf("--ndk", genieXAndroidNdk.get().asFile.absolutePath))
        }
        args.addAll(listOf("--codegen-python", qwenBf16CodegenPython.get(), "--jobs", genieXBuildJobs.toString()))
        commandLine(args)
    }
}
tasks.matching { it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(prepareQwenBf16Runtime)
}

// Optional, hash-pinned realtime Qwen runtime; legacy exact/GPU libraries are unchanged.
val qwenRealtimeBuilder = rootProject.layout.projectDirectory.file("scripts/voice/prepare_qwen_realtime_android.py")
val qwenRealtimeBundle = providers.gradleProperty("lami.qwenRealtimeBundle").map { rootProject.file(it) }
val qwenRealtimeManifestSha = providers.gradleProperty("lami.qwenRealtimeManifestSha256").orElse("")
val qwenRealtimeJniRoot = layout.buildDirectory.dir("generated/qwenRealtimeJniLibs")
android.sourceSets.getByName("main").jniLibs.srcDir(qwenRealtimeJniRoot)
val prepareQwenRealtimeRuntime by tasks.registering(Exec::class) {
    description = "Verifies and stages optional ARM64 Qwen realtime Talker and Q4 predictor libraries."
    inputs.file(qwenRealtimeBuilder)
    inputs.files(qwenRealtimeBundle.map { listOf(it) }.orElse(emptyList()))
    inputs.property("manifestSha256", qwenRealtimeManifestSha)
    outputs.dir(qwenRealtimeJniRoot)
    doFirst {
        val args = mutableListOf("python3", qwenRealtimeBuilder.asFile.absolutePath,
            "--output", qwenRealtimeJniRoot.get().asFile.absolutePath)
        qwenRealtimeBundle.orNull?.let { args.addAll(listOf("--bundle", it.absolutePath)) }
        qwenRealtimeManifestSha.get().takeIf { it.isNotEmpty() }?.let {
            args.addAll(listOf("--manifest-sha256", it))
        }
        commandLine(args)
    }
}
tasks.matching { it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(prepareQwenRealtimeRuntime)
}

val qwenBenchmarkJniRoot = layout.buildDirectory.dir("generated/qwenOrtBenchmarkJniLibs")
android.sourceSets.getByName("debug").jniLibs.srcDir(qwenBenchmarkJniRoot)

// Reuse only the tokenizer bridge. Build the HTP JNI from source against the
// pinned QAIRT SDK so an old staged 2.47 bridge cannot enter a new APK.
// Model/tokenizer data and the complete QAIRT bundle remain in private files.
val layaJniOverride = providers.gradleProperty("lami.layaJniDir").map { rootProject.file(it) }.orNull
val defaultLayaJniDir = rootProject.file("artifacts/laya-tokenizer-native")
val layaTokenizerJniPath = "arm64-v8a/liblami_laya_tokenizer.so"
fun hasLayaTokenizerJni(directory: File): Boolean =
    directory.resolve(layaTokenizerJniPath).let { it.isFile && it.length() > 0 }
val layaJniInput = layaJniOverride ?: defaultLayaJniDir.takeIf(::hasLayaTokenizerJni)
if (layaJniInput != null) {
    require(hasLayaTokenizerJni(layaJniInput)) { "The lami.layaJniDir directory must contain the arm64 Laya tokenizer JNI library." }
    val layaQairtSdk = providers.gradleProperty("lami.layaQairtSdkDir")
        .orElse(providers.environmentVariable("QAIRT_SDK_ROOT"))
        .orElse("${System.getProperty("user.home")}/compose/qairt/workspace/sdk/qairt/2.50.40.260831")
    val layaHtpJniOutput = layout.buildDirectory.dir("generated/layaHtpJniLibs")
    val layaBuildScript = rootProject.file("scripts/build_laya_htp_jni.sh")
    val buildLayaHtpJni by tasks.registering(Exec::class) {
        inputs.file(layaBuildScript)
        inputs.file(layout.projectDirectory.file("src/main/cpp/lami_laya_htp.cpp"))
        inputs.dir(layaQairtSdk.map { File(it, "include/QNN") })
        inputs.property("ndkVersion", genieXAndroidNdkVersion)
        outputs.file(layaHtpJniOutput.map { it.file("arm64-v8a/liblami_laya_htp_jni.so") })
        doFirst {
            environment("QAIRT_SDK_ROOT", layaQairtSdk.get())
            environment("ANDROID_NDK_ROOT", genieXAndroidNdk.get().asFile.absolutePath)
            commandLine("bash", layaBuildScript.absolutePath,
                layaHtpJniOutput.get().file("arm64-v8a/liblami_laya_htp_jni.so").asFile.absolutePath)
        }
    }
    val layaJniOutput = layout.buildDirectory.dir("generated/layaQairt250JniLibs")
    val stageLayaJniLibs by tasks.registering(Sync::class) {
        dependsOn(buildLayaHtpJni)
        from(layaJniInput) { include(layaTokenizerJniPath) }
        from(layaHtpJniOutput) { include("arm64-v8a/liblami_laya_htp_jni.so") }
        into(layaJniOutput)
    }
    android.sourceSets.getByName(if (layaJniOverride == null) "standardDebug" else "debug")
        .jniLibs.srcDir(layaJniOutput)
    tasks.matching {
        it.name == "mergeStandardDebugJniLibFolders" ||
            (layaJniOverride != null && it.name.endsWith("DebugJniLibFolders"))
    }.configureEach { dependsOn(stageLayaJniLibs) }

    // A successful incremental merge can still retain an old bridge in a reused
    // build directory. Verify the actual APK, including when packaging is up-to-date.
    val verifyLayaQairt250StandardDebugApk by tasks.registering {
        group = "verification"
        dependsOn("packageStandardDebug")
        doLast {
            val apk = layout.buildDirectory.file("outputs/apk/standard/debug/app-standard-debug.apk").get().asFile
            ZipFile(apk).use { archive ->
                val entry = requireNotNull(archive.getEntry("lib/arm64-v8a/liblami_laya_htp_jni.so")) {
                    "The Standard Debug APK is missing the Laya HTP JNI bridge"
                }
                val contents = archive.getInputStream(entry).use { it.readBytes() }.toString(Charsets.ISO_8859_1)
                require(contents.contains("v2.50.40.260831140417") && !contents.contains("QAIRT 2.47")) {
                    "The packaged Laya HTP JNI is stale; rebuild the native merge outputs before deployment"
                }
            }
        }
    }
    tasks.matching { it.name == "assembleStandardDebug" }.configureEach {
        dependsOn(verifyLayaQairt250StandardDebugApk)
    }
}

val buildQwenBenchmarkJni by tasks.registering {
    val source = layout.projectDirectory.file("src/debug/cpp/lami_qwen_ort_decoder.cpp")
    val sourceDir = layout.projectDirectory.dir("src/debug/cpp")
    val headers = layout.projectDirectory.dir("src/main/cpp")
    val targets = mapOf("arm64-v8a" to "aarch64", "x86_64" to "x86_64")
    inputs.file(source)
    inputs.files(fileTree(sourceDir.asFile) { include("*qwen*.h") })
    inputs.dir(headers.dir("ort27"))
    inputs.property("ndkVersion", genieXAndroidNdkVersion)
    outputs.files(qwenBenchmarkJniRoot.map { output ->
        targets.keys.map { abi -> output.file("$abi/liblami_qwen_ort_decoder.so") }
    })
    doLast {
        val compiler = genieXAndroidNdk.get().asFile.resolve("toolchains/llvm/prebuilt").listFiles().orEmpty()
            .flatMap { listOf(it.resolve("bin/clang++"), it.resolve("bin/clang++.exe")) }
            .firstOrNull { it.isFile } ?: error("Android NDK C++ compiler required for Qwen benchmark")
        for ((abi, target) in targets) {
            val directory = qwenBenchmarkJniRoot.get().dir(abi).asFile
            directory.mkdirs()
            exec {
                commandLine(
                    compiler.absolutePath, "--target=$target-linux-android34", "-shared", "-fPIC", "-std=c++17", "-O2",
                    "-fvisibility=hidden", "-fvisibility-inlines-hidden", "-Wl,--exclude-libs,ALL", "-static-libstdc++",
                    "-Wl,-z,max-page-size=16384", "-ldl", "-I${headers.asFile.absolutePath}",
                    source.asFile.absolutePath, "-o", directory.resolve("liblami_qwen_ort_decoder.so").absolutePath,
                )
            }
        }
    }
}
tasks.matching { it.name.endsWith("DebugJniLibFolders") || it.name.endsWith("DebugNativeLibs") }.configureEach {
    dependsOn(buildQwenBenchmarkJni)
}

dependencies {
    genieXAndroidAar(variantOf(libs.geniex.android) { artifactType("aar") })
    implementation(files(packageGenieXAndroid.flatMap { it.archiveFile }).builtBy(packageGenieXAndroid))
    implementation(files(voiceAuditionSherpaAar).builtBy(prepareVoiceAuditionRuntime))
    implementation(project(":geniex-bridge"))
    implementation(project(":infrared"))
    implementation(project(":sva-adb"))

    implementation(libs.shizuku.api)
    // The app manifest references ShizukuProvider from this artifact.
    implementation(libs.shizuku.provider)
    implementation(libs.kuromoji)
    implementation(libs.androidx.camera.core)
    // CameraX loads this default camera backend through its manifest metadata.
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    implementation(libs.jsch)
    implementation(libs.mlkit.face.detection)
    implementation(libs.mlkit.text.recognition.japanese)
    implementation(libs.mediapipe.tasks.vision)

    implementation(libs.compose.markdown)
    implementation(libs.commonmark.core)
    implementation(libs.commonmark.strikethrough)
    implementation(libs.commonmark.tables)
    implementation(libs.androidx.navigation.compose)
    // Room 2.7 incorporates the former room-ktx APIs in room-runtime.
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)

    implementation(libs.retrofit.core)
    implementation(libs.retrofit.converter.gson)
    implementation(libs.gson)
    implementation(libs.okhttp)
    implementation(libs.okio)
    implementation(libs.google.play.services.auth)
    implementation(libs.google.play.services.tasks)
    implementation(libs.msal)
    implementation(libs.jsoup)
    implementation(libs.snakeyaml)
    implementation(libs.androidx.datastore.preferences)

    // Keep the explicit LiteRT-LM pins coupled to each variant's native ABI contract.
    add("standardDebugImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidDebugVersion")
    add("standardReleaseImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidReleaseVersion")
    add("npuExperimentImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidNpuExperimentDebugVersion")
    add("galleryStackExperimentImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidGalleryStackExperimentDebugVersion")
    add("galleryStackGpuProbeImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidGalleryStackGpuProbeDebugVersion")
    add("gpuRuntimeAlignmentProbeImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidGpuRuntimeAlignmentProbeDebugVersion")
    add("standardGpuRuntimeMinimalProbeImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidStandardGpuRuntimeMinimalProbeDebugVersion")
    add("standardGpuMinimalRuntimeCandidateImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidStandardGpuMinimalRuntimeCandidateDebugVersion")
    add("standardGpuNoConstraintProviderImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidStandardGpuNoConstraintProviderDebugVersion")
    add("galleryAlignedNpuProbeImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidGalleryAlignedNpuProbeDebugVersion")
    add("customBuildExperimentImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidCustomBuildExperimentDebugVersion")
    add("trueEngineNpuProbeImplementation", "com.google.ai.edge.litertlm:litertlm-android:$liteRtLmAndroidTrueEngineNpuProbeDebugVersion")
    // Only the experimental flavors use the Maven QNN delegate. The flavors
    // that stage their own Qualcomm runtime use those libraries instead.
    android.productFlavors.names.filter { it != "standard" }.forEach { flavor ->
        add("${flavor}Implementation", libs.qnn.litert.delegate)
        if (flavor !in stagedQnnRuntimeFlavors) {
            add("${flavor}Implementation", libs.qnn.runtime)
        }
    }
    if (standardDebugQairtEnabled) {
        add("standardDebugImplementation", files(standardQairtSdk.map { it.resolve("lib/android/qtld-release.aar") }))
    }
    if (standardNpuRuntimeEnabled.get()) {
        add("standardReleaseImplementation", files(standardQairtSdk.map { it.resolve("lib/android/qtld-release.aar") }))
    }
    implementation(libs.mediapipe.tasks.genai)
    implementation(libs.mediapipe.tasks.audio)
    implementation(libs.executorch)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.base)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.base)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.base)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.monitor)
    // The instrumentation APK resolves its own test runtime graph.
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
