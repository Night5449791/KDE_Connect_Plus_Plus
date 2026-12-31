// SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
package org.kde.kdeconnect.plus

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.kde.kdeconnect.helpers.ThreadHelper
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * App-side Shizuku bridge. Keeps a UserService running as shell and exposes plain read / write /
 * observe methods to the clipboard plugin.
 *
 * Also owns the "auto relaunch" behaviour: every time Shizuku's binder comes back (Shizuku
 * restarted, system killed it, device rebooted) the UserService is re-bound and the shell
 * watchdog is kicked with shell identity, so clipboard sync recovers without the user opening
 * the app.
 */
object ShizukuClipboardBridge {

    private const val TAG = "KdeConnectPlus/Shizuku"
    private const val REQUEST_CODE = 0x4b44 // "KD"
    private const val BIND_TIMEOUT_MS = 3000L
    private const val BIND_COOLDOWN_MS = 5000L
    private const val WATCHER_REFRESH_MS = 30_000L

    interface Listener {
        /** Called on a binder thread with text copied while we were able to watch the clipboard. */
        fun onShellClipboardChanged(text: String)
    }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var service: IClipboardService? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var registered = false
    @Volatile private var bindInFlight = false
    @Volatile private var bindLatch: CountDownLatch? = null
    @Volatile private var bindCooldownUntil = 0L

    private val watcher = object : IClipboardWatcher.Stub() {
        override fun onClipboardChanged(text: String) {
            Log.d(TAG, "clipboard watcher callback received (chars=${text.length})")
            for (listener in listeners) {
                runCatching { listener.onShellClipboardChanged(text) }
                    .onFailure { Log.w(TAG, "clipboard listener failed", it) }
            }
        }
    }

