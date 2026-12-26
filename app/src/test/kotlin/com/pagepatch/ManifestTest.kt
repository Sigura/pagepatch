package com.pagepatch

import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Reads the merged manifest, so a permission or orientation lock pulled in by a library fails here too. */
@RunWith(RobolectricTestRunner::class)
class ManifestTest {
    private val context = RuntimeEnvironment.getApplication()
    private val pm = context.packageManager

    @Test
    fun requestsNoPermissions() {
        val requested = pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toList()
        assertTrue("INTERNET must not be requested: $requested", "android.permission.INTERNET" !in requested)
        // Libraries may add the app's own signature permissions (androidx.core does); platform ones need a decision.
        assertEquals("Platform permissions", emptyList<String>(), requested.filter { it.startsWith("android.permission.") })
    }

    @Test
    fun mainActivityHasNoOrientationLockAndKeepsItsStateOnConfigChanges() {
        val info = pm.getActivityInfo(ComponentName(context, MainActivity::class.java), 0)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, info.screenOrientation)
        val required = ActivityInfo.CONFIG_ORIENTATION or ActivityInfo.CONFIG_SCREEN_SIZE or ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or
            ActivityInfo.CONFIG_SCREEN_LAYOUT or ActivityInfo.CONFIG_DENSITY or ActivityInfo.CONFIG_KEYBOARD or
            ActivityInfo.CONFIG_KEYBOARD_HIDDEN or ActivityInfo.CONFIG_NAVIGATION or ActivityInfo.CONFIG_UI_MODE
        assertEquals("configChanges", required, info.configChanges and required)
    }
}
