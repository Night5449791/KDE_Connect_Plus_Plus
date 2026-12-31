// SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
package org.kde.kdeconnect.plus

import android.util.Log
import org.kde.kdeconnect_tp.BuildConfig

/**
 * Keeps the app's BackgroundService alive using a standalone shell-identity watchdog process.
 *
 * Why not a timer inside the Shizuku UserService: when the app process is force-stopped / frozen
 * (vivo OriginOS and friends), Shizuku cancels the UserService's binder work, so an in-process
 * timer stops exactly when it is needed most. A completely detached `nohup sh` process, started
 * with shell (uid 2000) privileges, keeps running across force-stop/reboot-freeze and can relaunch
 * the app's foreground service via `am start-foreground-service` (shell is exempt from the
 * background-FGS restriction).
 *
 * Power: the old loop ran `dumpsys activity services` every 20s (4320x/day); each call forces
 * system_server to dump/format all services (50-300ms CPU). The loop uses a near-free `pidof`
 * as the first-stage probe, then matches `/proc/<pid>/cmdline` exactly so the daemon UserService
 * processes (which share the same 15-byte truncated `comm`) cannot be mistaken for the main
 * process. `dumpsys` is only used to confirm a suspected death. All revive commands are merged
 * into a single shell invocation.
 */
internal object ShellWatchdog {

    private const val TAG = "KdeConnectPlus/Watchdog"
    // Versioned so an app update does not mistake a still-running old watchdog for the current
    // loop. Bump whenever the detached script changes.
    private const val MARKER = "kc-watchdog-loop-v2"
    private const val LEGACY_MARKER = "kc-watchdog-loop"
    private const val PID_FILE = "/data/local/tmp/kc_watchdog.pid"

    private val packageName: String = BuildConfig.APPLICATION_ID
    private val serviceComponent: String = "$packageName/org.kde.kdeconnect.BackgroundService"

    /**
     * 轮询间隔（秒）。旧值 20s -> 4320 次/天且每次都是重量级 dumpsys；
     * 现在 60s -> 1440 次/天（1/3），且主检测换成微秒级的 pidof，耗电大幅下降。
     * 60s 是"被 force-stop 后尽快复活"与"省电"之间的折中：最坏复活延迟约一个间隔。
     */
    private const val WATCHDOG_INTERVAL_SECONDS = 60L

    /**
     * 只有 main_alive() 判定主进程消失时才走 `dumpsys` 精确确认；这是异常路径，不需要再降频，
     * 否则 force-stop 后最坏要等 120s 才复活，用户会觉得自动启动彻底失效。
     */
    private const val FALLBACK_DUMPSYS_EVERY = 1

    /** Start (or re-attach to) the detached watchdog. Called from the UserService process. */
    fun start() {
        ensureRunning()
    }

    /** Launch the detached watchdog script if it is not already running. */
    private fun ensureRunning() {
        // PID 文件存活检查保持不变：低频，仅 UserService 创建/重连时调用。
        // 用 kill -0 <pid> 精确判活（pgrep -f 会匹配到执行检查的 shell 自身）。
        // 校验 marker，避免 PID 复用/残留文件让看门狗永远不再重建。
        val alive = exec(
            "test -f $PID_FILE && kill -0 \$(cat $PID_FILE) 2>/dev/null " +
                "&& grep -aq '$MARKER' /proc/\$(cat $PID_FILE)/cmdline >/dev/null 2>&1 && echo yes"
        )
        if (alive == "yes") {
            Log.i(TAG, "watchdog already running (pid file present)")
            return
        }
        // An app update can leave the previous script running (it loaded the old marker when
        // started). Only kill the PID recorded in the PID file and only after confirming it still
        // carries the legacy watchdog marker, so PID reuse cannot hit an unrelated process.
        val stale = exec(
            "test -f $PID_FILE && kill -0 \$(cat $PID_FILE) 2>/dev/null " +
                "&& grep -aq '$LEGACY_MARKER' /proc/\$(cat $PID_FILE)/cmdline >/dev/null 2>&1 && echo yes"
        )
        if (stale == "yes") {
            exec("kill -9 \$(cat $PID_FILE) 2>/dev/null")
            Log.i(TAG, "stopped stale watchdog")
        }
        val result = exec(launchCommand())
        Log.i(TAG, "started detached watchdog: result=$result")
    }

    /**
     * Command used both by the UserService (shell) and by the app side through
     * `Shizuku.newProcess`, so the watchdog can be started before any clipboard UserService
     * exists (boot, Shizuku restart, permission just granted).
     */
    internal fun launchCommand(): String {
        val script = buildDetachedScript()
        // `nohup ... &` detaches the loop from this process and from the Shizuku UserService.
        return "nohup sh -c '$script' >/dev/null 2>&1 &"
    }

