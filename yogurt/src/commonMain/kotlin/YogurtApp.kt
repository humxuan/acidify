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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.random.Random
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
import org.ntqqrev.acidify.bot.PcBot
import org.ntqqrev.acidify.bot.login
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
import org.ntqqrev.yogurt.config.ProtocolConfig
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

            // 引导式登录会话表（login_id → 临时账号登录态）与并发保护。
            val pending = mutableMapOf<String, PendingLogin>()
            val pendingMutex = Mutex()

            routing {
                docsRoutes()
                // ---- 健康检查 ----
                get("/healthz") {
                    call.respond(
                        ApiGeneralResponse(
                            status = "ok",
                            retcode = 0,
                            data = buildJsonObject {
                                put("status", "ok")
                                put("accounts", slots.size)
                            },
                        )
                    )
                }

                // ---- 已有账号状态（需 token）----
                get("/gateway/status") {
                    val slot = registry.lookup(bearerToken(call))
                    if (slot == null) {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -401, message = "Invalid or missing access token"))
                        return@get
                    }
                    call.respond(
                        ApiGeneralResponse(
                            status = "ok",
                            retcode = 0,
                            data = buildJsonObject {
                                put("uin", slot.bot.client.session.uin)
                                put("online", slot.bot.isOnline)
                            },
                        )
                    )
                }

                // ---- 已有账号重新扫码（需 token）：触发一次 QR 登录并返回二维码 PNG ----
                get("/gateway/qrcode") {
                    val slot = registry.lookup(bearerToken(call))
                    if (slot == null) {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -401, message = "Invalid or missing access token"))
                        return@get
                    }
                    if (slot.bot.connectionState.value is ConnectionState.Online) {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -403, message = "已在线，无需扫码"))
                        return@get
                    }
                    val info = slots.firstOrNull { it.first.accountId == slot.accountId }
                    if (info == null) {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -404, message = "account not found"))
                        return@get
                    }
                    val (_, account, _) = info
                    val qrDeferred = CompletableDeferred<ByteArray?>()
                    call.application.launch {
                        val _ = runCatching {
                            (slot.bot as PcBot).login(
                                expectedUin = account.protocol.uin.takeIf { it != 0L },
                                onQrCode = { qr -> qrDeferred.complete(qr.png) },
                            )
                        }.onFailure { e ->
                            t.println(TextColors.red("重新获取二维码失败：${e.message}"))
                            qrDeferred.complete(null)
                        }
                    }
                    val png = withTimeoutOrNull(15_000) { qrDeferred.await() }
                    if (png != null) {
                        call.respondBytes(png, ContentType.Image.PNG)
                    } else {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -503, message = "未能生成二维码（可能已在线或登录服务异常）"))
                    }
                }

                // ---- 引导式登录：login/start → login/qrcode → login/status(轮询拿 token) → login/cancel ----
                post("/gateway/login/start") {
                    val signApiUrl = config.signApiUrl.ifBlank { config.accounts.firstOrNull()?.protocol?.signApiUrl.orEmpty() }
                    if (signApiUrl.isBlank()) {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -400, message = "未配置签名服务 signApiUrl（请在 config.json 顶层 signApiUrl 或任一账号 protocol.signApiUrl 配置）"))
                        return@post
                    }
                    val tpl = config.accounts.firstOrNull()?.protocol ?: ProtocolConfig()
                    val loginId = Random.nextBytes(16).toHexString()
                    val account = GatewayAccount(
                        token = "",
                        dataDir = "accounts/pending-$loginId",
                        protocol = ProtocolConfig(
                            uin = 0,
                            password = "",
                            os = "Linux",
                            version = "default",
                            signApiUrl = signApiUrl,
                            signApiHttpProxy = config.signApiHttpProxy.ifBlank { tpl.signApiHttpProxy },
                            pcLagrangeSignToken = config.pcLagrangeSignToken.ifBlank { tpl.pcLagrangeSignToken },
                            androidUseLegacySign = tpl.androidUseLegacySign,
                            autoRenewSession = true,
                        ),
                    )
                    val paths = Paths(Path("accounts") / "pending-$loginId")
                    paths.ensureDirectory()
                    val scope = CoroutineScope(
                        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
                            t.println(TextColors.red("登录会话 $loginId 协程异常：${e.message}"))
                        }
                    )
                    val bot = buildBot(account, config, paths, scope, AutoFetchIdentityResolver(), FaceCatalogCache())
                    val ctx = MilkyContext(
                        application = call.application,
                        implName = "Yogurt",
                        implVersion = "0.2.0",
                        protocolOs = "Linux",
                        httpAccessToken = "",
                        webhookEndpoints = emptyList(),
                        reportSelfMessage = config.milky.reportSelfMessage,
                        uriResolver = ::resolveUri,
                        codec = FFmpegCodec,
                        injectedBot = bot,
                        scope = scope,
                    )
                    ctx.startCollectors()
                    val p = PendingLogin(loginId, BotSlot(0, bot, ctx))
                    pendingMutex.withLock { pending[loginId] = p }
                    p.flow.value = PendingSnapshot(state = "STARTING")
                    p.job = scope.launch {
                        try {
                            (bot as PcBot).login(
                                expectedUin = null,
                                onQrCode = { qr -> p.flow.value = p.flow.value.copy(state = "WAITING_QR", qrPng = qr.png) },
                                onQrCodeState = { st, _ -> p.flow.value = p.flow.value.copy(state = st.name) },
                            )
                            val uin = bot.client.uin
                            val nickname = runCatching { bot.client.contacts.fetchUserInfo(bot.client.uid).nickname }.getOrDefault("")
                            val token = Random.nextBytes(32).toHexString()
                            val realAccount = account.copy(token = token, protocol = account.protocol.copy(uin = uin))
                            val realSlot = BotSlot(uin, bot, ctx)
                            registry.bind(token, realSlot)
                            slots += Triple(realSlot, realAccount, paths)
                            liveConfig = liveConfig.copy(accounts = liveConfig.accounts + realAccount)
                            GatewayConfig.save(liveConfig)
                            p.flow.value = p.flow.value.copy(state = "ONLINE", uin = uin, nickname = nickname, token = token)
                            t.println(TextColors.green("引导登录成功：uin=$uin，已签发 token 并入册"))
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            p.flow.value = p.flow.value.copy(state = "CANCELED")
                            throw e
                        } catch (e: Exception) {
                            p.flow.value = p.flow.value.copy(state = "FAILED", error = e.message)
                            t.println(TextColors.red("引导登录失败：${e.message}"))
                        }
                    }
                    call.respond(
                        ApiGeneralResponse(
                            status = "ok",
                            retcode = 0,
                            data = buildJsonObject {
                                put("login_id", loginId)
                                put("state", "WAITING_QR")
                                put("qrcode_url", "/gateway/login/qrcode?login_id=$loginId")
                                put("poll_url", "/gateway/login/status?login_id=$loginId")
                            },
                        )
                    )
                }

                get("/gateway/login/qrcode") {
                    val loginId = call.request.queryParameters["login_id"].orEmpty()
                    val p = pending[loginId]
                    if (p == null) {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -404, message = "login_id 不存在或已过期"))
                        return@get
                    }
                    val png = p.flow.value.qrPng
                    if (png == null) {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -425, message = "二维码尚未就绪（state=${p.flow.value.state}）"))
                        return@get
                    }
                    call.respondBytes(png, ContentType.Image.PNG)
                }

                get("/gateway/login/status") {
                    val loginId = call.request.queryParameters["login_id"].orEmpty()
                    val p = pending[loginId]
                    if (p == null) {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -404, message = "login_id 不存在或已过期"))
                        return@get
                    }
                    val sn = p.flow.value
                    val deliver = sn.state == "ONLINE" && !sn.tokenDelivered && sn.token != null
                    if (deliver) p.flow.value = p.flow.value.copy(tokenDelivered = true)
                    call.respond(
                        ApiGeneralResponse(
                            status = "ok",
                            retcode = 0,
                            data = buildJsonObject {
                                put("state", sn.state)
                                if (sn.uin != 0L) put("uin", sn.uin)
                                if (sn.nickname.isNotEmpty()) put("nickname", sn.nickname)
                                if (deliver) sn.token?.let { put("token", it) }
                                sn.error?.let { put("error", it) }
                                put("qrcode_url", "/gateway/login/qrcode?login_id=$loginId")
                            },
                        )
                    )
                }

                post("/gateway/login/cancel") {
                    val loginId = call.request.queryParameters["login_id"].orEmpty()
                    val p = pendingMutex.withLock { pending.remove(loginId) }
                    if (p == null) {
                        call.respond(ApiGeneralResponse(status = "failed", retcode = -404, message = "login_id 不存在或已过期"))
                        return@post
                    }
                    if (p.flow.value.state != "ONLINE") {
                        p.job?.cancel()
                        runCatching { runBlocking { p.slot.bot.shutdown() } }
                        p.flow.value = p.flow.value.copy(state = "CANCELED")
                    }
                    call.respond(ApiGeneralResponse(status = "ok", retcode = 0, data = buildJsonObject { put("state", p.flow.value.state) }))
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

/** 一次引导式登录会话。state 通过 [MutableStateFlow] 跨协程发布。 */
private class PendingLogin(
    val loginId: String,
    val slot: BotSlot,
) {
    val flow: MutableStateFlow<PendingSnapshot> = MutableStateFlow(PendingSnapshot())
    var job: Job? = null
}

private data class PendingSnapshot(
    val state: String = "CREATED",
    val uin: Long = 0L,
    val nickname: String = "",
    val token: String? = null,
    val tokenDelivered: Boolean = false,
    val qrPng: ByteArray? = null,
    val error: String? = null,
)
