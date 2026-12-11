package it.cpeb.teslaa;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import java.util.Set;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, application = android.app.Application.class)
public class WifiReceiverTest {
    @Test public void oneCarMayUseRecentClassicAclOnlyInCompatibilityMode() {
        assertEquals("a", WifiReceiver.matchCar(Set.of("a"), Set.of(), Set.of("a"), false));
        assertNull(WifiReceiver.matchCar(Set.of("a"), Set.of(), Set.of("a"), true));
        assertNull(WifiReceiver.matchCar(Set.of("a"), null, Set.of(), false));
        assertEquals("a", WifiReceiver.matchCar(Set.of("a"), Set.of("a"), Set.of(), true));
    }

    @Test public void departingCarCannotLaunchButAnotherVerifiedCarCan() {
        assertFalse(WifiReceiver.canAdmitEvent(false, "a", "a", true));
        assertFalse(WifiReceiver.canAdmitEvent(false, "a", "b", false));
        assertTrue(WifiReceiver.canAdmitEvent(false, "a", "b", true));
        assertTrue(WifiReceiver.canAdmitEvent(true, "a", "a", true));
        assertFalse(WifiReceiver.canAdmitEvent(true, "a", null, false));
    }

    @Test public void handoffRequiresDifferentVerifiedIdentityAndTerminalOldGeneration() {
        assertFalse(WifiReceiver.canHandoff("a", "a", true));
        assertFalse(WifiReceiver.canHandoff("a", "b", false));
        assertFalse(WifiReceiver.canHandoff(null, "b", true));
        assertTrue(WifiReceiver.canHandoff("a", "b", true));
        var state = new it.cpeb.teslaa.session.SessionController();
        state.prepare(true, false, true);
        long owner = state.requestStart();
        assertFalse(WifiReceiver.canRecheck(state.snapshot(), owner, false));
        state.requestStop();
        assertFalse(WifiReceiver.canRecheck(state.snapshot(), owner, false));
        assertTrue(state.stopped(owner));
        assertFalse(WifiReceiver.canRecheck(state.snapshot(), owner, true));
        assertFalse(WifiReceiver.canRecheck(state.snapshot(), owner - 1, false));
        assertTrue(WifiReceiver.canRecheck(state.snapshot(), owner, false));
        state.prepare(true, false, true);
        assertFalse(WifiReceiver.canRecheck(state.snapshot(), owner, false));
    }

    @Test public void multipleCarsNeedUniqueActualProfileEvidence() {
        Set<String> allowed = Set.of("a", "b");
        assertEquals("b", WifiReceiver.matchCar(allowed, Set.of("b", "other"), Set.of("a"), true));
        assertNull(WifiReceiver.matchCar(allowed, Set.of("a", "b"), Set.of("a"), false));
        assertNull(WifiReceiver.matchCar(allowed, null, Set.of("a"), false));
        assertNull(WifiReceiver.matchCar(allowed, Set.of("other"), Set.of("a"), false));
    }
}
