package org.kazusa.matter.ui.components

import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.kazusa.matter.core.network.WeiboRequestHeaders
import org.kazusa.matter.core.platform.WebCookieJar
import org.kazusa.matter.core.session.SessionCookiePool
import org.kazusa.matter.core.session.SessionRenewalCoordinator
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 静默续期的 WebView 宿主：不可见、不可聚焦、只负责跑一次 SSO 并交回 Cookie。
 *
 * 为什么不复用登录页的 WebView：登录页只在用户主动登录时存在，续期要发生在任意页面。
 * 这里挂在导航根上，用 [SessionRenewalCoordinator.request] 当开关，跑完即销毁。
 *
 * 续期分两步（「永久登录」的关键）：
 * 1. 先把本地权威凭据灌进 Cookie 库（兼容 Cookie 导入登录），再走 passport SSO。
 *    如果服务端直接换发了 `ALF` 更大的 `SUB`，直接交回；
 * 2. 如果抓到的仍是旧 `ALF`（带着仍有效的旧 `SUB` 访问 SSO，服务端只会原样跳回，
 *    并不会重新签发），就**只清掉主站 `SUB` / `ALF`、保留 `SUBP` 长期会话**，再走一次
 *    SSO，让 passport 做一次真正的自动登录，换回 `ALF` 重置为 30 天后的新 `SUB`。
 *
 * 安全边界：
 * - 沿用登录页那份 UA 与第三方 Cookie 设置，避免被 passport 判成换了客户端；
 * - 只在**已经跳回目标站**时交回 Cookie（停在 signin 页说明 SSO 会话也没了，交回旧值没有意义）；
 * - 交回后由 `AuthRepository.renewSessionIfDue` 再用 `/api/config` 校验一次，WebView 说什么都不作数。
 */
@Composable
fun SessionRenewalHost(
    coordinator: SessionRenewalCoordinator,
    modifier: Modifier = Modifier
) {
    val request by coordinator.request.collectAsStateWithLifecycle()
    val activeRequest = request ?: return

    AndroidView(
        factory = { context ->
            val delivered = AtomicBoolean(false)
            // 是否已经清过主站会话并重新触发 SSO
            val forcedFreshIssue = AtomicBoolean(false)
            val mainHandler = Handler(Looper.getMainLooper())

            WebView(context).apply {
                isFocusable = false
                isFocusableInTouchMode = false
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = WeiboRequestHeaders.USER_AGENT

                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(this, true)

                // 预置当前权威凭据：Cookie 导入登录时 WebView 里本来没有 passport 会话。
                // 用 session 级 Cookie 即可，持久凭据仍只在加密 DataStore 里。
                WebCookieJar.seed(activeRequest.currentCookie)

                val expectedAlf = SessionCookiePool.alfOf(activeRequest.currentCookie)

                fun deliver(cookie: String) {
                    if (delivered.compareAndSet(false, true)) {
                        coordinator.deliver(cookie)
                    }
                }

                fun harvest(url: String?, pageFinished: Boolean) {
                    if (url == null || delivered.get()) return
                    val atSignin = url.contains("passport.weibo.com/sso/signin") ||
                        url.contains("login.sina.com.cn")
                    if (atSignin) return
                    val onTarget = url.contains("m.weibo.cn") ||
                        url.contains("weibo.com") ||
                        url.contains("sina.cn") ||
                        url.contains("crossdomain")
                    if (!onTarget) return

                    val freshest = WebCookieJar.readFreshest(url)
                    if (!SessionCookiePool.hasKey(freshest, "SUB")) return

                    val newAlf = SessionCookiePool.alfOf(freshest)
                    val extended = expectedAlf == null || newAlf == null || newAlf > expectedAlf
                    if (extended) {
                        deliver(freshest)
                        return
                    }

                    // ALF 没变大：先等页面加载结束，再清主站会话强制 passport 重新签发一次。
                    // 清完必须重新访问 SSO 入口；当前页面停在 m.weibo.cn，不会自己再走 SSO。
                    if (!pageFinished) return
                    if (forcedFreshIssue.compareAndSet(false, true)) {
                        WebCookieJar.expireMainSessionCookies()
                        mainHandler.postDelayed({
                            if (!delivered.get()) loadUrl(RENEWAL_URL)
                        }, FORCE_REISSUE_DELAY_MS)
                    } else {
                        // 已经强制换发过一次仍然没有更大的 ALF：把现状交回，由仓库判定失败
                        deliver(freshest)
                    }
                }

                webViewClient = object : WebViewClient() {
                    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                        super.doUpdateVisitedHistory(view, url, isReload)
                        harvest(url, pageFinished = false)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        harvest(url, pageFinished = true)
                    }
                }

                loadUrl(RENEWAL_URL)
            }
        },
        onRelease = { view ->
            runCatching {
                view.stopLoading()
                view.destroy()
            }
        },
        // 1dp + 全透明：必须参与布局，尺寸为 0 时部分 WebView 不触发加载
        modifier = modifier
            .size(1.dp)
            .alpha(0f)
    )
}

/** 与登录页同一个入口：passport 的 SSO 会按当前会话直接换发 Cookie 并跳回 m 站。 */
private const val RENEWAL_URL =
    "https://passport.weibo.com/sso/signin?entry=wapsso&source=wapssowb&url=https%3A%2F%2Fm.weibo.cn%2F"

/** 清 Cookie 后稍等片刻再跳 SSO，确保 CookieManager 的删除已生效。 */
private const val FORCE_REISSUE_DELAY_MS = 300L