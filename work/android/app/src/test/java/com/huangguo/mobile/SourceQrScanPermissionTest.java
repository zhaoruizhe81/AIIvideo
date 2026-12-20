package com.huangguo.mobile;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.view.View;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowActivity;

import java.util.ArrayList;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class SourceQrScanPermissionTest {
    @Test public void albumAndCancelDoNotRequestPermission() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.CAMERA);
        try (org.robolectric.android.controller.ActivityController<SourceQrScanActivity> controller =
                     Robolectric.buildActivity(SourceQrScanActivity.class).setup()) {
            SourceQrScanActivity page = controller.get();
            ShadowActivity shadow = shadowOf(page);
            assertNull(shadow.getLastRequestedPermission());
            click(page, "从相册选择图片或 GIF");
            ShadowActivity.IntentForResult picker = shadow.getNextStartedActivityForResult();
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.intent.getAction());
            assertEquals("image/*", picker.intent.getType());
            page.onActivityResult(picker.requestCode, Activity.RESULT_CANCELED, null);
            assertNull(shadow.getLastRequestedPermission());
            click(page, "开启相机");
            assertArrayEquals(new String[]{Manifest.permission.CAMERA}, shadow.getLastRequestedPermission().requestedPermissions);
        }
    }

    private static void click(Activity page, String text) {
        ArrayList<View> views = new ArrayList<>();
        page.getWindow().getDecorView().findViewsWithText(views, text, View.FIND_VIEWS_WITH_TEXT);
        assertEquals(1, views.size());
        assertTrue(views.get(0).isShown());
        assertTrue(views.get(0).performClick());
    }
}
