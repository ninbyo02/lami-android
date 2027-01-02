package io.github.ninbyo02.lami.local

import android.content.Context
import android.os.Build
import android.util.Log
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.util.Locale

enum class QnnDelegateCreationPath {
    NOT_ATTEMPTED,
    OPTIONS,
    NO_ARG,
}

enum class QnnDelegateCloseStatus {
    NOT_ATTEMPTED,
    UNSUPPORTED,
    SUCCEEDED,
    FAILED,
}

/** [htpBackendRequested] records passing HTP options to the constructor. */
data class QnnDelegateProbeResult(
    val isSm8750Likely: Boolean,
    val socHints: List<String>,
    val qnnClassFound: Boolean,
    val qnnDelegateCreated: Boolean,
    val htpBackendRequested: Boolean,
    val nativeLibraryDirConfigured: Boolean,
    val errorClass: String?,
    val creationPath: QnnDelegateCreationPath = QnnDelegateCreationPath.NOT_ATTEMPTED,
    val closeStatus: QnnDelegateCloseStatus = QnnDelegateCloseStatus.NOT_ATTEMPTED,
) {
    internal fun logLines(): List<String> = listOf(
        "QNN probe: socHints=${socHints.joinToString(";").take(360)}",
        "QNN probe: classFound=$qnnClassFound",
        "QNN probe: delegateCreated=$qnnDelegateCreated",
        "QNN probe: htpBackendRequested=$htpBackendRequested",
        "QNN probe: creationPath=$creationPath",
        "QNN probe: closeStatus=$closeStatus",
        "QNN probe: nativeLibraryDirConfigured=$nativeLibraryDirConfigured",
        "QNN probe: error=${errorClass ?: "none"}",
    )
}

internal data class QnnDeviceBuildInfo(
    val hardware: String?,
    val board: String?,
    val device: String?,
    val product: String?,
    val model: String?,
    val socModel: String?,
    val socManufacturer: String?,
)

object QnnDelegateProbe {
    private const val LOG_TAG = "QnnDelegateProbe"
    private val buildHintValue = Regex("[\\p{L}\\p{N} ._()+-]{1,100}")

    private val qnnDelegateClassCandidates = listOf(
        "com.qualcomm.qti.qnn.QnnDelegate",
        "com.qualcomm.qti.qnn.delegate.QnnDelegate",
        "com.qualcomm.qti.QnnDelegate",
        "org.tensorflow.lite.qnn.QnnDelegate",
        "org.tensorflow.lite.task.qnn.QnnDelegate",
    )

    fun probe(context: Context): QnnDelegateProbeResult {
        val appContext = context.applicationContext ?: context
        val result = probe(appContext.applicationInfo?.nativeLibraryDir, readBuildInfo()) { Class.forName(it) }
        result.logLines().forEach { Log.d(LOG_TAG, it) }
        return result
    }

    internal fun probe(
        nativeLibraryDir: String?,
        buildInfo: QnnDeviceBuildInfo,
        loadClass: (String) -> Class<*>,
    ): QnnDelegateProbeResult {
        val socHints = collectSocHints(buildInfo)
        val isSm8750Likely = isSm8750LikelyFromHints(socHints)
        val delegateClassResult = findFirstClass(loadClass)

        return when {
            delegateClassResult.clazz == null -> {
                QnnDelegateProbeResult(
                    isSm8750Likely = isSm8750Likely,
                    socHints = socHints,
                    qnnClassFound = false,
                    qnnDelegateCreated = false,
                    htpBackendRequested = false,
                    nativeLibraryDirConfigured = !nativeLibraryDir.isNullOrBlank(),
                    errorClass = delegateClassResult.errorClass ?: "ClassNotFoundException",
                )
            }
            !isSm8750Likely -> {
                QnnDelegateProbeResult(
                    isSm8750Likely = false,
                    socHints = socHints,
                    qnnClassFound = true,
                    qnnDelegateCreated = false,
                    htpBackendRequested = false,
                    nativeLibraryDirConfigured = !nativeLibraryDir.isNullOrBlank(),
                    errorClass = "SkippedNonSm8750",
                )
            }
            else -> {
                createDelegateWithHtpBackend(
                    delegateClass = delegateClassResult.clazz,
                    nativeLibraryDir = nativeLibraryDir,
                    socHints = socHints,
                    isSm8750Likely = true,
                )
            }
        }
    }

