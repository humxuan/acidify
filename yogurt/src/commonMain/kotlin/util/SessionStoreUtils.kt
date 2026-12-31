package org.ntqqrev.yogurt.util

import com.github.ajalt.mordant.rendering.TextColors
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import org.ntqqrev.acidify.bot.Bot
import org.ntqqrev.acidify.event.ProtocolEvent
import org.ntqqrev.acidify.model.AndroidSessionStore
import org.ntqqrev.acidify.model.PcSessionStore
import org.ntqqrev.ktfs.withFs
import org.ntqqrev.yogurt.Paths
import org.ntqqrev.yogurt.YogurtApp.t

fun loadPcSession(paths: Paths, expectedUin: Long): PcSessionStore = withFs {
    val file = paths.pcSessionStore
    if (!file.exists) return@withFs PcSessionStore.empty()
    val saved = PcSessionStore.fromJson(file.readText())
    if (expectedUin == 0L || saved.uin == 0L || saved.uin == expectedUin) {
        saved
    } else {
        t.println(TextColors.yellow("现有 SessionStore 的 uin=${saved.uin} 与配置不匹配，正在创建新 SessionStore..."))
        PcSessionStore.empty()
    }
}

fun loadAndroidSession(paths: Paths, uin: Long, password: String): AndroidSessionStore = withFs {
    val file = paths.androidSessionStore
    if (!file.exists) {
        return@withFs AndroidSessionStore.empty(uin, password).also {
            t.println("未找到 Android SessionStore，正在创建新的 SessionStore 并保存到文件...")
            file.writeText(it.toJson(), createParentDirectories = true)
        }
    }
    val saved = AndroidSessionStore.fromJson(file.readText())
    if (saved.uin == uin && saved.password == password) {
        saved
    } else {
        t.println(TextColors.yellow("现有 Android SessionStore 与配置不匹配，正在创建新 SessionStore..."))
        AndroidSessionStore.empty(uin, password)
    }
}

/**
 * 把某个账号的 session 更新持续落盘到它的 [paths]。由每个 slot 在启动时调用，独立于进程级 Application。
 */
fun Bot<*>.configureSessionStoreAutoSave(paths: Paths) = client.scope.launch(start = CoroutineStart.UNDISPATCHED) {
    val logger = client.createLogger("SessionStore")
    client.events.filterIsInstance<ProtocolEvent.SessionUpdated>().collect { event ->
        withFs {
            when (val session = event.session) {
                is PcSessionStore -> {
                    paths.pcSessionStore.writeText(session.toJson(), createParentDirectories = true)
                    logger.i { "PC SessionStore 已保存至 ${paths.pcSessionStore.absolute}" }
                }

                is AndroidSessionStore -> {
                    paths.androidSessionStore.writeText(session.toJson(), createParentDirectories = true)
                    logger.i { "Android SessionStore 已保存至 ${paths.androidSessionStore.absolute}" }
                }
            }
        }
    }
}
