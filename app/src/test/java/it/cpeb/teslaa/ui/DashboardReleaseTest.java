package it.cpeb.teslaa.ui;

import android.app.Application;
import android.content.Intent;
import android.view.View;
import android.widget.TextView;
import it.cpeb.teslaa.R;
import it.cpeb.teslaa.MainActivity;
import it.cpeb.teslaa.session.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, application = Application.class, qualifiers = "uk-rUA-w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class DashboardReleaseTest {
    @Before @After public void reset() {
        SessionController state = SessionRuntime.controller();
        state.requestStop(); state.stopped(state.snapshot().generation);
    }
    @Test public void actualDashboardInflatesAndShowsStartSettingsDiagnostics() throws Exception {
        try (var c = Robolectric.buildActivity(SessionDashboardActivity.class).setup().visible()) {
            SessionDashboardActivity activity = c.get();
            assertEquals(View.VISIBLE, activity.findViewById(R.id.primary_action).getVisibility());
            assertEquals(activity.getString(R.string.ui_start), ((TextView)activity.findViewById(R.id.primary_action)).getText().toString());
            assertEquals(View.VISIBLE, activity.findViewById(R.id.diagnostics_button).getVisibility());
            assertNull(Shadows.shadowOf(activity).getNextStartedService());
            View root = activity.findViewById(R.id.dashboard_root);
            root.measure(View.MeasureSpec.makeMeasureSpec(390, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(844, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, 390, 844);
            android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(390, 844, android.graphics.Bitmap.Config.ARGB_8888);
            root.draw(new android.graphics.Canvas(bitmap));
            java.io.File dir = new java.io.File("build/reports/ui"); dir.mkdirs();
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(dir, "dashboard-uk.png"))) {
                assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out));
            } finally { bitmap.recycle(); }
            activity.findViewById(R.id.settings_button).performClick();
            Intent intent = Shadows.shadowOf(activity).getNextStartedActivity();
            assertEquals(MainActivity.class.getName(), intent.getComponent().getClassName());
        }
    }
    @Test public void hiddenAdvancedGestureSurvivesSmallDriftAndKeepsScreenOnOnlyWhileHeld() throws Exception {
        var visible = MainActivity.class.getDeclaredField("advancedSettingsVisible");
        visible.setAccessible(true);
        visible.setBoolean(null, false);
        try (var c = Robolectric.buildActivity(SessionDashboardActivity.class).setup().visible()) {
            SessionDashboardActivity activity = c.get();
            c.windowFocusChanged(true);
            View root = activity.findViewById(R.id.dashboard_root);
            root.measure(View.MeasureSpec.makeMeasureSpec(390, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(844, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, 390, 844);
            TextView brand = activity.findViewById(R.id.wordmark);
            android.text.Layout text = brand.getLayout();
            float x = brand.getTotalPaddingLeft() + text.getLineRight(0) - 1;
            float y = brand.getTotalPaddingTop() + (text.getLineTop(0) + text.getLineBottom(0)) / 2f;
            var looper = Shadows.shadowOf(android.os.Looper.getMainLooper());
            sendBrandTouch(brand, android.view.MotionEvent.ACTION_DOWN, x, y);
            assertTrue(brand.getKeepScreenOn());
            looper.idleFor(java.time.Duration.ofSeconds(5));
            sendBrandTouch(brand, android.view.MotionEvent.ACTION_UP, x, y);
            assertFalse(brand.getKeepScreenOn());
            looper.idleFor(java.time.Duration.ofSeconds(30));
            assertFalse(MainActivity.advancedSettingsVisible());

            sendBrandTouch(brand, android.view.MotionEvent.ACTION_DOWN, x, y);
            sendBrandTouch(brand, android.view.MotionEvent.ACTION_MOVE,
                    x + android.view.ViewConfiguration.get(activity).getScaledTouchSlop() / 2f, y);
            assertTrue(brand.getKeepScreenOn());
            looper.idleFor(java.time.Duration.ofSeconds(29));
            assertFalse(MainActivity.advancedSettingsVisible());
            looper.idleFor(java.time.Duration.ofSeconds(1));
            assertTrue(MainActivity.advancedSettingsVisible());
            assertFalse(brand.getKeepScreenOn());
            sendBrandTouch(brand, android.view.MotionEvent.ACTION_UP, x, y);
        } finally {
            visible.setBoolean(null, false);
        }
    }

    private static void sendBrandTouch(View view, int action, float x, float y) {
        long time = android.os.SystemClock.uptimeMillis();
        android.view.MotionEvent event = android.view.MotionEvent.obtain(time, time, action, x, y, 0);
        try { view.dispatchTouchEvent(event); } finally { event.recycle(); }
    }

    @Test public void setupDialogsRenderFullTitlesAndExplicitActions() throws Exception {
        try (var c = Robolectric.buildActivity(SessionDashboardActivity.class).setup().visible()) {
            SessionDashboardActivity activity = c.get();
            String[] methods = {"offerAutomation", "showAccessibilityHelp"};
            int[] titles = {R.string.quick_setup_title, R.string.access_help_title};
            int[] actions = {R.string.quick_setup_enable, R.string.access_help_open};
            for (int i = 0; i < methods.length; i++) {
                var method = SessionDashboardActivity.class.getDeclaredMethod(methods[i]);
                method.setAccessible(true);
                method.invoke(activity);
                android.app.Dialog dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog();
                assertNotNull(dialog);
                View content = dialog.findViewById(R.id.setup_dialog_scroll);
                assertNotNull(content);
                TextView title = dialog.findViewById(R.id.setup_dialog_title);
                TextView primary = dialog.findViewById(R.id.setup_dialog_primary);
                assertEquals(activity.getString(titles[i]), title.getText().toString());
                assertEquals(activity.getString(actions[i]), primary.getText().toString());
                assertNotNull(dialog.findViewById(R.id.setup_dialog_secondary));
                for (int width : new int[]{320, 350}) {
                    content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.AT_MOST));
                    content.layout(0, 0, width, content.getMeasuredHeight());
                    for (TextView label : new TextView[]{title, primary}) {
                        assertNotNull(label.getLayout());
                        for (int line = 0; line < label.getLayout().getLineCount(); line++)
                            assertEquals(0, label.getLayout().getEllipsisCount(line));
                        assertEquals(label.getText().length(),
                                label.getLayout().getLineEnd(label.getLayout().getLineCount() - 1));
                    }
                }
                android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(
                        content.getMeasuredWidth(), content.getMeasuredHeight(), android.graphics.Bitmap.Config.ARGB_8888);
                bitmap.eraseColor(activity.getColor(R.color.ui_surface));
                content.draw(new android.graphics.Canvas(bitmap));
                java.io.File dir = new java.io.File("build/reports/ui"); dir.mkdirs();
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(
                        new java.io.File(dir, methods[i] + "-uk.png"))) {
                    assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out));
                } finally { bitmap.recycle(); }
                dialog.cancel();
            }
        }
    }

    @Test public void aaAutomationOwnsOnlyItsMatchingGenerationAndRequest() {
        SessionController state = SessionRuntime.controller();
        state.prepare(true, false, true);
        long owner = state.requestStart();
        try (var c = Robolectric.buildActivity(SessionDashboardActivity.class).setup().visible()) {
            assertFalse(SessionDashboardActivity.openAaAutomationSettings(owner + 1, false));
            assertTrue(SessionDashboardActivity.openAaAutomationSettings(owner, false));
            assertTrue(SessionDashboardActivity.isAaAutomationSettingsOpen(owner, false));
            assertFalse(SessionDashboardActivity.isAaAutomationSettingsOpen(owner, true));
            assertFalse(SessionDashboardActivity.openAaAutomationSettings(owner, false));
            SessionDashboardActivity.finishAaAutomationSettings(owner + 1, false);
            SessionDashboardActivity.finishAaAutomationSettings(owner, true);
            assertTrue(SessionDashboardActivity.isAaAutomationSettingsOpen(owner, false));
            SessionDashboardActivity.finishAaAutomationSettings(owner, false);
            assertFalse(SessionDashboardActivity.isAaAutomationSettingsOpen(owner, false));
        }
    }

    @Test public void resumedSecondDashboardDoesNotStealOwnedSettingsRequest() {
        SessionController state = SessionRuntime.controller();
        state.prepare(true, false, true);
        long owner = state.requestStart();
        try (var first = Robolectric.buildActivity(SessionDashboardActivity.class).setup().visible()) {
            assertTrue(SessionDashboardActivity.openAaAutomationSettings(owner, false));
            first.pause();
            try (var second = Robolectric.buildActivity(SessionDashboardActivity.class).setup().visible()) {
                assertTrue(SessionDashboardActivity.isAaAutomationSettingsOpen(owner, false));
                assertFalse(SessionDashboardActivity.canOpenAutomationSettings());
                SessionDashboardActivity.finishAaAutomationSettings(owner + 1, false);
                assertTrue(SessionDashboardActivity.isAaAutomationSettingsOpen(owner, false));
                SessionDashboardActivity.finishAaAutomationSettings(owner, false);
                assertFalse(SessionDashboardActivity.isAaAutomationSettingsOpen(owner, false));
                assertTrue(SessionDashboardActivity.canOpenAutomationSettings());
            }
        }
    }

    @Test public void hotspotEarlyResultRetainsRequestUntilActualConfirmationOrCleanup() throws Exception {
        SessionController state = SessionRuntime.controller();
        state.prepare(true, false, true);
        long owner = state.requestStart();
        state.requestStop();
        state.stopped(owner);
        try (var c = Robolectric.buildActivity(SessionDashboardActivity.class).setup().visible()) {
            SessionDashboardActivity activity = c.get();
            var prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(activity);
            String key = it.cpeb.teslaa.accessibility.HotspotAccessibilityController.DISABLE_ON_STOP;
            boolean previous = prefs.getBoolean(key, false);
            prefs.edit().putBoolean(key, true).commit();
            try {
                it.cpeb.teslaa.accessibility.HotspotAccessibilityController.beginDisable(activity, owner);
                assertTrue(SessionDashboardActivity.openHotspotForShutdown(owner));
                int code = Shadows.shadowOf(activity).getNextStartedActivityForResult().requestCode;
                java.lang.reflect.Method result = SessionDashboardActivity.class.getDeclaredMethod(
                        "onActivityResult", int.class, int.class, Intent.class);
                result.setAccessible(true);
                result.invoke(activity, code, android.app.Activity.RESULT_CANCELED, null);
                assertTrue(SessionDashboardActivity.isHotspotShutdownOpen(owner));
                assertTrue(it.cpeb.teslaa.accessibility.HotspotAccessibilityController.pendingDisableFor(owner));
                SessionDashboardActivity.finishHotspotShutdown(owner);
                assertFalse(SessionDashboardActivity.isHotspotShutdownOpen(owner));
            } finally {
                it.cpeb.teslaa.accessibility.HotspotAccessibilityController.disarm();
                prefs.edit().putBoolean(key, previous).commit();
            }
        }
    }

    @Test public void lateOwnedSettingsResultDoesNotClearNewRequest() throws Exception {
        SessionController state = SessionRuntime.controller();
        state.prepare(true, false, true);
        long owner = state.requestStart();
        try (var c = Robolectric.buildActivity(SessionDashboardActivity.class).setup().visible()) {
            SessionDashboardActivity activity = c.get();
            assertTrue(SessionDashboardActivity.openAaAutomationSettings(owner, false));
            int first = Shadows.shadowOf(activity).getNextStartedActivityForResult().requestCode;
            SessionDashboardActivity.finishAaAutomationSettings(owner, false);
            assertTrue(SessionDashboardActivity.openAaAutomationSettings(owner, false));
            int second = Shadows.shadowOf(activity).getNextStartedActivityForResult().requestCode;
            assertNotEquals(first, second);
            java.lang.reflect.Method result = SessionDashboardActivity.class.getDeclaredMethod(
                    "onActivityResult", int.class, int.class, Intent.class);
            result.setAccessible(true);
            result.invoke(activity, first, android.app.Activity.RESULT_CANCELED, null);
            assertTrue(SessionDashboardActivity.isAaAutomationSettingsOpen(owner, false));
            // An immediate result from a singleTask AA Activity is not proof
            // that the settings window has left the foreground.
            result.invoke(activity, second, android.app.Activity.RESULT_CANCELED, null);
            assertTrue(SessionDashboardActivity.isAaAutomationSettingsOpen(owner, false));
            SessionDashboardActivity.finishAaAutomationSettings(owner, false);
            assertFalse(SessionDashboardActivity.isAaAutomationSettingsOpen(owner, false));
        }
    }

    @Test public void permissionSetupIncludesMicrophoneUntilGranted() {
        Application app = RuntimeEnvironment.getApplication();
        var shadow = Shadows.shadowOf(app);
        String mic = android.Manifest.permission.RECORD_AUDIO;
        shadow.denyPermissions(mic);
        assertTrue(java.util.Arrays.asList(PermissionSetupActivity.missingRuntime(app)).contains(mic));
        shadow.grantPermissions(mic);
        assertFalse(java.util.Arrays.asList(PermissionSetupActivity.missingRuntime(app)).contains(mic));
    }

    @Test public void connectedStateComesFromSessionController() {
        SessionController state = SessionRuntime.controller();
        state.prepare(true, false, true);
        long owner = state.requestStart();
        state.running(owner);
        state.browser(owner, 1); state.firstVideo(owner); state.firstAck(owner);
        try (var c = Robolectric.buildActivity(SessionDashboardActivity.class).setup().visible()) {
            assertEquals(c.get().getString(R.string.ui_stop), ((TextView)c.get().findViewById(R.id.primary_action)).getText().toString());
            assertEquals(c.get().getString(R.string.ui_connected), ((TextView)c.get().findViewById(R.id.status_browser)).getText().toString());
        }
    }
}
