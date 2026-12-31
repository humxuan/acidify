package org.ntqqrev.acidify.milky.api

import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.*
import org.ntqqrev.acidify.milky.BotSlotKey
import org.ntqqrev.acidify.milky.TokenRegistry
import org.ntqqrev.milky.ApiGeneralResponse

/**
 * 按 `Authorization: Bearer <token>` 校验并把命中的 [org.ntqqrev.acidify.milky.BotSlot] 写入
 * `call.attributes`。token 同时承担「认证 + 路由到哪个账号」两个职责；未命中一律 401，绝不回落默认账号。
 */
internal fun Route.apiAuth() {
    val app = application
    val _ = install(createRouteScopedPlugin("ApiTokenAuth") {
        onCall { call ->
            val registry = app.dependencies.resolve<TokenRegistry>()
            val token = call.request.headers["Authorization"]
                ?.removePrefix("Bearer ")
                ?.trim()
                .orEmpty()
            val slot = registry.lookup(token)
            if (slot == null) {
                call.respond(
                    ApiGeneralResponse(
                        status = "failed",
                        retcode = -401,
                        message = "Invalid or missing access token",
                    )
                )
                return@onCall
            }
            val _ = call.attributes.put(BotSlotKey, slot)
        }
    })
}
