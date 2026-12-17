package io.hydrion.hub.timeline.qa

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.ResponsesTransport
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.externalModelId
import io.hydrion.hub.timeline.PlainChatTimeline
import io.hydrion.hub.timeline.preview.OUTPUT_FIXTURE_TOOL
import io.hydrion.hub.timeline.preview.fixtureToolStream
import io.hydrion.hub.timeline.preview.timelineFixtureConnection
import io.hydrion.hub.ui.HydrionApp
import java.io.File

/** Launchable only in the isolated QA package. All Responses traffic terminates in memory. */
class TimelineRecoveryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val root = File(noBackupFilesDir, "qa-threads").apply { check(isDirectory || mkdir()) }
                val recorder = PlainChatTimeline(root, observedOutputTool = OUTPUT_FIXTURE_TOOL) { android.util.Log.w("TimelineQA", "Fixture journal write failed") }
                val model = ProviderModel("timeline-text", "Timeline fixture", profile = ModelProfile(abilities = setOf("tools")))
                val transport = ResponsesTransport(::timelineFixtureConnection)
                val stream = fixtureToolStream(transport)
                return HubViewModel(application, recorder) { protocol, request, reply ->
                    check(protocol == ChatProtocol.ResponsesHttp && request.body.getString("model") == model.externalModelId)
                    stream(protocol, request, reply)
                }.also {
                    it.providers.save(Provider("timeline-fixture", Mode.Chat, "Timeline fixture", ChatProtocol.ResponsesHttp.label,
                        "https://fixture.invalid/v1", listOf(model)), "synthetic", model.id)
                } as T
            }
        }
        ViewModelProvider(this, factory)[HubViewModel::class.java]
        setContent { HydrionApp() }
    }
}
