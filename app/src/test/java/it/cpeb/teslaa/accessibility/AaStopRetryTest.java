package it.cpeb.teslaa.accessibility;

import org.junit.Test;
import static org.junit.Assert.*;

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk = 36, application = android.app.Application.class)
public class AaStopRetryTest {
    @Test public void provenOwnershipSurvivesFailedNavigationButNotAnAcceptedStop() {
        var controller = it.cpeb.teslaa.session.SessionRuntime.controller();
        AaServerOwnership.clear();
        try {
            controller.prepare(true, false, true);
            long first = controller.requestStart();
            assertTrue(first >= 0);
            AaServerOwnership.newSession(first);
            AaServerOwnership.trackStart(first);
            assertTrue(AaServerOwnership.finishStartAction(first, true));
            assertTrue(controller.running(first));
            AaServerOwnership.connected(first, true);
            assertTrue(AaServerOwnership.authorizeStop(controller.snapshot()));
            controller.requestStop();
            controller.stopped(first);
            AaServerOwnership.cancelStop(first); // failed UI navigation, no accepted click
            controller.prepare(true, false, true);
            long second = controller.requestStart();
            AaServerOwnership.newSession(second);
            assertFalse(AaServerOwnership.stopAuthorized(first));
            assertTrue(controller.running(second));
            AaServerOwnership.connected(second, true);
            assertTrue(AaServerOwnership.authorizeStop(controller.snapshot()));
            AaServerOwnership.stopClickAccepted(second);
            assertTrue(AaServerOwnership.stopAuthorized(second)); // still allowed to verify
            controller.requestStop();
            controller.stopped(second);
            AaServerOwnership.cancelStop(second);
            controller.prepare(true, false, true);
            long third = controller.requestStart();
            AaServerOwnership.newSession(third);
            assertTrue(controller.running(third));
            AaServerOwnership.connected(third, true);
            assertFalse(AaServerOwnership.authorizeStop(controller.snapshot()));
            assertTrue(AaServerOwnership.authorizeUserStop(controller.snapshot()));
        } finally {
            controller.requestStop();
            controller.stopped(controller.snapshot().generation);
            AaServerOwnership.clear();
        }
    }

    @Test public void remoteReconnectDoesNotInheritLocalServerOwnership() {
        var controller = it.cpeb.teslaa.session.SessionRuntime.controller();
        AaServerOwnership.clear();
        try {
            controller.prepare(true, false, true);
            long first = controller.requestStart();
            AaServerOwnership.newSession(first);
            AaServerOwnership.trackStart(first);
            assertTrue(AaServerOwnership.finishStartAction(first, true));
            assertTrue(controller.running(first));
            AaServerOwnership.connected(first, true);
            assertTrue(AaServerOwnership.authorizeStop(controller.snapshot()));
            controller.requestStop();
            controller.stopped(first);
            AaServerOwnership.cancelStop(first);
            controller.prepare(true, false, true);
            long next = controller.requestStart();
            AaServerOwnership.newSession(next);
            assertTrue(controller.running(next));
            AaServerOwnership.connected(next, false);
            assertFalse(AaServerOwnership.authorizeStop(controller.snapshot()));
        } finally {
            controller.requestStop();
            controller.stopped(controller.snapshot().generation);
            AaServerOwnership.clear();
        }
    }

    @Test public void verificationProbeIsNotDueBeforeItsScheduledTime() {
        assertFalse(AaAccessibilityStopController.verificationProbeDue(1000, -1));
        assertFalse(AaAccessibilityStopController.verificationProbeDue(749, 750));
        assertTrue(AaAccessibilityStopController.verificationProbeDue(750, 750));
        assertTrue(AaAccessibilityStopController.verificationProbeDue(1999, 750));
    }

    @Test public void missingControlCanReopenWithoutAnAcceptedClick() {
        assertFalse(AaAccessibilityStopController.reopenDue(3999, 4000, 0, false));
        assertTrue(AaAccessibilityStopController.reopenDue(4000, 4000, 0, false));
        assertTrue(AaAccessibilityStopController.reopenDue(8000, 8000, 1, false));
    }

    @Test public void dashboardRecoveryIsRateLimitedAndBoundedAcrossReopens() {
        assertTrue(AaAccessibilityStopController.dashboardRetryDue(0, -1, 0));
        assertFalse(AaAccessibilityStopController.dashboardRetryDue(999, 0, 1));
        assertTrue(AaAccessibilityStopController.dashboardRetryDue(1000, 0, 1));
        assertTrue(AaAccessibilityStopController.dashboardRetryDue(2000, 1000, 2));
        assertFalse(AaAccessibilityStopController.dashboardRetryDue(3000, 2000, 3));
        assertFalse(AaAccessibilityStopController.dashboardRetryDue(3000, -1, 3));
        assertFalse(AaAccessibilityStopController.dashboardRecoveryExhausted(2999, 2000, 3));
        assertTrue(AaAccessibilityStopController.dashboardRecoveryExhausted(3000, 2000, 3));
        assertFalse(AaAccessibilityStopController.dashboardRecoveryExhausted(9000, 2000, 2));
    }

