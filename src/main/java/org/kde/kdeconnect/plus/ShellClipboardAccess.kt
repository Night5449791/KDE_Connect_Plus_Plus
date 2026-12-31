// SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
package org.kde.kdeconnect.plus

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clipboard access through the raw [IClipboard] binder, passing "com.android.shell" explicitly
 * as the calling package.
 *
 * ClipboardManager always passes `mContext.getOpPackageName()` to the binder. That is the app
 * package (org.kde.kdeconnect_tp) even when the Context came from
 * `createPackageContext("com.android.shell")`, which only changes `getPackageName()`.
 * ClipboardService validates that the calling package belongs to `Binder.getCallingUid()`
 * (2000 here), so the app package is rejected. With uid 2000, "com.android.shell" is an AOSP
 * special case that passes `mAppOps.checkPackage` and `addActiveOwnerLocked`, and is exempt from
 * the foreground-focus requirement.
 *
 * The IClipboard method signatures changed in Android 14 (API 34): `attributionTag` and
 * `deviceId` were added. Some vendor ROMs ship hybrid signatures, so arguments are chosen by
 * parameter type instead of by SDK level. If any reflection step is unavailable (hidden API
 * restrictions), we fall back to the public ClipboardManager rather than break worse than before.
 */
internal object ShellClipboardAccess {

    private const val TAG = "KdeConnectPlus/ClipAccess"
    private const val SHELL_PACKAGE = "com.android.shell"
    private const val USER_ID = 0
    private const val DEVICE_ID_DEFAULT = 0

    /** AOSP `IOnPrimaryClipChangedListener.dispatchPrimaryClipChanged()` is transaction 1. */
    private const val TRANSACTION_DISPATCH_PRIMARY_CLIP_CHANGED = 1
    private const val RETRY_MS = 5_000L

    @Volatile private var service: Any? = null
    @Volatile private var getMethod: Method? = null
    @Volatile private var setMethod: Method? = null
    @Volatile private var addListenerMethod: Method? = null
    @Volatile private var removeListenerMethod: Method? = null
    /** Reflection can fail before system_server finishes booting; retry instead of giving up forever. */
    private var nextAttemptAt = 0L

    /** Cached arg templates: one signature -> one immutable array, slots patched per call. */
    private class ArgTemplate(
        val args: Array<Any?>,
        val clipSlots: IntArray,
        val listenerSlots: IntArray,
    )

    private val argTemplates = HashMap<Method, ArgTemplate>()
    private val resolveFailing = AtomicBoolean(false)
    private val readFailing = AtomicBoolean(false)
    private val writeFailing = AtomicBoolean(false)
    private val listenerFailing = AtomicBoolean(false)

    /** Result of one reflection invocation; `invoked=false` means the binder is not ready. */
    private class Invocation(
        val invoked: Boolean,
        val value: Any?,
        val error: Throwable?,
    )

