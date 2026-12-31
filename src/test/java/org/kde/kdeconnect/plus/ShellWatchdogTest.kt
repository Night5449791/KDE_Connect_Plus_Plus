package org.kde.kdeconnect.plus

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellWatchdogTest {

    @Test
    fun watchdogMatchesMainProcessNotTruncatedComm() {
        val script = ShellWatchdog.buildDetachedScript()

        // pidof is only a first-stage filter: comm is truncated to 15 bytes and the
        // :clipboard / :files UserService processes share it with the main process.
        assertTrue(script.contains("main_alive()"))
        assertTrue(script.contains("/proc/\$p/cmdline"))
        assertTrue(script.contains("[ \"\$c\" = \"\$PKG\" ]"))
        assertFalse(script.contains("alive=\$(pidof -s \$PKG)"))
        assertTrue(script.contains("if ! main_alive"))
    }

    @Test
    fun watchdogConfirmsWithFullServiceComponentAndFgsType() {
        val script = ShellWatchdog.buildDetachedScript()

        assertTrue(script.contains("am start-foreground-service --user 0 --type connectedDevice -n \$SVC"))
        assertTrue(script.contains("grep -q \"\$SVC\""))
        assertFalse(script.contains("grep -q org.kde.kdeconnect.BackgroundService"))
    }

    @Test
    fun watchdogCommandStartsDetachedProcess() {
        val command = ShellWatchdog.launchCommand()
        assertTrue(command.startsWith("nohup sh -c '"))
        assertTrue(command.endsWith("kc-watchdog-loop' >/dev/null 2>&1 &"))
    }
}
