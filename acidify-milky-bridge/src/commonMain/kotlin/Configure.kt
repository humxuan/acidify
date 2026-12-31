package org.ntqqrev.acidify.milky

import io.ktor.server.routing.*
import org.ntqqrev.acidify.milky.api.apiAuth
import org.ntqqrev.acidify.milky.api.apiRoutes
import org.ntqqrev.acidify.milky.event.eventAuth
import org.ntqqrev.acidify.milky.event.eventSse
import org.ntqqrev.acidify.milky.event.eventWebSocket

/**
 * 挂载 Milky 的 `/api` 与 `/event`。路由是进程级唯一的一份，账号由每个请求携带的 token 决定
 * （见 [apiAuth] / [eventAuth]）；不再静态绑定单个 [MilkyContext]。
 *
 * Webhook 由每个 BotSlot 在启动时自行 `startWebhook()`，这里不挂载。
 */
public fun Route.configureMilky() {
    val _ = route("/api") {
        apiAuth()
        apiRoutes()
    }
    val _ = route("/event") {
        eventAuth()
        eventWebSocket()
        eventSse()
    }
}
