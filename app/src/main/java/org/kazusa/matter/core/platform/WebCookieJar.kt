package org.kazusa.matter.core.platform

import android.webkit.CookieManager
import org.kazusa.matter.core.session.SessionCookiePool

/**
 * WebView Cookie 库的统一操作：预置、读取、只清主站会话。
 *
 * 登录页与静默续期共用同一套域名与合并口径——两边不一致时会出现「登录页明明还有效、
 * 续期 WebView 却拿到一份旧的」这类时序问题。
 */
object WebCookieJar {

    /** 读取顺序：m 站最常用，其次主站，最后 passport / 跳转目标。 */
    val HOST_URLS: List<String> = listOf(
        "https://m.weibo.cn/",
        "https://weibo.cn/",
        "https://weibo.com/",
        "https://passport.weibo.com/",
        "https://sina.cn/"
    )

    /** 每个 URL 对应的注册域，用于按 Domain 属性删除 Cookie。 */
    private val COOKIE_DOMAINS: Map<String, String> = mapOf(
        "https://m.weibo.cn/" to ".weibo.cn",
        "https://weibo.cn/" to ".weibo.cn",
        "https://weibo.com/" to ".weibo.com",
        "https://passport.weibo.com/" to ".weibo.com",
        "https://sina.cn/" to ".sina.cn"
    )

    /**
     * 把本地权威凭据灌进 WebView Cookie 库（仅当前进程有效，不写持久过期时间）。
     *
     * 场景：用户用「Cookie 导入」登录，WebView 里本来没有 passport 会话；或者上次强制
     * 换发前把主站 Cookie 清掉了。续期时先补回来，passport 才有机会用 `SUBP` 自动换发。
     */
    fun seed(cookieHeader: String) {
        if (cookieHeader.isBlank()) return
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        cookieHeader.split(";").forEach { item ->
            val trimmed = item.trim()
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx <= 0) return@forEach
            val pair = trimmed.substring(0, eqIdx).trim() + "=" + trimmed.substring(eqIdx + 1).trim()
            HOST_URLS.forEach { url ->
                runCatching { manager.setCookie(url, pair) }
            }
        }
        runCatching { manager.flush() }
    }

    /** 各域名 + 当前页面的 Cookie 串，交给 [SessionCookiePool] 按新鲜度合并。 */
    fun readPools(currentUrl: String?): List<String> {
        val manager = CookieManager.getInstance()
        val pools = HOST_URLS.map { url -> manager.getCookie(url).orEmpty() }.toMutableList()
        if (!currentUrl.isNullOrBlank()) {
            pools.add(manager.getCookie(currentUrl).orEmpty())
        }
        return pools
    }

    /** 合并后最新的一份 Cookie 串。 */
    fun readFreshest(currentUrl: String?): String = SessionCookiePool.freshest(readPools(currentUrl))

    /**
     * 只删除主站登录态 `SUB` / `ALF`，**保留** `SUBP` 等 passport 长期会话。
     *
     * 为什么需要它：带着仍然有效的旧 `SUB` 访问 passport SSO，服务端只会把旧会话原样
     * 跳回，不会重新签发 `ALF`（30 天后照样过期）。把主站会话清掉后再走 SSO，passport
     * 才会拿长期会话做一次真正的自动登录，换回一份 `ALF` 重置为 30 天后的新 `SUB`。
     *
     * 失败也无副作用：持久凭据仍在 DataStore，下次续期会重新 [seed]。
     */
    fun expireMainSessionCookies() {
        val manager = CookieManager.getInstance()
        val names = listOf("SUB", "ALF")
        HOST_URLS.forEach { url ->
            val domain = COOKIE_DOMAINS[url]
            names.forEach { name ->
                runCatching {
                    manager.setCookie(url, "$name=; Max-Age=0; path=/")
                    if (domain != null) {
                        manager.setCookie(url, "$name=; Max-Age=0; path=/; domain=$domain")
                    }
                }
            }
        }
        runCatching { manager.flush() }
    }
}