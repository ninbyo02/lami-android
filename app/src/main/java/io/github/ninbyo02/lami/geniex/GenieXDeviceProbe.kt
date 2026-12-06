package io.github.ninbyo02.lami.geniex

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import java.io.File

/** Checks the device and installed libraries without initializing a native backend. */
internal fun readGenieXDeviceCapabilities(
    context: Context,
    openClLibraryAvailable: Boolean? = null,
): GenieXDeviceCapabilities {
    val nativeLibraries = File(context.applicationInfo.nativeLibraryDir)
    val linkedLibraries = context.linkedLibraryNames()
    return resolveGenieXDeviceCapabilities(
        arm64 = Process.is64Bit() && Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a"),
        snapdragon = isSnapdragon(),
        socModel = Build.SOC_MODEL,
        openClLibraryAvailable = openClLibraryAvailable ?: linkedLibraries.hasVendorLibrary("libOpenCL.so"),
        cdspLibraryAvailable = linkedLibraries.hasVendorLibrary("libcdsprpc.so"),
        hasNativeLibrary = { nativeLibraries.resolve(it).isReadableLibrary() },
    )
}

internal fun resolveGenieXDeviceCapabilities(
    arm64: Boolean,
    snapdragon: Boolean,
    socModel: String,
    openClLibraryAvailable: Boolean,
    cdspLibraryAvailable: Boolean,
    hasNativeLibrary: (String) -> Boolean,
): GenieXDeviceCapabilities {
    val cpu = arm64 && snapdragon && hasNativeLibrary("libgeniex.so") &&
        hasNativeLibrary("libgeniex_plugin_llama_cpp.so") && hasNativeLibrary("libggml-cpu.so")
    // Qualcomm validates these two mobile SoCs in this Android SDK version.
    val hexagonArchitecture = when (socModel.uppercase().substringBefore('-')) {
        "SM8750" -> 79
        "SM8850" -> 81
        else -> null
    }
    val gpu = cpu && openClLibraryAvailable && hasNativeLibrary("libggml-opencl.so")
    val npu = cpu && cdspLibraryAvailable && hexagonArchitecture != null && hasNativeLibrary("libggml-hexagon.so") &&
        hasNativeLibrary("libggml-htp-v$hexagonArchitecture.so")
    return GenieXDeviceCapabilities(cpu = cpu, gpu = gpu, npu = npu)
}

internal fun hasAndroidOpenClLibrary(context: Context): Boolean =
    context.linkedLibraryNames().hasVendorLibrary("libOpenCL.so")

// Android's resolved list confirms that the optional vendor library is visible to this app.
private fun Context.linkedLibraryNames(): Set<String>? = try {
    val flags = PackageManager.ApplicationInfoFlags.of(PackageManager.GET_SHARED_LIBRARY_FILES.toLong())
    packageManager.getApplicationInfo(packageName, flags).sharedLibraryFiles.orEmpty()
        .mapTo(mutableSetOf()) { it.substringAfterLast('/') }
} catch (_: PackageManager.NameNotFoundException) {
    null
}

private fun Set<String>?.hasVendorLibrary(name: String): Boolean {
    if (this != null) return name in this
    return listOf("vendor", "odm", "system", "system_ext", "product").any {
        File("/$it/lib64/$name").isReadableLibrary()
    }
}

private fun File.isReadableLibrary(): Boolean = isFile && canRead()
