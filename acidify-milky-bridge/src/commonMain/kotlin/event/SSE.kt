package org.ntqqrev.acidify.milky.event

import io.ktor.server.routing.*
import io.ktor.server.sse.*
import io.ktor.util.*
import kotlinx.coroutines.launch
import org.ntqqrev.acidify.milky.BotSlotKey
import org.ntqqrev.milky.milkyJsonModule

internal fun Route.eventSse() {
    val _ = sse {
        val slot = call.attributes.getOrNull(BotSlotKey)
        if (slot == null) {
            return@sse
        }
        val logger = slot.ctx.bot.client.createLogger("SseModule")
        logger.i { "${call.request.local.remoteAddress} 通过 SSE 连接" }
        val _ = launch {
            slot.ctx.eventFlow.collect {
                send(
                    data = milkyJsonModule.encodeToString(it),
                    event = "milky_event",
                )
            }
        }
    }
}