    /**
     * 生成独立 shell 进程里跑的循环脚本。
     *
     * 存活检测为什么用 pidof 而不是 dumpsys activity services：
     *  - pidof 只读 /proc/<pid>/comm，几乎零开销，不触发 system_server 全量 dump；
     *  - dumpsys activity services 会让 system_server 遍历并格式化所有服务，单次 50-300ms CPU。
     * Android 的 comm 被内核截断到 15 字节：org.kde.kdeconnect_tp 在 comm 里表现为
     * org.kde.kdeconn。剪贴板/文件 UserService（`:clipboard` / `:files`）也是 daemon 进程，
     * 它们的 comm 与**主进程完全相同**。因此 pidof 只能当作候选筛选，必须再读
     * `/proc/<pid>/cmdline` 精确匹配主进程包名；否则 force-stop 后 daemon 还在，pidof 命中
     * 会让 revive 和 dumpsys 兜底一起被短路——这正是"自动启动不工作"的回归根因。
     * BackgroundService 运行在主进程内，所以主进程消失即视为 app 被杀。
     *
     * 复活路径的 7 条命令放在一个 shell 函数里连续执行，整段脚本由一次 `sh -c` 承载，
     * 不再为每条命令各起一个 ProcessBuilder/sh 进程。
     */
    internal fun buildDetachedScript(): String = buildString {
        append("echo \$\$ > $PID_FILE; ")
        append("PKG=$packageName; SVC=$serviceComponent; ")
        append("INTERVAL=$WATCHDOG_INTERVAL_SECONDS; FALLBACK_EVERY=$FALLBACK_DUMPSYS_EVERY; ")
        append("n=0; ")
        // 单次 sh 调用内合并所有 bypass + 拉起命令（原实现每条命令 fork 一个 sh）。
        append("revive() { ")
        append("cmd package unstop --user 0 \$PKG >/dev/null 2>&1; ")
        append("cmd appops set \$PKG RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; ")
        append("cmd appops set \$PKG RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
        append("cmd appops set \$PKG AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore >/dev/null 2>&1; ")
        append("am set-standby-bucket \$PKG active >/dev/null 2>&1; ")
        append("dumpsys deviceidle whitelist +\$PKG >/dev/null 2>&1; ")
        // Android 15 `am start-foreground-service` rejects `--type`; the service type comes from
        // the manifest (`android:foregroundServiceType="connectedDevice"`) and startForeground().
        append("am start-foreground-service --user 0 -n \$SVC >/dev/null 2>&1; ")
        append("}; ")
        // comm 截断后 :clipboard / :files 与主进程同名，按 cmdline[0] 精确识别主进程。
        append("main_alive() { ")
        append("for p in \$(pidof \${PKG:0:15} 2>/dev/null); do ")
        append("[ -r /proc/\$p/cmdline ] || continue; ")
        // Double quotes on purpose: launchCommand wraps this whole script in single quotes.
        append("c=\$(tr \"\\0\" \"\\n\" < /proc/\$p/cmdline 2>/dev/null | head -n 1); ")
        append("[ \"\$c\" = \"\$PKG\" ] && return 0; ")
        append("done; ")
        append("return 1; ")
        append("}; ")
        append("while true; do ")
        append("n=\$((n+1)); ")
        append("if ! main_alive && [ \$((n % FALLBACK_EVERY)) -eq 0 ]; then ")
        append("if ! dumpsys activity services \$PKG 2>/dev/null | grep -q \"\$SVC\"; then revive; fi; ")
        append("fi; ")
        append("sleep \$INTERVAL; ")
        append("done # $MARKER")
    }

    /** Force an immediate check+relaunch from the shell (used by boot receiver via AIDL). */
    fun requestRelaunch() {
        // bypass + unstop + 拉起服务合并为一次 exec；随后确保独立看门狗仍在运行。
        val result = exec(relaunchCommand())
        Log.i(TAG, "immediate relaunch result=$result")
        ensureRunning()
    }

    /** Refresh the shell-side ROM bypasses (合并为一次 exec)。 */
    fun refreshBypasses() {
        val result = exec(bypassCommands() + "echo ok")
        Log.i(TAG, "refreshed shell-side bypasses: $result")
    }

    /** ROM bypass 命令串（结尾带 "; "，便于拼接）。 */
    private fun bypassCommands(): String = buildString {
        append("cmd appops set $packageName RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; ")
        append("cmd appops set $packageName RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
        append("cmd appops set $packageName AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore >/dev/null 2>&1; ")
        append("am set-standby-bucket $packageName active >/dev/null 2>&1; ")
        append("dumpsys deviceidle whitelist +$packageName >/dev/null 2>&1; ")
    }

    private fun relaunchCommand(): String =
        "cmd package unstop --user 0 $packageName >/dev/null 2>&1; " +
            bypassCommands() +
            "am start-foreground-service --user 0 -n $serviceComponent >/dev/null 2>&1; echo rc=\$?"

    private fun exec(command: String): String? = runCatching {
        val process = ProcessBuilder("/system/bin/sh", "-c", command)
            .redirectErrorStream(true)
            .start()
        // Wait FIRST with a timeout: reading stdout before waitFor() can block forever when a
        // started service inherits stdout, which would hang the shell thread.
        val finished = process.waitFor(COMMAND_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        val available = process.inputStream.available()
        val output = if (available > 0) {
            ByteArray(available).let { buf ->
                val n = process.inputStream.read(buf)
                if (n > 0) String(buf, 0, n) else ""
            }
        } else ""
        output.trim().ifEmpty { null }
    }.onFailure { Log.w(TAG, "exec failed: $command", it) }.getOrNull()

    private const val COMMAND_TIMEOUT_S = 10L
}
