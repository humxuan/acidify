package org.ntqqrev.yogurt

import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.terminal.Terminal
import io.ktor.http.*
import io.ktor.serialization.kotlinx.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.di.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sse.*
import io.ktor.server.websocket.*
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.ntqqrev.acidify.ConnectionState
import org.ntqqrev.acidify.bot.AutoFetchIdentityResolver
import org.ntqqrev.acidify.bot.FaceCatalogCache
import org.ntqqrev.acidify.milky.BotSlot
import org.ntqqrev.acidify.milky.MilkyContext
import org.ntqqrev.acidify.milky.TokenRegistry
import org.ntqqrev.acidify.milky.configureMilky
import org.ntqqrev.acidify.milky.event.startWebhook
import org.ntqqrev.ktfs.div
import org.ntqqrev.ktfs.withFs
import org.ntqqrev.milky.ApiGeneralResponse
import org.ntqqrev.milky.milkyJsonModule
import org.ntqqrev.milky.milkyPackageVersion
import org.ntqqrev.milky.milkyVersion
import org.ntqqrev.yogurt.config.GatewayAccount
import org.ntqqrev.yogurt.config.GatewayConfig
import org.ntqqrev.yogurt.config.WebhookEndpoint
import org.ntqqrev.yogurt.debug.configureDebugFaceDetailsApi
import org.ntqqrev.yogurt.util.*
import kotlin.time.Duration.Companion.milliseconds

object YogurtApp {
    val config: GatewayConfig = GatewayConfig.loadOrCreate()
    val t: Terminal = Terminal(ansiLevel = config.logging.ansiLevel)
    // 运行期可被 webhook 覆盖接口改写并持久化（实际生效仍需重启，见接口说明）。
    private var liveConfig: GatewayConfig = config

    fun createServer(): EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> =
        embeddedServer(
            factory = CIO,
            port = config.http.port,
            host = config.http.host,
        ) {
            t.println(
                """
                .--------------------------------------.
                |   Yogurt — multi-account gateway      |
                |   Acidify v2 / Milky $milkyVersion       |
                '--------------------------------------'
                Milky Version:  $milkyVersion ($milkyPackageVersion)
                Listen Address: ${config.http.host}:${config.http.port}${config.http.prefix}
                Accounts:       ${config.accounts.size}
                """.trimIndent(),
            )

            if (config.accounts.isEmpty()) {
                t.println(TextColors.yellow("当前没有配置任何账号（config.accounts 为空），/api 请求将全部返回 401。"))
            }
            if (
                !config.security.skipOnLaunchListenAddressCheck &&
                config.http.host == "0.0.0.0" &&
                config.accounts.any { it.token.isEmpty() } &&
                !isDockerEnv
            ) {
                t.println(
                    TextColors.brightYellow(
                        """
                        警告：Yogurt 监听在 0.0.0.0 且存在未配置 token 的账号，任何人都可能使用你的 QQ 账号。
                        请为每个账号设置非空 token，或将 host 改为 127.0.0.1。
                        程序将在 10 秒后继续运行...
                        """.trimIndent(),
                    ),
                )
                delay(10_000.milliseconds)
            }

            install(ContentNegotiation) {
                json(milkyJsonModule)
            }
            install(WebSockets) {
                contentConverter = KotlinxWebsocketSerializationConverter(milkyJsonModule)
            }
            install(SSE)
            install(CORS) {
                if (config.http.corsOrigins.isEmpty()) {
                    anyHost()
                } else {
                    config.http.corsOrigins.forEach { allowHost(it) }
                }
                allowHeader(HttpHeaders.ContentType)
                allowHeader(HttpHeaders.Authorization)
            }

            val registry = TokenRegistry()
            val slots = mutableListOf<Triple<BotSlot, GatewayAccount, Paths>>()

            config.accounts.forEachIndexed { index, account ->
                if (account.token.isBlank()) {
                    t.println(TextColors.yellow("跳过未配置 token 的账号（index=$index）"))
                    return@forEachIndexed
                }
                val accountKey = account.protocol.uin.takeIf { it != 0L } ?: (index + 1).toLong()
                val dir = if (account.dataDir.isBlank()) Path("accounts") / accountKey.toString() else Path(account.dataDir)
                val paths = Paths(dir)
                paths.ensureDirectory()

                val identityResolver = AutoFetchIdentityResolver()
                val faceCatalog = FaceCatalogCache()
                val slotScope = CoroutineScope(
                    SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
                        t.println(TextColors.red("账号 $accountKey 的协程发生未捕获异常：${e.message}"))
                    }
                )

                val bot = buildBot(account, config, paths, slotScope, identityResolver, faceCatalog)
                val ctx = MilkyContext(
                    application = this,
                    implName = "Yogurt",
                    implVersion = "0.2.0",
                    protocolOs = account.protocol.os,
                    httpAccessToken = account.token,
                    webhookEndpoints = account.webhookEndpoints.map {
                        MilkyContext.WebhookEndpoint(it.url, it.accessToken)
                    },
                    reportSelfMessage = config.milky.reportSelfMessage,
                    uriResolver = ::resolveUri,
                    codec = FFmpegCodec,
                    injectedBot = bot,
                    scope = slotScope,
                )
                val slot = BotSlot(accountKey, bot, ctx)
                registry.bind(account.token, slot)
                slots += Triple(slot, account, paths)
            }

            dependencies {
                provide<TokenRegistry> { registry }
            }

