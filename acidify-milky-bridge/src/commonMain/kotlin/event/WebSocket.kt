package org.ntqqrev.acidify.milky.event

import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.util.*
import io.ktor.websocket.*
import kotlinx.coroutines.launch
import org.ntqqrev.acidify.milky.BotSlotKey

internal fun Route.eventWebSocket() {
    val _ = webSocket {
        val slot = call.attributes.getOrNull(BotSlotKey)
        if (slot == null) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Invalid or missing access token"))
            return@webSocket
        }
        val logger = slot.ctx.bot.client.createLogger("WebSocketModule")
        logger.i { "${call.request.local.remoteAddress} 通过 WebSocket 连接" }
        val _ = launch {
            slot.ctx.eventFlow.collect(::sendSerialized)
        }
        val reason = closeReason.await()
        if (reason?.code == CloseReason.Codes.NORMAL.code) {
            logger.i { "${call.request.local.remoteAddress} 断开 WebSocket 连接" }
        } else {
            logger.w { "${call.request.local.remoteAddress} 异常断开 WebSocket 连接 $reason" }
        }
    }
}