    @Test public void missingWindowRecoveryKeepsOriginalDeadlineAndBoundedRetries() {
        assertEquals(4000, AaAccessibilityStopController.recoverMissingWindowAt(1499, 0, 4000));
        assertEquals(1500, AaAccessibilityStopController.recoverMissingWindowAt(1500, 0, 4000));
        assertTrue(AaAccessibilityStopController.reopenDue(1500, 1500, 2, true));
        assertFalse(AaAccessibilityStopController.reopenDue(1500, 1500, 2, false));
        assertFalse(AaAccessibilityStopController.reopenDue(1500, 1500, 3, true));
    }

    @Test public void rejectedControlCanRetryWithoutAnUnboundedClickLoop() {
        assertTrue(AaAccessibilityService.retryDue(0, -1, 0));
        assertFalse(AaAccessibilityService.retryDue(1499, 0, 1));
        assertTrue(AaAccessibilityService.retryDue(1500, 0, 1));
        assertFalse(AaAccessibilityService.retryDue(5000, 1500, 3));
    }

    @Test public void acceptedStartMenuNeverTogglesAgainWithinSameOpening() {
        assertTrue(AaAccessibilityService.menuRetryDue(0, -1, 0, false));
        assertFalse(AaAccessibilityService.menuRetryDue(1499, 0, 1, false));
        assertTrue(AaAccessibilityService.menuRetryDue(1500, 0, 1, false));
        assertFalse(AaAccessibilityService.menuRetryDue(3000, 1500, 2, false));
        assertFalse(AaAccessibilityService.menuRetryDue(4000, 0, 1, true));
        // A new owned settings opening resets only the menu budget.
        assertTrue(AaAccessibilityService.menuRetryDue(4000, -1, 0, false));
    }

    @Test public void acceptedStopReservesOneFinalVerificationReopen() {
        assertTrue(AaAccessibilityStopController.reopenDue(8000, 8000, 2, true));
        assertFalse(AaAccessibilityStopController.reopenDue(8000, 8000, 2, false));
        assertFalse(AaAccessibilityStopController.reopenDue(10000, 8000, 3, true));
    }

    @Test public void errorRemainsTerminalForHotspotCleanup() {
        it.cpeb.teslaa.session.SessionController state = new it.cpeb.teslaa.session.SessionController();
        state.prepare(true, false, true);
        long owner = state.requestStart();
        assertFalse(HotspotAccessibilityController.terminal(state.snapshot()));
        assertTrue(state.fail(owner, "AA_TIMEOUT"));
        assertTrue(state.snapshot().cleanupRequired);
        assertTrue(state.stopped(owner));
        assertTrue(HotspotAccessibilityController.terminal(state.snapshot()));
        assertFalse(state.snapshot().cleanupRequired);
        assertEquals("AA_TIMEOUT", state.snapshot().error);
    }

    @Test public void waitingForUnlockAndAaStopDoNotRefillOrConsumeUiBudget() {
        long deadline = 30000L;
        long resumed = AaAccessibilityStopController.resumeDeadline(deadline, 1000L, 3601000L);
        assertEquals(29000L, resumed - 3601000L);
        long pausedAgain = 3602000L;
        long resumedAgain = AaAccessibilityStopController.resumeDeadline(resumed, pausedAgain, 7202000L);
        assertEquals(28000L, resumedAgain - 7202000L);
        assertEquals(resumedAgain, AaAccessibilityStopController.resumeDeadline(resumedAgain, -1L, 9000000L));
        assertEquals(30000L, AaAccessibilityStopController.resumeDeadline(30000L, 5000L, 4000L));
        assertEquals(-1L, AaAccessibilityStopController.resumeDeadline(-1L, 1000L, 50000L));
        assertEquals(51000L, AaAccessibilityStopController.resumeDeadline(2000L, 1000L, 50000L));
    }

    @Test public void eventAndWatchdogWindowScansAreCoalesced() {
        assertTrue(AaAccessibilityService.scanDue(0L, -1L));
        assertFalse(AaAccessibilityService.scanDue(79L, 0L));
        assertTrue(AaAccessibilityService.scanDue(80L, 0L));
    }

    @Test public void retryBudgetIsBoundedAndUnarmedDoesNotReopen() {
        assertFalse(AaAccessibilityStopController.reopenDue(10000, -1, 0, false));
        assertFalse(AaAccessibilityStopController.reopenDue(10000, 8000, 2, false));
    }
}
