package vn.spenairmouse.dex

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Test

class PenHostLaunchTest {
    @Test fun shellStartsTheSdkHostOnTheHandsetWithSupportedTaskFlags() {
        val token = "1234567890abcdef1234567890abcdef"
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
        val command = penHostLaunchCommand("com.dexadvanced.app", token)

        assertEquals(listOf(
            "/system/bin/am", "start", "--user", "current", "--display", "0",
            "-f", flags.toString(), "-n", "com.dexadvanced.app/vn.spenairmouse.dex.PenConnectionActivity",
            "--es", PenConnectionActivity.EXTRA_TOKEN, token
        ), command)
    }
}
