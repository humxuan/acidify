package org.ntqqrev.acidify.milky.event

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.*
import org.ntqqrev.acidify.milky.BotSlotKey
import org.ntqqrev.acidify.milky.TokenRegistry

/**
 * `/event` 鉴权：优先 `Authorization: Bearer`，浏览器 WS / SSE 无法设 Header 时回退 `?access_token=`。
 * 命中后把对应 BotSlot 写入 call.attributes，供 WS / SSE 选择该账号的 eventFlow。
 */
internal fun Route.eventAuth() {
    val app = application
    val _ = install(createRouteScopedPlugin("EventTokenAuth") {
        onCall { call ->
            val registry = app.dependencies.resolve<TokenRegistry>()
            val headerToken = call.request.headers["Authorization"]
                ?.removePrefix("Bearer ")
                ?.trim()
                .orEmpty()
            val token = headerToken.ifEmpty { call.request.queryParameters["access_token"].orEmpty() }
            val slot = registry.lookup(token)
            if (slot == null) {
                call.respond(HttpStatusCode.Unauthorized)
                return@onCall
            }
            val _ = call.attributes.put(BotSlotKey, slot)
        }
    })
}
