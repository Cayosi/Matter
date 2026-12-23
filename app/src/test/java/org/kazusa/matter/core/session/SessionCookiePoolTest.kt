package org.kazusa.matter.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 续期 Cookie 合并口径：
 * - 按 `ALF` 最大选主池，旧 `SUB`/`ALF` 不能盖过 SSO 刚换发的新值；
 * - 只用其他池补缺项，不能把新旧凭据拼成自相矛盾的一份；
 * - 都没有 `ALF` 时取靠后的池（最近跳转写入）。
 */
class SessionCookiePoolTest {

    @Test
    fun `ALF 更大的 Cookie 池胜出，不被靠前的旧池覆盖`() {
        val stale = "SUB=old_sub; SUBP=old_subp; ALF=1000"
        val fresh = "SUB=new_sub; SUBP=new_subp; ALF=3000"

        val merged = SessionCookiePool.freshest(listOf(stale, fresh))

        assertTrue(merged.contains("SUB=new_sub"))
        assertTrue(merged.contains("SUBP=new_subp"))
        assertTrue(merged.contains("ALF=3000"))
        assertFalse(merged.contains("old_sub"))
    }

    @Test
    fun `同 ALF 时取靠后的池`() {
        val first = "SUB=a; ALF=2000"
        val later = "SUB=b; ALF=2000"

        val merged = SessionCookiePool.freshest(listOf(first, later))

        assertTrue(merged.contains("SUB=b"))
    }

    @Test
    fun `其他池只补缺项不覆盖主池`() {
        val primary = "SUB=new_sub; ALF=3000"
        val olderWithExtra = "SUB=old_sub; ALF=1000; SUBP=only_here; _T_WM=wm"

        val merged = SessionCookiePool.freshest(listOf(olderWithExtra, primary))

        assertTrue(merged.contains("SUB=new_sub"))
        assertTrue(merged.contains("ALF=3000"))
        assertTrue(merged.contains("SUBP=only_here"))
        assertTrue(merged.contains("_T_WM=wm"))
        assertFalse(merged.contains("old_sub"))
    }

    @Test
    fun `都没有 ALF 时取靠后的非空池`() {
        val merged = SessionCookiePool.freshest(listOf("SUB=first", "", "SUB=last"))

        assertEquals("SUB=last", merged)
    }

    @Test
    fun `空值与空串条目被剔除且空列表返回空串`() {
        assertEquals("", SessionCookiePool.freshest(listOf("", "   ")))
        assertEquals("SUB=real", SessionCookiePool.freshest(listOf("SUB=\"\"; SUB=real; EMPTY=")))
    }

    @Test
    fun `ALF 解析与键判断口径`() {
        assertEquals(3000L, SessionCookiePool.alfOf("SUB=x; ALF=3000; _T_WM=1"))
        assertNull(SessionCookiePool.alfOf("SUB=x; SUBP=y"))
        assertNull(SessionCookiePool.alfOf("XALF=100; SUB=x"))
        assertTrue(SessionCookiePool.hasKey("SUB=x; ALF=1", "SUB"))
        assertFalse(SessionCookiePool.hasKey("SUBP=x; ALF=1", "SUB"))
    }
}