    /** Periodic safety net: the service replaces its previous proxy, so re-registering is idempotent. */
    private val watcherRefresh = object : Runnable {
        override fun run() {
            service?.let { svc ->
                runCatching { svc.registerWatcher(watcher) }
                    .onFailure { Log.w(TAG, "periodic watcher re-register failed", it) }
            }
            mainHandler.postDelayed(this, WATCHER_REFRESH_MS)
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received, (re)binding user service")
        // Binding creates the shell UserService, which starts the detached watchdog.
        ensureBound()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku binder died, dropping clipboard service")
        onBinderDied()
    }

    /**
     * Ask the shell-side watchdog (uid 2000) to relaunch BackgroundService. A detached `nohup`
     * watchdog process keeps checking periodically even if the app is force-stopped/frozen; this
     * just forces an immediate check on boot or Shizuku restart.
     */
    fun requestWatchdogRelaunch() {
        val svc = service
        if (svc != null) {
            // requestRelaunch() already applies every ROM bypass on the shell side.
            runCatching { svc.requestRelaunch() }
                .onFailure { Log.w(TAG, "watchdog requestRelaunch failed", it) }
        } else {
            // Not bound yet: binding creates the UserService and starts the watchdog.
            ensureBound()
        }
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    bindCooldownUntil = 0L
                    ensureBound()
                } else {
                    Log.w(TAG, "Shizuku permission denied")
                }
            }
        }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IClipboardService.Stub.asInterface(binder)
            if (svc == null) {
                Log.e(TAG, "connected but binder is null")
                bindInFlight = false
                bindLatch?.countDown()
                bindCooldownUntil = SystemClock.elapsedRealtime() + BIND_COOLDOWN_MS
                return
            }
            // Publish the service before waking awaitService() waiters.
            service = svc
            bindInFlight = false
            bindCooldownUntil = 0L
            bindLatch?.countDown()
            Log.i(TAG, "clipboard user service connected")
            // Watch first: every clipboard change before registerWatcher() was lost forever.
            runCatching { svc.registerWatcher(watcher) }
                .onFailure { Log.e(TAG, "registerWatcher failed", it) }
            mainHandler.removeCallbacks(watcherRefresh)
            mainHandler.postDelayed(watcherRefresh, WATCHER_REFRESH_MS)
            runCatching {
                binder?.linkToDeath({ onBinderDied() }, 0)
            }.onFailure { Log.w(TAG, "cannot link binder death recipient", it) }
            // Heavy shell work and the initial clip push must not run on the main thread.
            ThreadHelper.runOnNewThread {
                runCatching { svc.requestRelaunch() }
                    .onFailure { Log.w(TAG, "initial watchdog relaunch failed", it) }
                runCatching { svc.getPrimaryClipText() }.getOrNull()?.let { text ->
                    mainHandler.post {
                        for (listener in listeners) {
                            runCatching { listener.onShellClipboardChanged(text) }
                                .onFailure { Log.w(TAG, "initial clip listener failed", it) }
                        }
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "clipboard user service disconnected")
            onBinderDied()
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, "clipboard user service binding died")
            onBinderDied()
        }

        override fun onNullBinding(name: ComponentName?) {
            Log.w(TAG, "clipboard user service returned a null binder")
            onBinderDied()
        }
    }

    /** Registers Shizuku callbacks once; safe to call from Application.onCreate. */
    fun install(context: Context) {
        appContext = context.applicationContext
        if (registered) return
        registered = true
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        ensureBound()
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        ensureBound()
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /** True when Shizuku is running and we hold the clipboard UserService. */
    fun isReady(): Boolean = service != null

    /** True when Shizuku is installed and its binder is reachable. */
    fun isShizukuAvailable(): Boolean = runCatching {
        Shizuku.pingBinder()
    }.getOrDefault(false)

    fun hasPermission(): Boolean = runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Asks Shizuku for permission on the main thread; the result listener re-binds on grant. */
    fun requestPermission() {
        if (!isShizukuAvailable() || hasPermission()) {
            ensureBound()
            return
        }
        mainHandler.post {
            runCatching { Shizuku.requestPermission(REQUEST_CODE) }
                .onFailure { Log.e(TAG, "requestPermission failed", it) }
        }
    }

    fun readText(): String? = runCatching { awaitService()?.getPrimaryClipText() }.getOrNull()

    fun writeText(text: String): Boolean =
        runCatching { awaitService()?.setPrimaryClipText(text) }.getOrNull() ?: false

    /**
     * Returns the service, waiting briefly for an in-flight bind. Never blocks the main thread:
     * the plugin writes the clipboard from UI callbacks, so there we only trigger the bind.
     */
    private fun awaitService(): IClipboardService? {
        service?.let { return it }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ensureBound()
            return service
        }
        if (SystemClock.elapsedRealtime() < bindCooldownUntil) return null
        ensureBound()
        val latch = bindLatch
        if (latch != null && latch.count > 0L && service == null) {
            runCatching {
                if (!latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    bindInFlight = false
                    bindCooldownUntil = SystemClock.elapsedRealtime() + BIND_COOLDOWN_MS
                    mainHandler.postDelayed({ ensureBound() }, BIND_COOLDOWN_MS + 100L)
                }
            }.onFailure {
                bindInFlight = false
                bindCooldownUntil = SystemClock.elapsedRealtime() + BIND_COOLDOWN_MS
            }
        }
        return service
    }

    @Synchronized
    fun ensureBound() {
        val context = appContext ?: return
        if (!isShizukuAvailable()) return
        if (!hasPermission()) return
        if (service != null) return
        if (bindInFlight) return
        if (SystemClock.elapsedRealtime() < bindCooldownUntil) return
        // bindUserService needs Shizuku API 10 (Shizuku 12.x+).
        if (runCatching { Shizuku.getVersion() }.getOrDefault(0) < 10) {
            Log.w(TAG, "Shizuku too old for UserService, needs API 10")
            return
        }
        bindInFlight = true
        bindLatch = CountDownLatch(1)
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuClipboardService::class.java.name)
        )
            .daemon(true)
            .processNameSuffix("clipboard")
            .debuggable(false)
            // Bump when the AIDL or the service implementation changes (oneway watcher,
            // binder-death watcher pruning, dead-binder clipboard reconnect, watcher dedupe).
            .version(5)
        runCatching {
            Shizuku.bindUserService(args, connection)
            Log.i(TAG, "bindUserService requested")
        }.onFailure {
            bindInFlight = false
            bindLatch?.countDown()
            bindCooldownUntil = SystemClock.elapsedRealtime() + BIND_COOLDOWN_MS
            Log.e(TAG, "bindUserService failed", it)
        }
    }

    private fun onBinderDied() {
        service = null
        bindInFlight = false
        bindLatch?.countDown()
        bindCooldownUntil = SystemClock.elapsedRealtime() + BIND_COOLDOWN_MS
        mainHandler.removeCallbacks(watcherRefresh)
        // The UserService process can die without Shizuku restarting its binder; rebind ourselves.
        // Must wait out BIND_COOLDOWN_MS, otherwise ensureBound() is a no-op and never retried.
        mainHandler.postDelayed({ ensureBound() }, BIND_COOLDOWN_MS + 100L)
    }

    @Synchronized
    private fun dropService() = onBinderDied()
}
