package io.hydrion.hub.provider

/** Enum names are stored with the reply. Labels identify protocol choices in the provider catalog. */
enum class ChatProtocol(val label: String) {
    ResponsesHttp("OpenAI Responses"),
    ChatCompletionsHttp("OpenAI Chat Completions"),
    ResponsesWebSocket("OpenAI Responses WebSocket")
}
