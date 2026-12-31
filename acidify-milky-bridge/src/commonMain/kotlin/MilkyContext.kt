package org.ntqqrev.acidify.milky

import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import org.ntqqrev.acidify.ConnectionState
import org.ntqqrev.acidify.bot.Bot
import org.ntqqrev.acidify.milky.transform.transformBotEvent
import org.ntqqrev.acidify.spi.MediaSource
import org.ntqqrev.milky.Event

public open class MilkyContext(
    public val application: Application,
    public val implName: String,
    public val implVersion: String,
    public val protocolOs: String,
    public val httpAccessToken: String,
    public val webhookEndpoints: List<WebhookEndpoint>,
    public val reportSelfMessage: Boolean,
    public val uriResolver: suspend (uri: String) -> MediaSource,
    public val codec: Codec,
    injectedBot: Bot<*>? = null,
    scope: CoroutineScope? = null,
) : CoroutineScope by (scope ?: application) {
    private var _bot: Bot<*>? = injectedBot

    public val bot: Bot<*>
        get() = _bot ?: error("MilkyContext.bot is not initialized")

    public val isBotOnline: Boolean
        get() = _bot?.client?.connectionState?.value is ConnectionState.Online

    public class WebhookEndpoint(
        public val url: String,
        public val accessToken: String,
    )

    public val eventFlow: MutableSharedFlow<Event> = MutableSharedFlow(
        extraBufferCapacity = 100,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    init {
        // 单号兼容：未显式注入 bot 时，沿用 ApplicationStarted + DI 解析的旧行为。
        if (injectedBot == null) {
            val _ = application.monitor.subscribe(ApplicationStarted) {
                val _ = launch {
                    _bot = application.dependencies.resolve<Bot<*>>()
                    startCollectors()
                }
            }
        }
    }

    /**
     * 显式启动事件收集器。多账号场景由每个 slot 在 `start()` 中调用，不依赖 ApplicationStarted，
     * 因此运行期扫码新建的 slot 也能立即收到事件。
     */
    public fun startCollectors() {
        val b = bot
        val logger = b.client.createLogger("MilkyContext")
        launch {
            b.events.collect {
                try {
                    val milkyEvent = transformBotEvent(it) ?: return@collect
                    eventFlow.emit(milkyEvent)
                } catch (e: Exception) {
                    if (e is CancellationException) {
                        currentCoroutineContext().ensureActive()
                    }
                    logger.w(e) { "处理事件 ${it::class.simpleName} 时发生错误" }
                }
            }
        }
    }

    context(scope: MediaSourceScope)
    public suspend fun resolveUri(uri: String): MediaSource =
        scope.track(uriResolver(uri))
}
