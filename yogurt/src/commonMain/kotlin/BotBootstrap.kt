package org.ntqqrev.yogurt

import com.github.ajalt.mordant.rendering.TextColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import org.ntqqrev.acidify.AcidifyClient
import org.ntqqrev.acidify.ClientConfig
import org.ntqqrev.acidify.ConnectionState
import org.ntqqrev.acidify.api.AndroidAuthApi
import org.ntqqrev.acidify.api.PcAuthApi
import org.ntqqrev.acidify.bot.AndroidBot
import org.ntqqrev.acidify.bot.AutoFetchIdentityResolver
import org.ntqqrev.acidify.bot.Bot
import org.ntqqrev.acidify.bot.BotConfig
import org.ntqqrev.acidify.bot.FaceCatalogCache
import org.ntqqrev.acidify.bot.PcBot
import org.ntqqrev.acidify.bot.ReconnectPolicy
import org.ntqqrev.acidify.bot.login
import org.ntqqrev.acidify.exception.UnexpectedUinException
import org.ntqqrev.acidify.exception.UnstableNetworkException
import org.ntqqrev.acidify.exception.WtLoginException
import org.ntqqrev.acidify.model.AndroidSessionStore
import org.ntqqrev.acidify.model.PcSessionStore
import org.ntqqrev.acidify.spi.AndroidUrlSignProvider
import org.ntqqrev.acidify.spi.LagrangeUrlSignProvider
import org.ntqqrev.yogurt.config.GatewayAccount
import org.ntqqrev.yogurt.config.GatewayConfig
import org.ntqqrev.yogurt.util.displayQrCode
import org.ntqqrev.yogurt.util.loadAndroidSession
import org.ntqqrev.yogurt.util.loadPcSession
import org.ntqqrev.yogurt.util.logHandler

/**
 * 为单个账号构建一个独立的 [Bot] 实例。scope 必须是该账号自己的 scope（不是 Application），
 * 这样单个账号的异常/取消不会波及整进程。
 */
fun buildBot(
    account: GatewayAccount,
    config: GatewayConfig,
    paths: Paths,
    scope: CoroutineScope,
    identityResolver: AutoFetchIdentityResolver,
    faceCatalog: FaceCatalogCache,
): Bot<*> {
    val protocol = account.protocol
    val clientConfig = ClientConfig(
        identityResolver = identityResolver,
        faceDetailProvider = faceCatalog,
        minLogLevel = config.logging.coreLogLevel,
        logHandler = YogurtApp.logHandler,
    )
    val botConfig = BotConfig(
        reconnect = ReconnectPolicy(enabled = true),
        preloadContactsOnOnline = config.milky.preloadContacts,
    )

    return when {
        protocol.isPc -> {
            val appInfo = AppInfoRegistry.resolvePc(protocol.os, protocol.version)
            val session = loadPcSession(paths, protocol.uin)
            val signProvider = LagrangeUrlSignProvider(
                url = protocol.signApiUrl,
                token = protocol.pcLagrangeSignToken,
                fallbackUin = protocol.uin,
                httpProxy = protocol.signApiHttpProxy.ifBlank { null },
            )
            YogurtApp.t.println("使用协议 ${appInfo.os} ${appInfo.currentVersion} (subAppId=${appInfo.subAppId})")
            Bot(AcidifyClient.pc(appInfo, session, signProvider, scope, clientConfig), botConfig)
        }

        protocol.isMobile -> {
            require(protocol.uin != 0L && protocol.password.isNotEmpty()) {
                "使用 Android/Harmony 协议登录时，请在 accounts 中填写 protocol.uin 和 protocol.password"
            }
            val appInfo = AppInfoRegistry.resolveAndroid(protocol.os, protocol.version)
            val session = loadAndroidSession(paths, protocol.uin, protocol.password)
            val signProvider = AndroidUrlSignProvider(
                url = protocol.signApiUrl,
                httpProxy = protocol.signApiHttpProxy.ifBlank { null },
            )
            YogurtApp.t.println("使用协议 ${appInfo.os} ${appInfo.ptVersion} (subAppId=${appInfo.subAppId})")
            Bot(AcidifyClient.android(appInfo, session, signProvider, scope, clientConfig), botConfig)
        }

        else -> error("不支持的协议 ${protocol.os}，当前支持 Linux、Mac、Windows、AndroidPhone、AndroidPad、Harmony")
    }
}

