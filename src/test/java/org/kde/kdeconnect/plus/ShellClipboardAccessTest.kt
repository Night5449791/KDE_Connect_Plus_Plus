package org.kde.kdeconnect.plus

import android.os.DeadObjectException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.InvocationTargetException

@RunWith(RobolectricTestRunner::class)
class ShellClipboardAccessTest {

    @Test
    fun planArgsMatchesAndroid12And13Signatures() {
        // getPrimaryClip(String pkg, int userId)
        assertEquals(
            listOf("callingPackage", "userId"),
            ShellClipboardAccess.planArgs("SI"),
        )
        // setPrimaryClip(ClipData clip, String callingPackage, int userId)
        assertEquals(
            listOf("clip", "callingPackage", "userId"),
            ShellClipboardAccess.planArgs("CSI"),
        )
    }

    @Test
    fun planArgsMatchesAndroid14And15Signatures() {
        // getPrimaryClip(String pkg, String attributionTag, int userId, int deviceId)
        assertEquals(
            listOf("callingPackage", "attributionTag", "userId", "deviceId"),
            ShellClipboardAccess.planArgs("SSII"),
        )
        // setPrimaryClip(ClipData, String, String attributionTag, int, int deviceId)
        assertEquals(
            listOf("clip", "callingPackage", "attributionTag", "userId", "deviceId"),
            ShellClipboardAccess.planArgs("CSSII"),
        )
    }

    @Test
    fun planArgsHandlesVendorHybridSignature() {
        // Some ROMs add attributionTag but not deviceId.
        assertEquals(
            listOf("callingPackage", "attributionTag", "userId"),
            ShellClipboardAccess.planArgs("SSI"),
        )
    }

    @Test
    fun planArgsHandlesVivoSignatureWithBoolean() {
        // vivo appends a boolean parameter; it must be filled with false, never null.
        assertEquals(
            listOf("clip", "callingPackage", "attributionTag", "userId", "deviceId", "boolean"),
            ShellClipboardAccess.planArgs("CSSIIB"),
        )
    }

    @Test
    fun primitiveDefaultsAreNeverNull() {
        // Regression: passing null for a primitive parameter makes Method.invoke throw
        // IllegalArgumentException, which forced the app back onto the failing public API.
        assertEquals(false, ShellClipboardAccess.primitiveDefault(java.lang.Boolean.TYPE))
        assertEquals(0L, ShellClipboardAccess.primitiveDefault(java.lang.Long.TYPE))
        assertEquals(0f, ShellClipboardAccess.primitiveDefault(java.lang.Float.TYPE))
        assertEquals(0.0, ShellClipboardAccess.primitiveDefault(java.lang.Double.TYPE))
        assertEquals(0.toShort(), ShellClipboardAccess.primitiveDefault(java.lang.Short.TYPE))
        assertEquals(0.toByte(), ShellClipboardAccess.primitiveDefault(java.lang.Byte.TYPE))
        assertEquals('\u0000', ShellClipboardAccess.primitiveDefault(java.lang.Character.TYPE))
    }

    @Test
    fun referenceTypesStayNull() {
        assertEquals(null, ShellClipboardAccess.primitiveDefault(String::class.java))
    }

    @Test
    fun deadBinderFailureDetectedInCauseChain() {
        val dead = DeadObjectException("binder dead")
        assertTrue(ShellClipboardAccess.isDeadBinderFailure(dead))
        assertTrue(ShellClipboardAccess.isDeadBinderFailure(InvocationTargetException(dead)))
        assertTrue(
            ShellClipboardAccess.isDeadBinderFailure(
                RuntimeException("wrapper", InvocationTargetException(dead)),
            ),
        )
        assertFalse(ShellClipboardAccess.isDeadBinderFailure(IllegalStateException("other")))
        assertFalse(ShellClipboardAccess.isDeadBinderFailure(null))
    }
}