            routing {
                docsRoutes()
                // 手动触发某账号登录（二维码）。Bearer token 决定是哪个账号。
                post("/gateway/login") {
                    val token = call.request.headers["Authorization"]?.removePrefix("Bearer ")?.trim().orEmpty()
                    val slot = registry.lookup(token)
                    if (slot == null) {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -401, message = "Invalid or missing access token"))
                        return@post
                    }
                    if (slot.bot.client.connectionState.value is ConnectionState.Online) {
                        call.respond(
                            ApiGeneralResponse(
                                status = "ok",
                                retcode = 0,
                                data = buildJsonObject {
                                    put("status", "already_online")
                                    put("uin", slot.bot.client.uin)
                                },
                            )
                        )
                        return@post
                    }
                    val info = slots.firstOrNull { it.first.accountId == slot.accountId }
                    if (info == null) {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -404, message = "account not found"))
                        return@post
                    }
                    val (_, account, paths) = info
                    call.application.launch {
                        val _ = runCatching { runBotLogin(slot.bot, account, paths) }
                            .onFailure { e -> t.println(TextColors.red("手动登录触发失败：${e.message}")) }
                    }
                    val qrPath = withFs { paths.qrCode.absolute.toString() }
                    call.respond(
                        ApiGeneralResponse(
                            status = "ok",
                            retcode = 0,
                            data = buildJsonObject {
                                put("status", "login_started")
                                put("qrcode_path", qrPath)
                            },
                        )
                    )
                }
                route("/gateway/webhook") {
                    get {
                        val token = bearerToken(call)
                        val slot = registry.lookup(token)
                        if (slot == null) {
                            call.respond(ApiGeneralResponse(status = "failed", retcode = -401, message = "Invalid or missing access token"))
                            return@get
                        }
                        val account = liveConfig.accounts.firstOrNull { it.token == token }?.webhookEndpoints ?: emptyList()
                        val global = liveConfig.milky.webhook.endpoints
                        val effective = account.ifEmpty { global }
                        call.respond(
                            ApiGeneralResponse(
                                status = "ok",
                                retcode = 0,
                                data = buildJsonObject {
                                    put("account_override", account.toWebhookJson())
                                    put("global_default", global.toWebhookJson())
                                    put("effective", effective.toWebhookJson())
                                    put("note", "webhook 配置在启动时加载，修改后需重启生效")
                                },
                            )
                        )
                    }
                    put {
                        val token = bearerToken(call)
                        if (registry.lookup(token) == null) {
                            call.respond(ApiGeneralResponse(status = "failed", retcode = -401, message = "Invalid or missing access token"))
                            return@put
                        }
                        val body = call.receive<JsonElement>().jsonObject
                        val url = body["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val accessToken = body["accessToken"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (url.isBlank()) {
                            call.respond(ApiGeneralResponse(status = "failed", retcode = -400, message = "url 不能为空"))
                            return@put
                        }
                        val newList = listOf(WebhookEndpoint(url = url, accessToken = accessToken))
                        liveConfig = liveConfig.copy(
                            accounts = liveConfig.accounts.map {
                                if (it.token == token) it.copy(webhookEndpoints = newList) else it
                            },
                        )
                        GatewayConfig.save(liveConfig)
                        call.respond(
                            ApiGeneralResponse(
                                status = "ok",
                                retcode = 0,
                                data = buildJsonObject {
                                    put("status", "saved")
                                    put("restart_required", true)
                                },
                            )
                        )
                    }
                    delete {
                        val token = bearerToken(call)
                        if (registry.lookup(token) == null) {
                            call.respond(ApiGeneralResponse(status = "failed", retcode = -401, message = "Invalid or missing access token"))
                            return@delete
                        }
                        liveConfig = liveConfig.copy(
                            accounts = liveConfig.accounts.map {
                                if (it.token == token) it.copy(webhookEndpoints = emptyList()) else it
                            },
                        )
                        GatewayConfig.save(liveConfig)
                        call.respond(
                            ApiGeneralResponse(
                                status = "ok",
                                retcode = 0,
                                data = buildJsonObject {
                                    put("status", "cleared")
                                    put("restart_required", true)
                                },
                            )
                        )
                    }
                }
                val rawPrefix = config.http.prefix.ifEmpty { "/" }
                val prefix = if (rawPrefix == "/") "/" else rawPrefix.removeSuffix("/")
                route(prefix) {
                    configureMilky()
                    if (config.debug.enableFaceDetailsApi) {
                        val debugBot = slots.firstOrNull()?.first?.bot
                        if (debugBot != null) {
                            route("/debug") {
                                configureDebugFaceDetailsApi(debugBot)
                            }
                        }
                    }
                }
            }

            monitor.subscribe(ApplicationStarted) {
                if (slots.isEmpty()) {
                    t.println(TextColors.yellow("没有可用账号，跳过登录。"))
                }
                slots.forEach { (slot, account, paths) ->
                    slot.ctx.startCollectors()
                    slot.bot.configureSessionStoreAutoSave(paths)
                    configureEventLogging(slot.bot)
                    slot.startWebhook()
                    launch {
                        val ok = runCatching { autoLogin(slot.bot, account) }.getOrDefault(false)
                        if (!ok) {
                            t.println(
                                TextColors.yellow(
                                    "账号 ${slot.accountId} 未自动登录（无 session 或自动登录失败），等待 POST /gateway/login 手动触发",
                                ),
                            )
                        }
                    }
                }
            }

            monitor.subscribe(ApplicationStopping) {
                slots.forEach { (slot, _, _) ->
                    runCatching { runBlocking { slot.bot.shutdown() } }
                }
            }
        }
}

private fun bearerToken(call: io.ktor.server.application.ApplicationCall): String =
    call.request.headers["Authorization"]?.removePrefix("Bearer ")?.trim().orEmpty()

private fun List<WebhookEndpoint>.toWebhookJson(): JsonArray = buildJsonArray {
    forEach { ep ->
        addJsonObject {
            put("url", ep.url)
            put("accessToken", ep.accessToken)
        }
    }
}
