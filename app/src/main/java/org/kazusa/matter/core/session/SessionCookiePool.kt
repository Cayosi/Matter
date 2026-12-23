package org.kazusa.matter.core.session

/**
 * 从 WebView 各域名 Cookie 池里挑出「最新」的一份并合并。
 *
 * 登录页用 `AuthCookieSanitizer.canonicalize` 的「先出现者胜」是为了防两个账号串号；
 * 但静默续期时同一个账号在各域名的 Cookie 新旧并不一致：m.weibo.cn 往往还留着上一次
 * 登录的旧 `SUB`/`ALF`，passport SSO 换发的新凭据落在 weibo.com / 当前跳转域名上。
 * 如果仍按域名顺序取第一个非空值，就会拿旧 `SUB` + 旧 `ALF` 去比对，续期永远被判成
 * 「ALF 没有变大」的空转——这正是「每天在用却 30 天准时掉线」的直接原因之一。
 *
 * 因此续期路径改为：
 * 1. 以 `ALF` 最大的 Cookie 池为主池（`ALF` 就是服务端给的会话到期时间，越大越新）；
 * 2. 只用其他池补齐主池里缺失的键，绝不让旧值覆盖主池的 `SUB` / `ALF`；
 * 3. 都没有 `ALF` 时取靠后的非空池（越靠后越是刚发生的跳转写入的）。
 *
 * 纯函数、无 Android 依赖，便于单测覆盖。
 */
object SessionCookiePool {

    private const val ALF_KEY = "ALF"

    /**
     * @param pools 按「域名优先级」排列的 Cookie 串列表，例如 m.weibo.cn、weibo.com、passport、当前 URL。
     * @return 合并后的单个 Cookie 串；全部为空时返回空串。
     */
    fun freshest(pools: List<String>): String {
        val parsed = pools.map { parse(it) }.filter { it.isNotEmpty() }
        if (parsed.isEmpty()) return ""

        var primaryIndex = 0
        var primaryAlf = Long.MIN_VALUE
        parsed.forEachIndexed { index, cookies ->
            val alf = cookies[ALF_KEY]?.toLongOrNull() ?: Long.MIN_VALUE
            // 相同 ALF 时选靠后的池：它更可能是最近一次跳转写入的
            if (alf >= primaryAlf) {
                primaryAlf = alf
                primaryIndex = index
            }
        }

        val merged = linkedMapOf<String, String>()
        merged.putAll(parsed[primaryIndex])
        parsed.forEachIndexed { index, cookies ->
            if (index == primaryIndex) return@forEachIndexed
            cookies.forEach { (key, value) ->
                if (!merged.containsKey(key)) merged[key] = value
            }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** 取 Cookie 串里的 `ALF` 过期时间（Unix 秒）；没有或不是数字返回 null。 */
    fun alfOf(cookieHeader: String): Long? = parse(cookieHeader)[ALF_KEY]?.toLongOrNull()

    /** Cookie 串里是否有某个非空键（用于判断是否真的拿到了 `SUB`）。 */
    fun hasKey(cookieHeader: String, key: String): Boolean = parse(cookieHeader).containsKey(key)

    /** 解析一份 Cookie 串：同键先出现者胜，空值 / `""` 剔除（与登录页规范化口径一致）。 */
    private fun parse(cookieString: String): LinkedHashMap<String, String> {
        val cookies = linkedMapOf<String, String>()
        cookieString.split(";").forEach { item ->
            val trimmed = item.trim()
            if (trimmed.isEmpty()) return@forEach
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx <= 0) return@forEach
            val key = trimmed.substring(0, eqIdx).trim()
            val value = trimmed.substring(eqIdx + 1).trim()
            if (key.isBlank() || value.isEmpty() || value == "\"\"") return@forEach
            if (!cookies.containsKey(key)) cookies[key] = value
        }
        return cookies
    }
}