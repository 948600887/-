package com.example.stockdiary.utils

import android.app.ApplicationExitInfo
import org.junit.Assert.assertTrue
import org.junit.Test

/** ApplicationExitInfo 摘要格式的纯函数回归：必须带退出原因与时间戳。 */
class AppExitInfoLoggerTest {

    @Test
    fun 退出原因码映射为可读名称() {
        assertTrue(AppExitInfoLogger.exitReasonName(ApplicationExitInfo.REASON_LOW_MEMORY).contains("LOW_MEMORY"))
        assertTrue(AppExitInfoLogger.exitReasonName(ApplicationExitInfo.REASON_CRASH_NATIVE).contains("CRASH_NATIVE"))
        assertTrue(AppExitInfoLogger.exitReasonName(ApplicationExitInfo.REASON_ANR).contains("ANR"))
        assertTrue(AppExitInfoLogger.exitReasonName(ApplicationExitInfo.REASON_CRASH).contains("CRASH"))
    }

    @Test
    fun 摘要包含退出原因_时间戳_进程与描述() {
        val line = AppExitInfoLogger.formatExitInfo(
            index = 0,
            processName = "com.example.stockdiary",
            timestampMillis = 1_700_000_000_000L,
            reason = ApplicationExitInfo.REASON_LOW_MEMORY,
            status = 0,
            description = "low memory\nkill",
            importance = 100,
            rssKb = 123_456L,
            pssKb = 98_765L
        )
        assertTrue(line.contains("LOW_MEMORY"))
        assertTrue("必须带原始时间戳，便于和 app.log 对齐", line.contains("1700000000000"))
        assertTrue(line.contains("process=com.example.stockdiary"))
        assertTrue("描述中的换行应压成空格", line.contains("desc=low memory kill"))
        assertTrue(line.contains("rss=123456KB"))
    }
}
