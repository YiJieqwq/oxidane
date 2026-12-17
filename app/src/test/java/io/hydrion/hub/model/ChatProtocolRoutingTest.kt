package io.hydrion.hub.model

import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.DEEPSEEK_PROVIDER_ID
import io.hydrion.hub.provider.LocalModelRequest
import io.hydrion.hub.provider.ModelCatalog
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.ui.messages.MessageStyle
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatProtocolRoutingTest {
    @get:Rule val temp = TemporaryFolder()
    private val model = ProviderModel("same-local-id", "Display name", profile = ModelProfile(externalId = "wire-model"))
    private val question = Message(role = Role.User, text = "hello")

    private fun provider(protocol: ChatProtocol) = Provider(
        protocol.name, Mode.Chat, protocol.name, protocol.label, "https://api.openai.com/v1", listOf(model)
    )

    private fun reply(provider: Provider, savedProtocol: ChatProtocol?): Message {
        val parameters = buildMap {
            put("model", "wire-model")
            if (savedProtocol != null) put(CHAT_PROTOCOL_PARAMETER, savedProtocol.name)
        }
        return Message(role = Role.Assistant, replyTo = question.id, prompt = question.text, parameters = parameters,
            remoteModel = RemoteModel(provider.id, model.id))
    }

    private class Dispatch(var catalog: ModelCatalog) {
        val keys = mutableListOf<String>()
        val prepared = mutableListOf<Pair<ChatProtocol, LocalModelRequest>>()
        val repository = ChatGenerationRepository({ catalog }, { provider ->
            keys += provider.id
            "fixture-for-${provider.id}"
        }, { _, _ -> emptyMap() }) { protocol, request, message ->
            prepared += protocol to request
            flowOf(message.copy(status = Generation.Completed, text = "answer"))
        }
    }

    @Test fun previewAndDispatchedBodyFollowTheCoreHistorySelection() = runBlocking {
        val first = question.copy(id = "original", text = "Original question")
        val answer = Message(role = Role.Assistant, replyTo = first.id, text = "Valid answer")
        val failed = answer.copy(id = "continuation", status = Generation.Error, text = "Failed continuation",
            continuesAssistant = true)
        val prior = listOf(first, answer, failed)
        val expected = listOf(first, answer, question)
        assertEquals(expected.map { it.id }, (prior + question).chatRequestHistory().map { it.id })
        for (protocol in ChatProtocol.entries) {
            val provider = provider(protocol)
            val preview = nextContextPreview(prior, emptyMap(), null, null, model to provider, false)
            assertEquals(expected.dropLast(1).map { it.id },
                preview.rows.filter { it.disposition == PreviewDisposition.Included }.map { it.id })

            val dispatch = Dispatch(ModelCatalog(listOf(provider)))
            dispatch.repository.generate(Mode.Chat, reply(provider, protocol), false, prior + question).single()
            val (used, request) = dispatch.prepared.single()
            assertEquals(protocol, used)
            val rows = request.body.getJSONArray(if (used == ChatProtocol.ChatCompletionsHttp) "messages" else "input")
            assertEquals(expected.map { it.text }, (0 until rows.length()).map { rows.getJSONObject(it).getString("content") })
        }
    }

    @Test fun eachProtocolDispatchesItsOwnRequestAndRetainsItsRouteAcrossHistoryRestore() = runBlocking {
        val providers = ChatProtocol.entries.map(::provider)
        val dispatch = Dispatch(ModelCatalog(providers))
        for ((i, protocol) in ChatProtocol.entries.withIndex()) {
            val source = providers[i]
            val route = RemoteModel(source.id, model.id)
            dispatch.catalog = dispatch.catalog.copy(active = mapOf(Mode.Chat to route))
            val session = ConversationSession(this, dispatch.repository, {})
            session.setDraft(question.text)
            session.send(model.name, reply(source, protocol).parameters, null, null, remoteModel = route)
            val initial = withTimeout(5_000) { session.state.first { !it.isGenerating } }.current
            val original = initial.messages.last()
            assertEquals(Generation.Completed, original.status)
            assertEquals(protocol.name, original.parameters[CHAT_PROTOCOL_PARAMETER])

            // All providers reuse the same local model ID. Only the recorded provider identifies the right route.
            val another = providers[(i + 1) % providers.size]
            dispatch.catalog = dispatch.catalog.copy(active = mapOf(Mode.Chat to RemoteModel(another.id, model.id)))
            val reloaded = ConversationSession(this, dispatch.repository, {})
            reloaded.restore(session.snapshot())
            reloaded.openConversation(initial.id)
            reloaded.regenerate(original.id)
            val retried = withTimeout(5_000) { reloaded.state.first { !it.isGenerating } }.current.messages.last()
            assertEquals(original.id, retried.id)
            assertEquals(route, retried.remoteModel)
            assertEquals(Generation.Completed, retried.status)
            assertEquals(listOf(source.id, source.id), dispatch.keys.takeLast(2))
            val endpoint = when (protocol) {
                ChatProtocol.ResponsesHttp -> "https://api.openai.com/v1/responses"
                ChatProtocol.ChatCompletionsHttp -> "https://api.openai.com/v1/chat/completions"
                ChatProtocol.ResponsesWebSocket -> "wss://api.openai.com/v1/responses"
            }
            for ((selected, request) in dispatch.prepared.takeLast(2)) {
                assertEquals(protocol, selected)
                assertEquals(endpoint, request.url)
                assertEquals("Bearer fixture-for-${source.id}", request.headers["Authorization"])
                assertEquals("wire-model", request.body.getString("model"))
                assertEquals(protocol == ChatProtocol.ChatCompletionsHttp, request.body.has("messages"))
                assertEquals(protocol != ChatProtocol.ChatCompletionsHttp, request.body.has("input"))
                assertFalse(request.body.has(CHAT_PROTOCOL_PARAMETER))
            }
        }
        assertEquals(2 * providers.size, dispatch.prepared.size)
    }

    @Test fun historicalRoutesRequireBothRecordedFieldsForEveryProtocol() = runBlocking {
        for (protocol in ChatProtocol.entries) {
            val source = provider(protocol)
            val dispatch = Dispatch(ModelCatalog(listOf(source)))
            val answer = reply(source, protocol)
            for (missing in listOf("model", CHAT_PROTOCOL_PARAMETER)) {
                val result = runCatching {
                    dispatch.repository.generate(Mode.Chat, answer.copy(parameters = answer.parameters - missing),
                        true, listOf(question)).single()
                }
                assertEquals(UNKNOWN_CHAT_RETRY_ROUTE, result.exceptionOrNull()?.message)
                assertTrue(dispatch.prepared.isEmpty())
                assertTrue(dispatch.keys.isEmpty())
            }
        }
    }

    @Test fun bothZipFormatsRetryEachSelectedRevisionOnItsOwnVerifiedRoute() = runBlocking {
        val protocols = ChatProtocol.entries
        val providers = protocols.map { protocol ->
            provider(protocol).copy(models = listOf(model.copy(profile = model.profile.copy(externalId = "@vendor/model-${protocol.ordinal}:test@v2"))))
        }
        val catalog = ModelCatalog(providers)
        fun answer(i: Int) = reply(providers[i], protocols[i]).copy(id = "answer", text = "Reply $i",
            parameters = mapOf(CHAT_PROTOCOL_PARAMETER to protocols[i].name, "model" to providers[i].models.single().profile.externalId,
                "headers" to "fixture-header-private", "api_key" to "fixture-key-private", "template" to "fixture-template-private",
                "temperature" to "fixture-option-private"))
        val versions = protocols.indices.map(::answer)
        var chat = Conversation(messages = listOf(question, versions.first()))
        for (i in 1 until versions.size) chat = chat.appendVersion(versions[i - 1], versions[i])
        chat = chat.withVersion("answer", 1)
        for (settings in listOf(null, AppBackupSettings(catalog, MessageStyle()))) {
            val zip = ChatArchive.write(temp.newFolder(), SavedWorkspace(listOf(chat)), settings,
                { error("Unexpected attachment") }, { _, _ -> error("Unexpected image") })
            ZipFile(zip).use { file ->
                val metadata = file.entries().toList().joinToString { file.getInputStream(it).bufferedReader().use { input -> input.readText() } }
                for (secret in listOf("fixture-header-private", "fixture-key-private", "fixture-template-private", "fixture-option-private"))
                    assertFalse(secret, metadata.contains(secret))
            }
            val archive = zip.inputStream().use { ChatArchive.inspect(temp.newFolder(), it, application = settings != null) }
            val state = archive.restored({ error("Unexpected attachment") }, { error("Unexpected image") })
            assertEquals(1, state.history.single().versions.getValue("answer").selected)
            val restoredCatalog = archive.settings?.catalog ?: catalog
            for (i in protocols.indices) {
                val dispatch = Dispatch(restoredCatalog)
                val session = ConversationSession(this, dispatch.repository, {})
                session.restore(state)
                session.openConversation(chat.id)
                session.chooseMessageVersion("answer", i)
                val selected = session.state.value.current.messages.last()
                val source = providers[i]
                val wireId = source.models.single().profile.externalId
                assertEquals(versions[i].text, selected.text)
                assertEquals(versions[i].remoteModel, selected.remoteModel)
                assertEquals(mapOf(CHAT_PROTOCOL_PARAMETER to protocols[i].name, "model" to wireId), selected.parameters)
                session.regenerate(selected.id)
                val result = withTimeout(5_000) { session.state.first { !it.isGenerating } }.current.messages.last()
                assertEquals(Generation.Completed, result.status)
                assertEquals(listOf(source.id), dispatch.keys)
                assertEquals(protocols[i], dispatch.prepared.single().first)
                assertEquals(wireId, dispatch.prepared.single().second.body.getString("model"))
                val otherProtocol = protocols[(i + 1) % protocols.size]
                val renamedModel = source.models.single().copy(profile = model.profile.copy(externalId = "new-wire-model"))
                for (changed in listOf(source.copy(protocol = otherProtocol.label), source.copy(models = listOf(renamedModel)))) {
                    dispatch.catalog = ModelCatalog(listOf(changed))
                    assertNotNull(dispatch.catalog.retryChatRouteIssue(question, selected))
                    assertTrue(runCatching { dispatch.repository.generate(Mode.Chat, selected, true, listOf(question)).single() }
                        .exceptionOrNull() is IllegalArgumentException)
                    assertEquals(1, dispatch.keys.size)
                    assertEquals(1, dispatch.prepared.size)
                }
            }
        }
    }

    @Test fun unsafeWireIdIsNotExportedAsHistoryOrAsAnEnabledCatalogFallback() = runBlocking {
        val secret = "sk-synthetic-fixture"
        val protocol = ChatProtocol.ResponsesHttp
        val invalid = model.copy(profile = ModelProfile(externalId = secret))
        val source = provider(protocol).copy(models = listOf(invalid))
        val row = reply(source, protocol).copy(parameters = mapOf(CHAT_PROTOCOL_PARAMETER to protocol.name, "model" to secret))
        val workspace = SavedWorkspace(listOf(Conversation(messages = listOf(question, row))))
        val catalog = ModelCatalog(listOf(source))
        for (settings in listOf(null, AppBackupSettings(catalog, MessageStyle()))) {
            val zip = ChatArchive.write(temp.newFolder(), workspace, settings, { error("Unexpected attachment") }, { _, _ -> error("Unexpected image") })
            ZipFile(zip).use { archive ->
                for (entry in archive.entries()) archive.getInputStream(entry).bufferedReader().use {
                    assertFalse(entry.name, it.readText().contains(secret))
                }
            }
            val backup = zip.inputStream().use { ChatArchive.inspect(temp.newFolder(), it, application = settings != null) }
            val answer = backup.restored({ it }, { it }).history.single().messages.last()
            assertFalse(answer.parameters.containsKey("model"))
            assertEquals(UNKNOWN_CHAT_RETRY_ROUTE, catalog.retryChatRouteIssue(question, answer))
            if (settings != null) assertFalse(backup.settings!!.catalog.providers.single().models.single().enabled)
        }
    }

    @Test fun legacyZipWithMissingOrInvalidRouteIsReadableWithoutCredentialLookup() = runBlocking {
        val source = provider(ChatProtocol.ResponsesHttp)
        val dispatch = Dispatch(ModelCatalog(listOf(source)))
        // These literal v1 ZIP records do not use the exporter under test.
        for (fields in listOf("{}", """{"chat_protocol":"ResponsesHttp"}""", """{"model":"wire-model"}""",
            """{"model":17,"chat_protocol":"ResponsesHttp"}""",
            """{"model":"sk-fixture-private","chat_protocol":"ResponsesHttp","Authorization":"fixture-header"}""",
            """{"model":"wire-model","chat_protocol":"unknown"}""")) {
            val workspace = """{"history":[{"id":"old","title":"Saved","mode":"Chat","updatedAt":1,"messages":[
                {"id":"q","role":"User","text":"Hello","status":"Completed","createdAt":1},
                {"id":"a","role":"Assistant","text":"Readable","status":"Completed","createdAt":2,"replyTo":"q",
                "remoteModel":{"providerId":"${source.id}","modelId":"${model.id}"},"parameters":$fields}]}],"drafts":{}}"""
            val hash = MessageDigest.getInstance("SHA-256").digest(workspace.toByteArray()).joinToString("") { "%02x".format(it) }
            val manifest = """{"format":"hydrion.chat","version":1,"workspaceSha256":"$hash","generated":{}}"""
            val zip = ByteArrayOutputStream()
            ZipOutputStream(zip).use { out ->
                for ((name, value) in listOf("manifest.json" to manifest, "workspace.json" to workspace)) {
                    out.putNextEntry(ZipEntry(name)); out.write(value.toByteArray()); out.closeEntry()
                }
            }
            val archive = ChatArchive.inspect(temp.newFolder(), zip.toByteArray().inputStream())
            val (q, a) = archive.restored({ it }, { it }).history.single().messages
            assertEquals("Readable", a.text)
            assertTrue(a.parameters.values.all { it in setOf("wire-model", "ResponsesHttp") })
            assertEquals(UNKNOWN_CHAT_RETRY_ROUTE, dispatch.catalog.retryChatRouteIssue(q, a))
            assertEquals(UNKNOWN_CHAT_RETRY_ROUTE, runCatching {
                dispatch.repository.generate(Mode.Chat, a, true, listOf(q)).single()
            }.exceptionOrNull()?.message)
        }
        assertTrue(dispatch.keys.isEmpty())
        assertTrue(dispatch.prepared.isEmpty())
    }

    @Test fun protocolAndExternalModelChangesBlockHistoricalCompletionsBeforeDispatch() = runBlocking {
        val source = provider(ChatProtocol.ChatCompletionsHttp)
        val historical = reply(source, ChatProtocol.ChatCompletionsHttp)
        val changedModel = model.copy(profile = model.profile.copy(externalId = "replacement"))
        val cases = listOf(source.copy(protocol = ChatProtocol.ResponsesHttp.label) to "协议",
            source.copy(models = listOf(changedModel)) to "模型 ID")
        for ((changed, detail) in cases) {
            val dispatch = Dispatch(ModelCatalog(listOf(changed)))
            val problem = runCatching {
                dispatch.repository.generate(Mode.Chat, historical, true, listOf(question)).single()
            }.exceptionOrNull()
            assertTrue(problem?.message.orEmpty().contains(detail))
            assertTrue(dispatch.keys.isEmpty())
            assertTrue(dispatch.prepared.isEmpty())
        }
    }

    @Test fun activeReplacementCannotTakeOverADisabledHistoricalProvider() = runBlocking {
        val protocol = ChatProtocol.ResponsesHttp
        val source = provider(protocol)
        val replacement = source.copy(id = "replacement")
        val catalog = ModelCatalog(listOf(source.copy(enabled = false), replacement),
            active = mapOf(Mode.Chat to RemoteModel(replacement.id, model.id)))
        val historical = reply(source, protocol)
        val dispatch = Dispatch(catalog)
        val preflight = catalog.retryChatRouteIssue(question, historical)
        assertNotNull(preflight)
        val error = runCatching {
            dispatch.repository.generate(Mode.Chat, historical, true, listOf(question)).single()
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals(preflight, error?.message)
        assertTrue(dispatch.keys.isEmpty())
        assertTrue(dispatch.prepared.isEmpty())
    }

    @Test fun deepSeekIdentityAndNonOfficialWebSocketHostsCannotReachAnyTransport() = runBlocking {
        val official = provider(ChatProtocol.ResponsesWebSocket)
        for (source in listOf(official.copy(id = DEEPSEEK_PROVIDER_ID),
            official.copy(baseUrl = "https://api.deepseek.com"),
            official.copy(baseUrl = "https://api.openai.com.invalid/v1"))) {
            val dispatch = Dispatch(ModelCatalog(listOf(source)))
            val failure = runCatching {
                dispatch.repository.generate(Mode.Chat, reply(source, ChatProtocol.ResponsesWebSocket), false,
                    listOf(question)).single()
            }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("OpenAI 官方"))
            assertFalse(failure?.message.orEmpty().contains("fixture-for-"))
            assertTrue(dispatch.keys.isEmpty())
            assertTrue(dispatch.prepared.isEmpty())
        }
    }

    @Test fun localReplyUsesNeitherProviderCredentialsNorNetworkTransport() = runBlocking {
        val dispatch = Dispatch(ModelCatalog(emptyList()))
        val local = Message(role = Role.Assistant, prompt = question.text, status = Generation.Sending)
        val first = dispatch.repository.generate(Mode.Chat, local, false, listOf(question)).first()
        assertEquals(Generation.Generating, first.status)
        assertTrue(dispatch.keys.isEmpty())
        assertTrue(dispatch.prepared.isEmpty())
    }
}
