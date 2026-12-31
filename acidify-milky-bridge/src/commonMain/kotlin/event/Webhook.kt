package org.ntqqrev.acidify.milky.event

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.ntqqrev.acidify.milky.BotSlot
import org.ntqqrev.milky.milkyJsonModule

private const val WEBHOOK_CONNECT_TIMEOUT_MILLIS = 5_000L
private const val WEBHOOK_REQUEST_TIMEOUT_MILLIS = 15_000L
private const val WEBHOOK_MAX_IN_FLIGHT_PER_ENDPOINT = 16

// 进程级共享：只装了 ContentNegotiation，无 cookie 状态，跨账号安全。
private val webhookClient = HttpClient {
    install(ContentNegotiation) {
        json(milkyJsonModule)
    }
    install(HttpTimeout) {
        connectTimeoutMillis = WEBHOOK_CONNECT_TIMEOUT_MILLIS
        requestTimeoutMillis = WEBHOOK_REQUEST_TIMEOUT_MILLIS
    }
}

/**
 * 为单个 slot 启动 webhook 收集器：订阅该 slot 自己的 [org.ntqqrev.acidify.milky.MilkyContext.eventFlow]，
 * 按其配置的 endpoints 外推。由 slot.start() 显式调用，不依赖 ApplicationStarted。
 */
public fun BotSlot.startWebhook() {
    val endpoints = ctx.webhookEndpoints
    if (endpoints.isEmpty()) return
    val logger = bot.client.createLogger("WebhookModule")
    endpoints.forEach { webhook ->
        val _ = ctx.launch {
            val inFlight = Semaphore(WEBHOOK_MAX_IN_FLIGHT_PER_ENDPOINT)
            ctx.eventFlow.collect {
                inFlight.acquire()
                val _ = launch {
                    try {
                        val _ = webhookClient.post(webhook.url) {
                            if (webhook.accessToken.isNotEmpty()) {
                                bearerAuth(webhook.accessToken)
                            }
                            contentType(ContentType.Application.Json)
                            setBody(it)
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) {
                            ensureActive()
                        }
                        logger.w(e) { "发送事件到 Webhook URL ${webhook.url} 失败" }
                    } finally {
                        inFlight.release()
                    }
                }
            }
        }
    }
}
