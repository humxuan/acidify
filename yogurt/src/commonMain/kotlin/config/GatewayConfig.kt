package org.ntqqrev.yogurt.config

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.ntqqrev.ktfs.withFs
import org.ntqqrev.yogurt.DefaultPaths

/**
 * 进程级（Gateway 级）配置：一个进程、一个端口、一份文档，账号列表在 [accounts] 中声明。
 *
 * 每个账号通过自己的访问 token 区分（见 `TokenRegistry`）。HTTP/日志/安全/调试为进程级共享，
 * `protocol`/`token`/`dataDir`/`webhookEndpoints` 为账号级。
 */
@Serializable
data class GatewayConfig(
    val configVersion: Int = CURRENT_VERSION,
    val http: HttpConfig = HttpConfig(),
    val logging: LoggingConfig = LoggingConfig(),
    val security: SecurityConfig = SecurityConfig(),
    val debug: DebugConfig = DebugConfig(),
    val milky: MilkyConfig = MilkyConfig(),
    /** 引导式登录使用的全局默认签名服务地址（新账号登录用；为空时回退到第一个账号的 protocol.signApiUrl）。 */
    val signApiUrl: String = "",
    /** 引导式登录使用的全局默认签名 token（PC/Lagrange）。 */
    val pcLagrangeSignToken: String = "",
    /** 可选签名服务 HTTP 代理。 */
    val signApiHttpProxy: String = "",
    val accounts: List<GatewayAccount> = emptyList(),
) {
    companion object {
        const val CURRENT_VERSION: Int = 1

        @OptIn(ExperimentalSerializationApi::class)
        private val json = Json {
            prettyPrint = true
            encodeDefaults = true
            allowComments = true
            allowTrailingComma = true
            ignoreUnknownKeys = true
        }

        fun loadOrCreate(): GatewayConfig = withFs {
            val path = DefaultPaths.config
            if (!path.exists) {
                val defaultConfig = GatewayConfig()
                path.writeText(json.encodeToString(defaultConfig))
                println("Gateway 配置已生成于 ${path.absolute}")
                println("请在 accounts 中填入账号（token + protocol.uin 等）后重新启动。")
            }
            val element = json.parseToJsonElement(path.readText())
            json.decodeFromJsonElement<GatewayConfig>(element)
        }

        /** 原子写回 gateway 配置（供 webhook 覆盖等运行时变更持久化）。 */
        fun save(config: GatewayConfig) = withFs {
            DefaultPaths.config.writeText(json.encodeToString(config))
        }
    }
}

/** 单个账号的配置：访问 token、可选数据目录、协议参数、可选 webhook 覆盖。 */
@Serializable
data class GatewayAccount(
    val token: String = "",
    val dataDir: String = "",
    val protocol: ProtocolConfig = ProtocolConfig(),
    val webhookEndpoints: List<WebhookEndpoint> = emptyList(),
)
