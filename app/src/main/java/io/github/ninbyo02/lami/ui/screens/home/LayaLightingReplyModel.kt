package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import java.io.File

/** The trial uses a separately provisioned local model and the existing NPU planner runtime. */
internal fun createLayaLightingReplyModel(context: Context, model: File): RemoteControlChatModel =
    object : RemoteControlChatModel {
        override suspend fun generate(prompt: String): String =
            generateRemoteControlNpuPlan(context.applicationContext, model.path, prompt)

        override suspend fun generateReply(prompt: String): String = generate(prompt)

        override suspend fun finishSession() {
            NpuKotlinConversationProductRoute.reset("laya-lighting-finished")
        }
    }
