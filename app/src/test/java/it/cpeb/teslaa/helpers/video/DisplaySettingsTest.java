package it.cpeb.teslaa.helpers.video;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, application = Application.class)
public class DisplaySettingsTest {
    private SharedPreferences preferences() {
        SharedPreferences p = RuntimeEnvironment.getApplication().getSharedPreferences("test-display", Context.MODE_PRIVATE);
        p.edit().clear().commit();
        return p;
    }

    @After public void cleanup() { DisplaySettings.end(); }

    @Test public void browserFirstUsesMeasuredGeometryWithoutChangingManualDpi() {
        SharedPreferences p = preferences();
        DisplaySettings.dpi(p, 130);
        DisplaySettings.begin(p);
        assertEquals(1, DisplaySettings.current(p).resolution);
        DisplaySettings.Snapshot actual = DisplaySettings.observeAndFreeze(p, 1266, 712);
        assertEquals(1, actual.resolution);
        assertEquals(130, actual.dpi);
        assertSame(actual, DisplaySettings.freeze(p));
        assertEquals(14, actual.widthMargin);
    }

    @Test public void freshTeslaSizedViewportUsesEconomicalDefaults() {
        SharedPreferences p = preferences();
        DisplaySettings.begin(p);
        DisplaySettings.Snapshot actual = DisplaySettings.observeAndFreeze(p, 773, 601);
        assertEquals("auto", actual.mode);
        assertEquals(ScreenCalc.RES_720, actual.resolution);
        assertEquals(130, actual.dpi);
        assertEquals(1280, actual.codedWidth);
        assertEquals(720, actual.codedHeight);
        assertEquals(507, actual.widthMargin);
        assertEquals(119, actual.heightMargin);
        assertTrue(DisplaySettings.diagnostic(p).contains("logicalArea=951x740dp"));
    }

    @Test public void teslaHighDprUses720AndAutomaticScaleUnlessManuallyOverridden() {
        SharedPreferences p = preferences();
        DisplaySettings.begin(p);
        DisplaySettings.Snapshot actual = DisplaySettings.observeAndFreeze(p, 1183, 920, true);
        assertEquals(ScreenCalc.RES_720, actual.resolution);
        assertEquals(155, actual.dpi);
        assertEquals(354, actual.widthMargin);
        assertEquals(0, actual.heightMargin);
        DisplaySettings.dpi(p, 130);
        assertTrue(DisplaySettings.applySavedDpi(p, actual));
        DisplaySettings.Snapshot manual = DisplaySettings.active();
        assertEquals(130, manual.dpi);
        DisplaySettings.dpi(p, DisplaySettings.AUTO_DPI);
        assertTrue(DisplaySettings.applySavedDpi(p, manual));
        assertEquals(155, DisplaySettings.active().dpi);
    }

    @Test public void dpiDefaultsAndExistingProfilesArePreserved() {
        SharedPreferences p = preferences();
        assertEquals(DisplaySettings.AUTO_DPI, DisplaySettings.dpiPreference(p));
        assertEquals(155, DisplaySettings.dpi(p));
        DisplaySettings.dpi(p, 160);
        assertEquals(160, DisplaySettings.dpi(p));
        p.edit().remove("display_profile.default.dpi").putInt("dpi", 190).commit();
        assertEquals(190, DisplaySettings.dpi(p));
        p.edit().putString("display_profile", "car").commit();
        DisplaySettings.dpi(p, 130);
        assertEquals(130, DisplaySettings.dpi(p));
        p.edit().putString("display_profile", "default").commit();
        assertEquals(190, DisplaySettings.dpi(p));
        p.edit().putString("display_profile", "car").commit();
        assertEquals(130, DisplaySettings.dpi(p));
    }

    @Test public void dpiAppliesBeforeNegotiationAndStaysFrozenAfterward() {
        SharedPreferences p = preferences();
        DisplaySettings.begin(p);
        DisplaySettings.dpi(p, 160);
        assertEquals(160, DisplaySettings.active().dpi);
        DisplaySettings.dpi(p, 130);
        assertEquals(130, DisplaySettings.active().dpi);
        DisplaySettings.Snapshot negotiated = DisplaySettings.observeAndFreeze(p, 773, 601);
        assertEquals(130, negotiated.dpi);
        DisplaySettings.dpi(p, 140);
        assertSame(negotiated, DisplaySettings.active());
        assertEquals(140, DisplaySettings.dpi(p));
        assertTrue(DisplaySettings.diagnostic(p).contains("logicalArea=951x740dp"));
        assertTrue(DisplaySettings.diagnostic(p).contains("applies next Start"));
        DisplaySettings.end();
        DisplaySettings.begin(p);
        assertEquals(140, DisplaySettings.active().dpi);
    }

    @Test public void changingAnotherProfileNeverMutatesActiveProfile() {
        SharedPreferences p = preferences();
        DisplaySettings.begin(p);
        p.edit().putString("display_profile", "other").commit();
        DisplaySettings.dpi(p, 135);
        assertEquals(155, DisplaySettings.active().dpi);
        assertEquals(135, DisplaySettings.dpi(p));
        assertTrue(DisplaySettings.diagnostic(p).contains("currentPreferenceDPI=155"));
    }

