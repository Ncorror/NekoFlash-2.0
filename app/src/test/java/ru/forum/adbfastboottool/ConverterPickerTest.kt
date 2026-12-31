package ru.forum.adbfastboottool

import android.app.Activity
import android.content.Intent
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.DocumentsContract
import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class ConverterPickerTest {
    @Test fun splitRecoveryUsesOnlyDocumentInSelectedPrimaryTree() {
        val authority = "com.android.externalstorage.documents"
        fun tree(id: String) = DocumentsContract.buildTreeDocumentUri(authority, id)
        val root = tree("primary:Downloads/OTA")
        val child = requireNotNull(splitPartInTree(root, "super.img.0"))
        assertEquals("primary:Downloads/OTA", DocumentsContract.getTreeDocumentId(child))
        assertEquals("primary:Downloads/OTA/super.img.0", DocumentsContract.getDocumentId(child))
        assertNull(splitPartInTree(root, "../super.img.0"))
        assertNull(splitPartInTree(tree("primary:Downloads/../OTA"), "super.img.0"))
        assertNull(splitPartInTree(tree("other:Downloads"), "super.img.0"))
        assertNull(splitPartInTree(root.buildUpon().authority("opaque.test").build(), "super.img.0"))
    }

    @Test fun pickerGoesStraightToSafAndDoesNotApplyAnInvalidatedResult() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        // Robolectric API 26–32 does not automatically grant the merged AndroidX
        // signature permission. Assert it exists before granting it in the simulator.
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        if (android.os.Build.VERSION.SDK_INT < 33) {
            val permission = "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
            val info = app.packageManager.getPermissionInfo(permission, 0)
            assertEquals(android.content.pm.PermissionInfo.PROTECTION_SIGNATURE,
                info.protectionLevel and android.content.pm.PermissionInfo.PROTECTION_MASK_BASE)
            @Suppress("DEPRECATION")
            assertTrue(app.packageManager.getPackageInfo(app.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
                .requestedPermissions.orEmpty().contains(permission))
            shadowOf(app).grantPermissions(permission)
        }
        OnboardingGate.complete()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = screen.get()
        val providerAuthority = "qa.neko.converter.pending"
        val provider = Stage2QaUiBehaviorTest.Provider().apply {
            block = true
            attachInfo(activity, ProviderInfo().apply { authority = providerAuthority })
        }
        ShadowContentResolver.registerProviderInternal(providerAuthority, provider)
        try {
            fun selectedUri() = Bundle().also(activity.sparsePanel::save).getString("sparse.uri")
            val source = activity.findViewById<View>(R.id.sparseSource)
            assertTrue(source.performClick())
            val request = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
            assertTrue(request.intent.hasCategory(Intent.CATEGORY_OPENABLE))
            assertTrue(activity.findViewById<View>(R.id.btnClearConverterSelection).performClick())
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
                Intent().setData(Uri.parse("content://sample.test/old.img"))))
            assertNull(selectedUri())
            assertTrue(source.isEnabled)

            activity.sparsePanel.select(Uri.parse("content://$providerAuthority/current.img"))
            assertTrue(source.performClick())
            val replace = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertTrue(activity.activityResultRegistry.dispatchResult(replace.requestCode, Activity.RESULT_CANCELED, null))
            assertEquals("content://$providerAuthority/current.img", selectedUri())
        } finally {
            provider.cleanup.countDown()
            screen.pause().stop().destroy()
            DeviceSessionStore.viewModelStore.clear()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
