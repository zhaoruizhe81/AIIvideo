package com.huangguo.mobile;

import android.content.Intent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;

import static org.junit.Assert.*;

/** 在不支持原生解码的 ABI 上验证视图重建和进度交接，不加载 libVLC 或访问网络。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class VlcFeedLifecycleTest {
    private static Intent intent(String json) {
        return new Intent().putExtra(VlcPlayerActivity.EXTRA_PAYLOAD, json);
    }

    private static View videoView(VlcPlayerActivity activity) {
        ViewGroup root = activity.findViewById(android.R.id.content);
        return ((ViewGroup) root.getChildAt(0)).getChildAt(0);
    }

    @Test public void singleTaskReplacesBothViewAndPlaybackData() throws Exception {
        ShadowBuild.setSupportedAbis(new String[]{"x86"});
        Intent first = intent("{\"id\":\"first\",\"episode\":7,\"start\":15000,\"cover\":\"old\"}");
        ActivityController<VlcPlayerActivity> controller = Robolectric.buildActivity(
                VlcPlayerActivity.class, first).create().start().resume();
        VlcPlayerActivity activity = controller.get();
        View single = videoView(activity);
        assertTrue(single instanceof SurfaceView);
        activity.onNewIntent(intent("{"));
        assertSame(single, videoView(activity));
        assertNull(VlcPlayerActivity.takeLastSession(activity));

        activity.onNewIntent(intent("{\"id\":\"series\",\"eps\":[2,5,9],\"index\":1}"));
        VlcFeedPager pager = (VlcFeedPager) videoView(activity);
        assertEquals(3, pager.getAdapter().getItemCount());
        JSONObject progress = VlcPlayerActivity.takeLastSession(activity);
        assertEquals("first", progress.getString("id"));
        assertEquals(7, progress.getInt("episode"));
        assertEquals(15000, progress.getLong("position"));
        assertNull(VlcPlayerActivity.takeLastSession(activity));

        activity.onNewIntent(intent("{\"id\":\"last\"}"));
        assertTrue(videoView(activity) instanceof SurfaceView);
        assertNotSame(single, videoView(activity));
        assertNull(VlcPlayerActivity.takeLastSession(activity));
        controller.pause().stop().destroy();
        progress = VlcPlayerActivity.takeLastSession(activity);
        assertEquals("last", progress.getString("id"));
        assertEquals("single", progress.getString("mode"));
        assertEquals("", progress.getString("cover"));
        assertEquals(1, progress.getInt("episode"));
        assertEquals(0, progress.getLong("position"));
    }
}