    internal fun collectSocHints(buildInfo: QnnDeviceBuildInfo): List<String> {
        return listOf(
            "HARDWARE" to buildInfo.hardware,
            "BOARD" to buildInfo.board,
            "DEVICE" to buildInfo.device,
            "PRODUCT" to buildInfo.product,
            "MODEL" to buildInfo.model,
            "SOC_MODEL" to buildInfo.socModel,
            "SOC_MANUFACTURER" to buildInfo.socManufacturer,
        ).mapNotNull { (label, value) ->
            value?.trim()
                ?.takeIf(buildHintValue::matches)
                ?.let { "$label=$it" }
        }
    }

    internal fun isSm8750LikelyFromHints(socHints: List<String>): Boolean {
        return socHints.any { hint ->
            val normalized = hint.lowercase(Locale.US)
            normalized.contains("sm8750") ||
                normalized.contains("snapdragon 8 elite")
        }
    }

    private fun readBuildInfo(): QnnDeviceBuildInfo {
        return QnnDeviceBuildInfo(
            hardware = Build.HARDWARE,
            board = Build.BOARD,
            device = Build.DEVICE,
            product = Build.PRODUCT,
            model = Build.MODEL,
            socModel = readBuildStaticString("SOC_MODEL"),
            socManufacturer = readBuildStaticString("SOC_MANUFACTURER"),
        )
    }

