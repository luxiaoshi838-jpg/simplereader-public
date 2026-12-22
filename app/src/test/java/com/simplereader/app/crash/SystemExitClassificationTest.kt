package com.simplereader.app.crash

import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
import android.app.ApplicationExitInfo
import android.system.OsConstants
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SystemExitClassificationTest {
    @Test
    fun cachedSigkillIsArchivedButForegroundSigkillRemainsActionable() {
        assertTrue(isSilent(ApplicationExitInfo.REASON_SIGNALED, OsConstants.SIGKILL))
        assertFalse(CrashLogStore.isSilentBackgroundExit(
            ApplicationExitInfo.REASON_SIGNALED, OsConstants.SIGKILL, IMPORTANCE_FOREGROUND, null
        ))
        assertFalse(isSilent(ApplicationExitInfo.REASON_SIGNALED, OsConstants.SIGSEGV))
    }

    @Test
    fun explicitCrashesAndAnrRemainActionableInCachedState() {
        for (reason in listOf(
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR
        )) {
            assertFalse(isSilent(reason, OsConstants.SIGKILL))
        }
    }

    @Test
    fun preservesExistingBackgroundMemoryClassifications() {
        assertTrue(isSilent(ApplicationExitInfo.REASON_LOW_MEMORY, 0))
        assertTrue(CrashLogStore.isSilentBackgroundExit(
            ApplicationExitInfo.REASON_OTHER, 0, IMPORTANCE_CACHED, "mem_pressure"
        ))
        assertFalse(isSilent(ApplicationExitInfo.REASON_OTHER, 0))
    }

    private fun isSilent(reason: Int, status: Int): Boolean =
        CrashLogStore.isSilentBackgroundExit(reason, status, IMPORTANCE_CACHED, null)
}
