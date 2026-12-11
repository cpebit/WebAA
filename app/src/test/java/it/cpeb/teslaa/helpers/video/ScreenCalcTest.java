package it.cpeb.teslaa.helpers.video;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class ScreenCalcTest {
    @Test public void legacyAndInvalidModesNeverSelect480p() {
        for (String mode : new String[]{"0", "", "3", "8", "invalid", null}) {
            assertEquals("1", ScreenCalc.normalizeMode(mode));
            assertEquals(1, ScreenCalc.resolve(mode, 1180, 919));
        }
    }

    @Test public void manualModesStayFixed() {
        assertEquals(1, ScreenCalc.resolve("1", 1180, 919));
        assertEquals(2, ScreenCalc.resolve("2", 773, 601));
    }

    @Test public void smartAutoPrefers720ForTeslaSizedViewport() {
        assertEquals(1, ScreenCalc.resolve("auto", 1280, 720));
        assertEquals(1, ScreenCalc.resolve("auto", 1100, 760));
        assertEquals(1, ScreenCalc.resolve("auto", 1170, 760));
        assertEquals(1, ScreenCalc.resolve("auto", 1180, 919));
        assertEquals(1, ScreenCalc.resolve("auto", 1180, 860));
        assertEquals(2, ScreenCalc.resolve("auto", 1440, 700));
        assertEquals(1, ScreenCalc.resolve("auto",
                ScreenCalc.normalizeViewport(773, 1.53, 7680),
                ScreenCalc.normalizeViewport(601, 1.53, 4320)));
    }

    @Test public void smartAutoUsesCssAreaOnlyForCompatible720Tier() {
        org.junit.Assert.assertTrue(ScreenCalc.preferCssGeometry("auto",773,601,1183,920,true));
        org.junit.Assert.assertFalse(ScreenCalc.preferCssGeometry("2",773,601,1183,920,true));
        org.junit.Assert.assertFalse(ScreenCalc.preferCssGeometry("auto",1440,900,2160,1350,true));
        org.junit.Assert.assertFalse(ScreenCalc.preferCssGeometry("auto",250,200,500,400,true));
    }

    @Test public void nativePortraitIsCapabilityGatedAndLandscapeIsUnchanged() {
        assertEquals(2, ScreenCalc.resolve("auto", 720, 1280));
        assertEquals(3, ScreenCalc.resolve("auto", 720, 1280, true));
        assertEquals(4, ScreenCalc.resolve("auto", 1080, 1920, true));
        assertEquals(1, ScreenCalc.resolve("auto", 773, 601, true));
        assertEquals(3, ScreenCalc.resolve("1", 1080, 1920, true));
        assertEquals(4, ScreenCalc.resolve("2", 720, 1280, true));
        assertEquals(6, ScreenCalc.getCodec(3).getNumber());
        assertEquals(7, ScreenCalc.getCodec(4).getNumber());
        assertEquals(720, ScreenCalc.getAAScreenWidthFor(3).intValue());
        assertEquals(1280, ScreenCalc.getAAScreenHeightFor(3).intValue());
        assertEquals(1080, ScreenCalc.getAAScreenWidthFor(4).intValue());
        assertEquals(1920, ScreenCalc.getAAScreenHeightFor(4).intValue());
    }

    @Test public void codecIdsStayWireCompatible() {
        assertEquals(1280, ScreenCalc.getAAScreenWidthFor(1).intValue());
        assertEquals(720, ScreenCalc.getAAScreenHeightFor(1).intValue());
        assertEquals(1920, ScreenCalc.getAAScreenWidthFor(2).intValue());
        assertEquals(1080, ScreenCalc.getAAScreenHeightFor(2).intValue());
        assertEquals(2, ScreenCalc.getCodec(1).getNumber());
        assertEquals(3, ScreenCalc.getCodec(2).getNumber());
        assertEquals(2, ScreenCalc.getCodec(0).getNumber());
    }
}
