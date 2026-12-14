package io.github.ninbyo02.lami.assistant

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** SystemUI entry point guarded by STATUS_BAR_SERVICE in the manifest. */
class AssistantEntryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent.action == Intent.ACTION_ASSIST) {
            AssistantLauncher.launchAssist(this)
        }
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_ASSIST) {
            AssistantLauncher.launchAssist(this)
        }
        finish()
    }
}
