package it.cpeb.teslaa.services;

import android.app.Application;
import android.content.Context;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, application = Application.class)
public class BrowserTrustTest {
    private final Context context = RuntimeEnvironment.getApplication();

    @After public void clear() {
        BrowserTrust.end(1);
        BrowserTrust.end(2);
        BrowserTrust.end(3);
        BrowserTrust.forget(context);
    }

    @Test public void oneTimeCredentialSurvivesSessionButNotAnotherCarOrRevocation() {
        BrowserTrust.begin(context, 1, true, "car-a");
        String code = BrowserTrust.issueCode(1);
        assertNotNull(code);
        assertNull(BrowserTrust.pair(2, code));
        String cookie = BrowserTrust.pair(1, code);
        assertNotNull(cookie);
        assertTrue(cookie.contains("HttpOnly; SameSite=Strict"));
        assertTrue(BrowserTrust.authorized(1, cookie));
        assertNull(BrowserTrust.pair(1, code));
        assertFalse(BrowserTrust.authorized(2, cookie));
        assertFalse(BrowserTrust.forget(context));
        BrowserTrust.end(1);
        BrowserTrust.begin(context, 2, true, "car-b");
        assertFalse(BrowserTrust.authorized(2, cookie));
        BrowserTrust.end(2);
        BrowserTrust.begin(context, 3, true, "car-a");
        assertTrue(BrowserTrust.authorized(3, cookie));
        assertNotNull(BrowserTrust.refresh(3, cookie));
        BrowserTrust.end(3);
        assertTrue(BrowserTrust.forget(context));
        BrowserTrust.begin(context, 3, true, "car-a");
        assertFalse(BrowserTrust.authorized(3, cookie));
    }

    @Test public void pendingCarBindsOnceAndCannotBeReassigned() {
        BrowserTrust.begin(context, 1, true, null);
        assertTrue(BrowserTrust.waitingForCar(1));
        assertNull(BrowserTrust.issueCode(1));
        assertFalse(BrowserTrust.bindPendingCar(2, "car-b"));
        assertTrue(BrowserTrust.bindPendingCar(1, "car-a"));
        assertFalse(BrowserTrust.waitingForCar(1));
        assertFalse(BrowserTrust.bindPendingCar(1, "car-b"));
        String cookie = BrowserTrust.pair(1, BrowserTrust.issueCode(1));
        assertTrue(BrowserTrust.authorized(1, cookie));
        BrowserTrust.end(1);
        BrowserTrust.begin(context, 2, true, "car-b");
        assertFalse(BrowserTrust.authorized(2, cookie));
    }

    @Test public void boundedAttemptsUnknownCarAndCompatibilityMode() {
        BrowserTrust.begin(context, 1, true, "car-a");
        String code = BrowserTrust.issueCode(1);
        for (int i = 0; i < 5; i++) assertNull(BrowserTrust.pair(1, "bad"));
        assertNull(BrowserTrust.pair(1, code));
        assertNotNull(BrowserTrust.pair(1, BrowserTrust.issueCode(1)));
        BrowserTrust.end(1);
        BrowserTrust.begin(context, 2, true, null);
        assertNull(BrowserTrust.issueCode(2));
        assertFalse(BrowserTrust.authorized(2, null));
        BrowserTrust.end(2);
        BrowserTrust.begin(context, 3, false, null);
        assertTrue(BrowserTrust.authorized(3, null));
        assertNull(BrowserTrust.issueCode(3));
    }

    @Test public void revokingOneCarPreservesTheOtherCredential() {
        BrowserTrust.begin(context, 1, true, "car-a");
        String a = BrowserTrust.pair(1, BrowserTrust.issueCode(1));
        BrowserTrust.end(1);
        BrowserTrust.begin(context, 2, true, "car-b");
        String b = BrowserTrust.pair(2, BrowserTrust.issueCode(2));
        assertFalse(BrowserTrust.forget(context, "car-a"));
        BrowserTrust.end(2);
        assertEquals(java.util.Set.of("car-a", "car-b"), BrowserTrust.pairedCars(context));
        assertTrue(BrowserTrust.forget(context, "car-a"));
        assertEquals(java.util.Set.of("car-b"), BrowserTrust.pairedCars(context));
        BrowserTrust.begin(context, 3, true, "car-b");
        assertTrue(BrowserTrust.authorized(3, b));
        assertFalse(BrowserTrust.authorized(3, a));
        BrowserTrust.end(3);
    }

    @Test public void qrApprovalAndRedemptionRequireSameGenerationAndPrivateProof() throws Exception {
        BrowserTrust.begin(context, 1, true, "car-a");
        var c = BrowserTrust.challenge(1);
        assertNotNull(c);
        assertNotEquals(c.id, c.proof);
        assertFalse(c.uri().contains(c.proof));
        assertEquals(c.id, BrowserPairing.parse(c.uri()));
        assertNull(BrowserPairing.parse(c.uri() + "?approve=1"));
        assertNotNull(BrowserTrust.qrData(c));
        assertNull(BrowserTrust.redeem(1, c.id, c.proof));
        assertFalse(BrowserTrust.approve(2, c.id));
        assertTrue(BrowserTrust.approve(1, c.id));
        assertFalse(BrowserTrust.approve(1, c.id));
        assertNull(BrowserTrust.redeem(1, c.id, c.id));
        assertNotNull(BrowserTrust.redeem(1, c.id, c.proof));
        assertNull(BrowserTrust.redeem(1, c.id, c.proof));
    }

    @Test public void pinAndQrShareOneCredentialIssuerAndBoundedChallengeState() {
        BrowserTrust.begin(context, 1, true, "car-a");
        var c = BrowserTrust.challenge(1);
        for (int i=0; i<3; i++) assertNotNull(BrowserTrust.challenge(1));
        assertNull(BrowserTrust.challenge(1));
        assertTrue(BrowserTrust.approve(1, c.id));
        String pin = BrowserTrust.issueCode(1);
        assertNotNull(BrowserTrust.pair(1, pin));
        assertNull(BrowserTrust.redeem(1, c.id, c.proof));
        var newer = BrowserTrust.challenge(1);
        BrowserTrust.end(1);
        BrowserTrust.begin(context, 2, true, "car-b");
        assertFalse(BrowserTrust.approve(2, newer.id));
        assertNull(BrowserTrust.redeem(2, newer.id, newer.proof));
    }
}
