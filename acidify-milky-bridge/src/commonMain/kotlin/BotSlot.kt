package org.ntqqrev.acidify.milky

import io.ktor.util.AttributeKey
import org.ntqqrev.acidify.bot.Bot

/**
 * 单个在册账号的运行时：一个 [Bot] + 与之绑定的 [MilkyContext]（各自独立的 scope / eventFlow）。
 */
public class BotSlot(
    public val accountId: Long,
    public val bot: Bot<*>,
    public val ctx: MilkyContext,
)

/** 请求级属性键：TokenRouter 命中后把对应 [BotSlot] 写入 call.attributes。 */
public val BotSlotKey: AttributeKey<BotSlot> = AttributeKey("acidify.BotSlot")

/**
 * 进程级 token → [BotSlot] 注册表。
 *
 * 注：这里只做内存映射，token 本身即查找键。持久化到磁盘时应只保存 token 的 SHA-256 之类不可逆哈希，
 * 不要落明文。
 */
public class TokenRegistry {
    private val byToken: MutableMap<String, BotSlot> = mutableMapOf()

    public fun bind(token: String, slot: BotSlot) {
        require(token.isNotEmpty()) { "account token must not be empty" }
        byToken[token] = slot
    }

    public fun revoke(token: String) {
        byToken.remove(token)
    }

    /** 未命中返回 null —— 调用方必须 401，禁止回落到某个默认账号。 */
    public fun lookup(token: String): BotSlot? = if (token.isEmpty()) null else byToken[token]

    public fun all(): Collection<BotSlot> = byToken.values.toList()
}