    @Test public void portraitFirstNegotiatesPortraitAndLaterResizePreservesWireGeometry() {
        SharedPreferences p = preferences();
        DisplaySettings.begin(p);
        DisplaySettings.Snapshot portrait = DisplaySettings.observeAndFreeze(p, 1000, 2000);
        assertEquals(2, portrait.resolution);
        int contentWidth = portrait.codedWidth - portrait.widthMargin;
        int contentHeight = portrait.codedHeight - portrait.heightMargin;
        assertEquals(0.5, contentWidth / (double) contentHeight, 0.002);
        assertSame(portrait, DisplaySettings.observeAndFreeze(p, 1440, 900));
        assertEquals(contentWidth, DisplaySettings.active().codedWidth - DisplaySettings.active().widthMargin);
        assertEquals(contentHeight, DisplaySettings.active().codedHeight - DisplaySettings.active().heightMargin);
        DisplaySettings.end();
        DisplaySettings.begin(p);
        assertEquals(1440, DisplaySettings.current(p).width);
        assertEquals(900, DisplaySettings.current(p).height);
    }

    @Test public void previewUsesConfirmedPortraitWithoutChangingLegacyNegotiation() {
        SharedPreferences p = preferences();
        DisplaySettings.begin(p);
        DisplaySettings.Snapshot portrait = DisplaySettings.observeAndFreeze(p, 1180, 1509, true);
        assertEquals(ScreenCalc.RES_1080_PORTRAIT, portrait.resolution);
        assertEquals(200, portrait.dpi);
        assertTrue(DisplaySettings.diagnostic(p).contains("logicalArea=864x1105dp"));
        DisplaySettings.end();
        assertEquals(ScreenCalc.RES_1080_PORTRAIT, DisplaySettings.preview(p).resolution);
        assertEquals(200, DisplaySettings.dpi(p));
        DisplaySettings.begin(p);
        assertEquals(ScreenCalc.RES_1080, DisplaySettings.freeze(p).resolution);
        DisplaySettings.end();
        DisplaySettings.begin(p);
        assertEquals(ScreenCalc.RES_1080_PORTRAIT, DisplaySettings.observeAndFreeze(p, 1180, 1509, true).resolution);
    }

    @Test public void nativePortraitAndDpiReprojectionUseOneFrozenGeometry() {
        SharedPreferences p = preferences();
        DisplaySettings.begin(p);
        DisplaySettings.Snapshot initial = DisplaySettings.observeAndFreeze(p, 720, 1280, true);
        assertEquals(3, initial.resolution);
        assertEquals(135, initial.dpi);
        assertEquals(0, initial.widthMargin);
        assertEquals(0, initial.heightMargin);
        DisplaySettings.dpi(p, 140);
        assertTrue(DisplaySettings.applySavedDpi(p, initial));
        assertEquals(140, DisplaySettings.active().dpi);
        assertEquals(3, DisplaySettings.active().resolution);
        assertFalse(DisplaySettings.applySavedDpi(p, initial));
        assertSame(DisplaySettings.active(), DisplaySettings.observeAndFreeze(p, 1280, 720, true));
    }

    @Test public void nativePortraitPreservesManualDpiAndRestoresAutoOnDemand() {
        SharedPreferences p = preferences();
        DisplaySettings.dpi(p, 235);
        DisplaySettings.begin(p);
        DisplaySettings.Snapshot manual = DisplaySettings.observeAndFreeze(p, 1180, 1509, true);
        assertEquals(235, manual.dpi);
        DisplaySettings.dpi(p, DisplaySettings.AUTO_DPI);
        assertTrue(DisplaySettings.applySavedDpi(p, manual));
        assertEquals(200, DisplaySettings.active().dpi);
        assertEquals(manual.widthMargin, DisplaySettings.active().widthMargin);
        assertEquals(manual.heightMargin, DisplaySettings.active().heightMargin);
        assertEquals(manual.resolution, DisplaySettings.active().resolution);
    }

    @Test public void lateCarProfileOnlyAppliesBeforeFirstGeometryFreeze() {
        SharedPreferences p = preferences();
        DisplaySettings.begin(p);
        assertTrue(DisplaySettings.pendingDefaultProfile());
        p.edit().putString("display_profile", "car").putInt("display_profile.car.dpi", 150).commit();
        DisplaySettings.refreshPendingProfile(p);
        assertEquals("car", DisplaySettings.active().profile);
        assertEquals(150, DisplaySettings.active().dpi);
        assertFalse(DisplaySettings.pendingDefaultProfile());
        DisplaySettings.Snapshot negotiated = DisplaySettings.observeAndFreeze(p, 773, 601);
        p.edit().putString("display_profile", "other").commit();
        DisplaySettings.refreshPendingProfile(p);
        assertSame(negotiated, DisplaySettings.active());
        DisplaySettings.end();
        p.edit().putString("display_profile", "default").commit();
        DisplaySettings.begin(p);
        DisplaySettings.Snapshot frozen = DisplaySettings.freeze(p);
        p.edit().putString("display_profile", "car").commit();
        DisplaySettings.refreshPendingProfile(p);
        assertSame(frozen, DisplaySettings.active());
    }

    @Test public void discoveryFirstNeverChangesActiveGeometryOnLateBrowserRequest() {
        SharedPreferences p = preferences();
        DisplaySettings.begin(p);
        DisplaySettings.Snapshot initial = DisplaySettings.freeze(p);
        assertSame(initial, DisplaySettings.observeAndFreeze(p, 1266, 712));
        assertEquals(1, initial.resolution);
        DisplaySettings.end();
        DisplaySettings.begin(p);
        assertEquals(1, DisplaySettings.current(p).resolution);
    }
}