/**
 * 仅当本地存在有效 session 时才自动登录；不生成二维码。
 * - 无 session：直接返回 false（等待手动触发）。
 * - 有 session 但续期/上线失败：返回 false（等待手动触发），绝不回落扫码。
 */
suspend fun autoLogin(bot: Bot<*>, account: GatewayAccount): Boolean {
    val logger = bot.client.createLogger("Bootstrap")
    val ok = try {
        when (bot.client.auth) {
            is PcAuthApi -> {
                val session = bot.client.session as PcSessionStore
                if (session.a2.isEmpty() && session.encryptedA1.isEmpty()) {
                    logger.i { "无本地 session，跳过自动登录（等待手动触发）" }
                    false
                } else {
                    (bot as PcBot).login(
                        expectedUin = account.protocol.uin.takeIf { it != 0L },
                        allowQrFallback = false,
                    )
                    bot.client.connectionState.value is ConnectionState.Online
                }
            }

            is AndroidAuthApi -> {
                val session = bot.client.session as AndroidSessionStore
                if (session.wloginSigs.a2.isEmpty()) {
                    logger.i { "无本地 session，跳过自动登录（等待手动触发）" }
                    false
                } else {
                    bot.client.connect()
                    bot.client.auth.online()
                    bot.client.connectionState.value is ConnectionState.Online
                }
            }

            else -> false
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.w(e) { "自动登录失败，等待手动触发（不自动扫码）" }
        false
    }
    return ok
}

@Suppress("UNCHECKED_CAST")
suspend fun runBotLogin(bot: Bot<*>, account: GatewayAccount, paths: Paths) {
    val protocol = account.protocol
    val logger = bot.client.createLogger("Bootstrap")
    when (bot.client.auth) {
        is PcAuthApi -> {
            val pcBot = bot as PcBot
            try {
                pcBot.login(
                    expectedUin = protocol.uin.takeIf { it != 0L },
                    onQrCode = { qr -> displayQrCode(qr, paths.qrCode) },
                    onQrCodeState = { status, scannedUin ->
                        val suffix = scannedUin?.let { " (uin=$it)" }.orEmpty()
                        logger.d { "二维码状态: $status$suffix" }
                    },
                )
            } catch (e: UnexpectedUinException) {
                YogurtApp.t.println(
                    TextColors.red(
                        "检测到登录账号 ${e.actualUin} 与配置中指定的 uin ${e.expectedUin} 不匹配，请检查配置或使用正确账号重新扫码。",
                    ),
                )
                throw e
            }
        }

        is AndroidAuthApi -> {
            val androidBot = bot as AndroidBot
            try {
                androidBot.login(
                    onRequireCaptchaTicket = { captchaUrl ->
                        val query = captchaUrl.substringAfter("?", "").replace("uin=0", "uin=${protocol.uin}")
                        YogurtApp.t.println("https://yogurt-captcha.ntqqrev.org/?$query")
                        YogurtApp.t.println("请打开网页完成验证码后输入 Ticket，并按 Enter 提交：")
                        readln().trim()
                    },
                    onRequireSmsCode = { countryCode, phone, smsUrl ->
                        YogurtApp.t.println("短信已发送到 $countryCode-$phone，请输入收到的验证码，并按 Enter 提交。")
                        YogurtApp.t.println("若未收到验证码，可打开下方链接完成手动验证后直接按 Enter 继续：")
                        YogurtApp.t.println(smsUrl)
                        readln().trim()
                    },
                )
            } catch (e: UnstableNetworkException) {
                YogurtApp.t.println("触发 code=237，请打开手动验证链接完成后按 Enter 重试：")
                YogurtApp.t.println(e.manualVerifyUrl)
                val _ = readlnOrNull()
                runBotLogin(bot, account, paths)
                return
            } catch (e: WtLoginException) {
                YogurtApp.t.println(TextColors.red("${e.tag} (code=${e.code})：${e.msg}"))
                throw e
            }
        }
    }

    if (protocol.uin != 0L && bot.client.uin != protocol.uin) {
        error("实际登录的 uin ${bot.client.uin} 与配置中的 ${protocol.uin} 不匹配")
    }
    logger.i { "登录成功：uin=${bot.client.uin}, uid=${bot.client.uid}" }
}
