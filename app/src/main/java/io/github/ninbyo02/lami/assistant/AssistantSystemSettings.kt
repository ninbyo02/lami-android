package io.github.ninbyo02.lami.assistant

import android.app.Activity
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

/** Reads the OS choice and opens its UI; never changes a default on the user's behalf. */
object AssistantSystemSettings {
    fun isSelected(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
        ) return@runCatching true
        Settings.Secure.getString(context.contentResolver, "assistant")
            ?.substringBefore('/') == context.packageName
    }.getOrDefault(false)

    fun requestSelection(context: Context, launch: (Intent) -> Unit): Boolean {
        val request = runCatching {
            context.getSystemService(RoleManager::class.java)
                ?.takeIf { it.isRoleAvailable(RoleManager.ROLE_ASSISTANT) }
                ?.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
        }.getOrNull()
        if (request != null && runCatching { launch(request) }.isSuccess) return true
        return openSettings(launch)
    }

    fun openSettings(launch: (Intent) -> Unit): Boolean {
        for (action in listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) {
            if (runCatching { launch(Intent(action)) }.isSuccess) return true
        }
        return false
    }

    fun open(context: Context): Boolean = openSettings { intent ->
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