    private fun readBuildStaticString(fieldName: String): String? {
        return runCatching {
            Build::class.java.getField(fieldName).get(null) as? String
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun createDelegateWithHtpBackend(
        delegateClass: Class<*>,
        nativeLibraryDir: String?,
        socHints: List<String>,
        isSm8750Likely: Boolean,
    ): QnnDelegateProbeResult {
        var creationPath = QnnDelegateCreationPath.NOT_ATTEMPTED
        val creation = runCatching {
            val optionsClass = findOptionsClass(delegateClass)
                ?: throw ClassNotFoundException("${delegateClass.name}.Options")
            val options = newInstance(optionsClass)
            configureHtpBackend(options)
            configureSkelLibraryDir(options, nativeLibraryDir)
            val constructor = findDelegateConstructor(delegateClass, optionsClass)
            constructor.isAccessible = true
            if (constructor.parameterTypes.isEmpty()) {
                creationPath = QnnDelegateCreationPath.NO_ARG
                constructor.newInstance()
            } else {
                creationPath = QnnDelegateCreationPath.OPTIONS
                constructor.newInstance(options)
            }
        }
        val close = creation.mapCatching(::closeDelegate)
        return QnnDelegateProbeResult(
            isSm8750Likely = isSm8750Likely,
            socHints = socHints,
            qnnClassFound = true,
            qnnDelegateCreated = creation.isSuccess,
            htpBackendRequested = creationPath == QnnDelegateCreationPath.OPTIONS,
            nativeLibraryDirConfigured = !nativeLibraryDir.isNullOrBlank(),
            errorClass = close.exceptionOrNull()?.let { rootCause(it).javaClass.simpleName },
            creationPath = creationPath,
            closeStatus = if (creation.isSuccess) {
                close.getOrDefault(QnnDelegateCloseStatus.FAILED)
            } else {
                QnnDelegateCloseStatus.NOT_ATTEMPTED
            },
        )
    }

    private fun findOptionsClass(delegateClass: Class<*>): Class<*>? {
        val nestedOptions = (delegateClass.classes.asList() + delegateClass.declaredClasses.asList())
            .firstOrNull { it.simpleName == "Options" }
        if (nestedOptions != null) return nestedOptions
        return runCatching { Class.forName("${delegateClass.name}\$Options") }.getOrNull()
    }

    private fun newInstance(clazz: Class<*>): Any {
        val constructor = clazz.declaredConstructors.firstOrNull { it.parameterTypes.isEmpty() }
            ?: clazz.constructors.firstOrNull { it.parameterTypes.isEmpty() }
            ?: throw NoSuchMethodException("${clazz.name}()")
        constructor.isAccessible = true
        return constructor.newInstance()
    }

    private fun configureHtpBackend(options: Any) {
        val optionsClass = options.javaClass
        val methods = (optionsClass.methods.asList() + optionsClass.declaredMethods.asList())
            .filter { method ->
                method.name == "setBackendType" ||
                    method.name == "setBackend" ||
                    method.name.contains("backendType", ignoreCase = true)
            }
            .filter { it.parameterTypes.size == 1 }

        methods.forEach { method ->
            val argument = resolveHtpBackendArgument(optionsClass, method.parameterTypes.first())
                ?: return@forEach
            method.isAccessible = true
            method.invoke(options, argument)
            return
        }
        throw NoSuchMethodException("No HTP backend setter found on ${optionsClass.name}")
    }

    private fun resolveHtpBackendArgument(optionsClass: Class<*>, parameterType: Class<*>): Any? {
        if (parameterType == String::class.java) return "HTP_BACKEND"
        if (parameterType == Int::class.javaPrimitiveType || parameterType == Int::class.javaObjectType) {
            return findStaticNumberValue(optionsClass, "HTP")?.toInt()
        }
        if (parameterType == Long::class.javaPrimitiveType || parameterType == Long::class.javaObjectType) {
            return findStaticNumberValue(optionsClass, "HTP")?.toLong()
        }
        if (parameterType.isEnum) {
            return parameterType.enumConstants
                ?.firstOrNull { enumValue ->
                    enumValue.toString().contains("HTP", ignoreCase = true)
                }
        }
        return findStaticFieldValue(parameterType, "HTP")
            ?: findStaticFieldValue(optionsClass, "HTP")
    }

    private fun findStaticNumberValue(clazz: Class<*>, keyword: String): Number? {
        return (clazz.fields.asList() + clazz.declaredFields.asList())
            .firstNotNullOfOrNull { field ->
                if (!field.name.contains(keyword, ignoreCase = true)) return@firstNotNullOfOrNull null
                runCatching {
                    field.isAccessible = true
                    field.get(null) as? Number
                }.getOrNull()
            }
    }

    private fun findStaticFieldValue(clazz: Class<*>, keyword: String): Any? {
        return (clazz.fields.asList() + clazz.declaredFields.asList())
            .firstNotNullOfOrNull { field ->
                if (!field.name.contains(keyword, ignoreCase = true)) return@firstNotNullOfOrNull null
                runCatching {
                    field.isAccessible = true
                    field.get(null)
                }.getOrNull()
            }
    }

    private fun configureSkelLibraryDir(options: Any, nativeLibraryDir: String?) {
        if (nativeLibraryDir.isNullOrBlank()) return
        val optionsClass = options.javaClass
        val methods = (optionsClass.methods.asList() + optionsClass.declaredMethods.asList())
            .filter { method ->
                method.name == "setSkelLibraryDir" ||
                    method.name == "setSkeletonLibraryDir" ||
                    method.name.contains("skelLibraryDir", ignoreCase = true) ||
                    method.name.contains("nativeLibraryDir", ignoreCase = true)
            }
            .filter { it.parameterTypes.size == 1 }

        methods.firstOrNull { method ->
            val parameterType = method.parameterTypes.first()
            parameterType == String::class.java || parameterType.name == "java.io.File"
        }?.let { method ->
            val argument: Any = if (method.parameterTypes.first() == String::class.java) {
                nativeLibraryDir
            } else {
                java.io.File(nativeLibraryDir)
            }
            method.isAccessible = true
            method.invoke(options, argument)
        }
    }

    private fun findDelegateConstructor(delegateClass: Class<*>, optionsClass: Class<*>): Constructor<*> {
        val constructors = delegateClass.declaredConstructors
        return constructors.firstOrNull { constructor ->
            constructor.parameterTypes.singleOrNull()?.isAssignableFrom(optionsClass) == true
        }
            ?: constructors.firstOrNull { it.parameterTypes.isEmpty() }
            ?: throw NoSuchMethodException("${delegateClass.name}(Options)")
    }

    private fun closeDelegate(delegate: Any): QnnDelegateCloseStatus {
        if (delegate is AutoCloseable) {
            delegate.close()
        } else {
            val closeMethod = (delegate.javaClass.methods.asList() + delegate.javaClass.declaredMethods.asList())
                .firstOrNull {
                    it.name == "close" && it.parameterTypes.isEmpty() && !Modifier.isStatic(it.modifiers)
                }
                ?: return QnnDelegateCloseStatus.UNSUPPORTED
            closeMethod.isAccessible = true
            closeMethod.invoke(delegate)
        }
        return QnnDelegateCloseStatus.SUCCEEDED
    }

    private fun findFirstClass(loadClass: (String) -> Class<*>): ClassProbeResult {
        var lastErrorClass: String? = null
        qnnDelegateClassCandidates.forEach { className ->
            val clazz = runCatching { loadClass(className) }.getOrElse { throwable ->
                val root = rootCause(throwable)
                lastErrorClass = root.javaClass.simpleName
                return@forEach
            }
            return ClassProbeResult(clazz = clazz)
        }
        return ClassProbeResult(errorClass = lastErrorClass)
    }

    private fun rootCause(throwable: Throwable): Throwable {
        return when (throwable) {
            is InvocationTargetException -> throwable.targetException?.let(::rootCause) ?: throwable
            else -> throwable.cause?.takeIf { it !== throwable }?.let(::rootCause) ?: throwable
        }
    }

    private data class ClassProbeResult(
        val clazz: Class<*>? = null,
        val errorClass: String? = null,
    )
}