    /** Resolve the clipboard binder once; safe to call from any thread. */
    @Synchronized
    private fun ensure(): Boolean {
        if (service != null) return true
        val now = SystemClock.elapsedRealtime()
        if (now < nextAttemptAt) return false
        nextAttemptAt = now + RETRY_MS
        return try {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "clipboard") as? IBinder
                ?: throw IllegalStateException("clipboard binder is null")
            val stub = Class.forName("android.content.IClipboard\$Stub")
            val svc = stub.getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
                ?: throw IllegalStateException("asInterface returned null")
            service = svc
            val methods = svc.javaClass.methods
            getMethod = methods.firstOrNull { it.name == "getPrimaryClip" }
            setMethod = methods.firstOrNull { it.name == "setPrimaryClip" }
            fun listenerMethod(name: String): Method? =
                methods.firstOrNull {
                    it.name == name && it.parameterTypes.any { t ->
                        IInterface::class.java.isAssignableFrom(t)
                    }
                } ?: methods.firstOrNull { it.name == name }
            addListenerMethod = listenerMethod("addPrimaryClipChangedListener")
            removeListenerMethod = listenerMethod("removePrimaryClipChangedListener")
            resolveFailing.set(false)
            Log.i(
                TAG,
                "IClipboard ready get(${getMethod?.parameterTypes?.joinToString { it.name }}) " +
                    "set(${setMethod?.parameterTypes?.joinToString { it.name }}) " +
                    "add(${addListenerMethod?.parameterTypes?.joinToString { it.name }}) " +
                    "remove(${removeListenerMethod?.parameterTypes?.joinToString { it.name }})",
            )
            true
        } catch (t: Throwable) {
            if (resolveFailing.compareAndSet(false, true)) {
                Log.w(TAG, "IClipboard reflection unavailable, using public ClipboardManager", t)
            }
            service = null
            getMethod = null
            setMethod = null
            addListenerMethod = null
            removeListenerMethod = null
            false
        }
    }

    /** Drops the cached binder after a dead-object error so the next call re-resolves it. */
    @Synchronized
    private fun invalidate(backoff: Boolean = false) {
        service = null
        getMethod = null
        setMethod = null
        addListenerMethod = null
        removeListenerMethod = null
        argTemplates.clear()
        nextAttemptAt = if (backoff) SystemClock.elapsedRealtime() + RETRY_MS else 0L
    }

    /** True when [t] or any of its causes is [DeadObjectException]. Exposed for tests. */
    internal fun isDeadBinderFailure(t: Throwable?): Boolean {
        var current = t
        var depth = 0
        while (current != null && depth < 16) {
            if (current is DeadObjectException) return true
            val cause = current.cause
            if (cause === current) break
            current = cause
            depth++
        }
        return false
    }

    private fun invokeOnce(method: Method, clip: ClipData?, listener: IInterface?): Invocation {
        val svc = service ?: return Invocation(
            true,
            null,
            IllegalStateException("clipboard service not bound"),
        )
        return try {
            Invocation(true, method.invoke(svc, *buildArgs(method, clip, listener)), null)
        } catch (t: Throwable) {
            Invocation(true, null, t)
        }
    }

    /**
     * Invokes [methodGetter]'s method on the cached binder. On a dead binder the cache is dropped,
     * the binder is resolved again and the call retried once. If the rebind still points at a dead
     * binder, resolution backs off for [RETRY_MS] so polling does not hammer a dead service.
     */
    private fun invokeWithDeadRetry(
        methodGetter: () -> Method?,
        clip: ClipData?,
        listener: IInterface?,
    ): Invocation {
        if (!ensure()) return Invocation(false, null, null)
        val method = methodGetter() ?: return Invocation(false, null, null)
        val first = invokeOnce(method, clip, listener)
        val failure = first.error
        if (failure == null || !isDeadBinderFailure(failure)) return first
        invalidate()
        if (ensure()) {
            val rebound = methodGetter()
            if (rebound != null) {
                val retried = invokeOnce(rebound, clip, listener)
                if (retried.error == null) {
                    Log.i(TAG, "IClipboard binder reconnected after binder death")
                    return retried
                }
                if (isDeadBinderFailure(retried.error)) invalidate(backoff = true)
                return retried
            }
        }
        invalidate(backoff = true)
        return first
    }

    /** Repeated identical failures are logged once per healthy->failing transition. */
    private fun noteFailure(message: String, flag: AtomicBoolean, t: Throwable) {
        if (flag.compareAndSet(false, true)) Log.w(TAG, message, t)
    }

    private fun noteSuccess(message: String, flag: AtomicBoolean) {
        if (flag.compareAndSet(true, false)) Log.i(TAG, "$message recovered")
    }

    /**
     * Creates an `android.content.IOnPrimaryClipChangedListener` proxy backed by a real Binder.
     * AIDL marshals the listener with `listener.asBinder()`, so a plain dynamic proxy is not
     * enough: the proxy supplies the interface type and the Binder receives the one-way
     * transaction from system_server. All reflection is contained in runCatching; null means
     * "event mode unavailable" and the caller must fall back to polling.
     */
    fun createPrimaryClipChangedListener(onChanged: () -> Unit): IInterface? = runCatching {
        val listenerClass = Class.forName("android.content.IOnPrimaryClipChangedListener")
        require(listenerClass.isInterface) { "IOnPrimaryClipChangedListener is not an interface" }
        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                // AOSP assigns code 1 to dispatchPrimaryClipChanged. Vendors may prepend methods,
                // so accept the whole low AIDL range; standard binder pseudo-codes are far above.
                if (code in TRANSACTION_DISPATCH_PRIMARY_CLIP_CHANGED..100) {
                    onChanged()
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "asBinder" -> binder
                // AOSP names it dispatchPrimaryClipChanged; accept the older/alias name too.
                "dispatchPrimaryClipChanged", "onPrimaryClipChanged" -> {
                    onChanged()
                    null
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "KdeConnectPlus.PrimaryClipChangedListener"
                else -> null
            }
        }
        Proxy.newProxyInstance(listenerClass.classLoader, arrayOf(listenerClass), handler) as IInterface
    }.onFailure { Log.w(TAG, "cannot create primary-clip listener proxy", it) }.getOrNull()

    /** Registers the listener on `IClipboard`; false means the caller should keep polling. */
    fun registerPrimaryClipChangedListener(listener: IInterface): Boolean {
        val outcome = invokeWithDeadRetry({ addListenerMethod }, null, listener)
        if (!outcome.invoked) return false
        val error = outcome.error
        if (error != null) {
            noteFailure("addPrimaryClipChangedListener failed", listenerFailing, error)
            return false
        }
        noteSuccess("addPrimaryClipChangedListener", listenerFailing)
        Log.i(TAG, "primary-clip listener registered via ${addListenerMethod?.name}")
        return true
    }

    fun unregisterPrimaryClipChangedListener(listener: IInterface) {
        val outcome = invokeWithDeadRetry({ removeListenerMethod }, null, listener)
        if (!outcome.invoked) return
        val error = outcome.error
        if (error != null) {
            noteFailure("removePrimaryClipChangedListener failed", listenerFailing, error)
            return
        }
        noteSuccess("removePrimaryClipChangedListener", listenerFailing)
        Log.i(TAG, "primary-clip listener unregistered")
    }

    /** Returns the current primary clip as text, or null when empty / not readable. */
    fun read(context: Context?): String? {
        val outcome = invokeWithDeadRetry({ getMethod }, null, null)
        if (!outcome.invoked) return readPublic(context)
        val failure = outcome.error
        if (failure != null) {
            noteFailure("IClipboard getPrimaryClip failed, using public ClipboardManager", readFailing, failure)
            return readPublic(context)
        }
        return try {
            val clip = outcome.value as? ClipData
            // A null clip is a legitimate result (empty clipboard, locked device, no focus).
            // Do NOT fall back to the public ClipboardManager here: it would use the app's op
            // package name and throw "calling package does not match caller's uid". Fallback is
            // only for reflection/invocation failures.
            if (clip == null || clip.itemCount <= 0) {
                noteSuccess("IClipboard getPrimaryClip", readFailing)
                return null
            }
            val item = clip.getItemAt(0)
            // Plain text needs no Context; only content:// URIs need coerceToText.
            val text = item.text?.toString() ?: context?.let { item.coerceToText(it).toString() }
            noteSuccess("IClipboard getPrimaryClip", readFailing)
            text
        } catch (t: Throwable) {
            noteFailure("IClipboard getPrimaryClip failed, using public ClipboardManager", readFailing, t)
            readPublic(context)
        }
    }

    /** Writes plain text, returning true on success. */
    fun write(context: Context?, text: String): Boolean {
        val outcome = invokeWithDeadRetry(
            { setMethod },
            ClipData.newPlainText(null, text),
            null,
        )
        if (!outcome.invoked) return writePublic(context, text)
        val error = outcome.error
        if (error != null) {
            noteFailure("IClipboard setPrimaryClip failed, using public ClipboardManager", writeFailing, error)
            return writePublic(context, text)
        }
        noteSuccess("IClipboard setPrimaryClip", writeFailing)
        return true
    }

    /**
     * Build one template per signature (first call inspects the parameter types), then reuse it:
     * the read path allocates nothing at all, write/listener calls only copy the small template
     * and replace the ClipData / listener slots. Rules mirror [planArgs]:
     *   - first IInterface-typed parameter -> the listener binder; other interfaces -> null
     *   - ClipData -> the clip to write (read has none)
     *   - first String -> calling package "com.android.shell"; later Strings -> null attribution tags
     *   - first int -> user id; later ints -> device id / defaults (all 0)
     *   - boolean and any other primitive -> false / 0 boxed value
     *   - any other reference type -> null
     */
    @Synchronized
    private fun templateFor(method: Method): ArgTemplate = argTemplates.getOrPut(method) {
        val types = method.parameterTypes
        val args = arrayOfNulls<Any?>(types.size)
        val clipSlots = ArrayList<Int>()
        val listenerSlots = ArrayList<Int>()
        var strings = 0
        var ints = 0
        types.forEachIndexed { index, type ->
            when {
                type == ClipData::class.java -> {
                    clipSlots += index
                    args[index] = null
                }
                type.isInterface && IInterface::class.java.isAssignableFrom(type) -> {
                    listenerSlots += index
                    args[index] = null
                }
                type == String::class.java -> args[index] = if (strings++ == 0) SHELL_PACKAGE else null
                type == Integer.TYPE -> args[index] = if (ints++ == 0) USER_ID else DEVICE_ID_DEFAULT
                else -> args[index] = primitiveDefault(type)
            }
        }
        ArgTemplate(args, clipSlots.toIntArray(), listenerSlots.toIntArray())
    }

    private fun buildArgs(method: Method, clip: ClipData?, listener: IInterface?): Array<Any?> {
        val template = templateFor(method)
        if (template.clipSlots.isEmpty() && template.listenerSlots.isEmpty()) {
            return template.args
        }
        val args = template.args.copyOf()
        template.clipSlots.forEach { args[it] = clip }
        template.listenerSlots.forEach { args[it] = listener }
        return args
    }

    /** Non-null boxed default for any primitive parameter. Exposed for tests. */
    internal fun primitiveDefault(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Character.TYPE -> '\u0000'
        else -> null // reference types (attributionTag and unknown objects) stay null
    }

    /** Roles for a signature string (C=ClipData, S=String, I=int, B=boolean, ?=other). Exposed for tests. */
    internal fun planArgs(signature: String): List<String> {
        var strings = 0
        var ints = 0
        return signature.map { c ->
            when (c) {
                'C' -> "clip"
                'S' -> if (strings++ == 0) "callingPackage" else "attributionTag"
                'I' -> if (ints++ == 0) "userId" else "deviceId"
                'B' -> "boolean"
                else -> "unknown"
            }
        }
    }

    private fun readPublic(context: Context?): String? {
        val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val item = clip.getItemAt(0)
        return item.text?.toString() ?: item.coerceToText(context).toString()
    }

    private fun writePublic(context: Context?, text: String): Boolean {
        val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        return runCatching {
            cm.setPrimaryClip(ClipData.newPlainText(null, text))
            true
        }.getOrDefault(false)
    }
}
