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
        // The whole script is wrapped in single quotes by launchCommand(), so an embedded single
        // quote would terminate it early and corrupt commands such as `tr "\0" "\n"`.
        assertTrue(script.contains("tr \"\\0\" \"\\n\" < /proc/\$p/cmdline"))
        assertFalse(script.contains("'"))
    }

    @Test
    fun watchdogConfirmsWithFullServiceComponent() {
        val script = ShellWatchdog.buildDetachedScript()

        // Android 15 am rejects `--type`; manifest + startForeground() carry the FGS type.
        assertTrue(script.contains("am start-foreground-service --user 0 -n \$SVC"))
        assertFalse(script.contains("--type connectedDevice"))
        assertTrue(script.contains("grep -q \"\$SVC\""))
        assertFalse(script.contains("grep -q org.kde.kdeconnect.BackgroundService"))
    }

    @Test
    fun watchdogCommandStartsDetachedProcess() {
        val command = ShellWatchdog.launchCommand()
        assertTrue(command.startsWith("nohup sh -c '"))
        assertTrue(command.endsWith("kc-watchdog-loop-v2' >/dev/null 2>&1 &"))
    }
}
