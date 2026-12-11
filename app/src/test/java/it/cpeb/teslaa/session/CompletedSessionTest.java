package it.cpeb.teslaa.session;

import org.junit.Test;
import static org.junit.Assert.*;

public class CompletedSessionTest {
    @Test public void failedCleanupDoesNotAllowNewStartOrResetItsWarning() {
        SessionController c = new SessionController();
        c.prepare(true, false, true);
        long owner = c.requestStart();
        c.requestStop();
        assertFalse(c.cleanupFailed(owner + 1, "old"));
        assertTrue(c.cleanupFailed(owner, "test"));
        assertTrue(c.snapshot().cleanupRequired);
        assertEquals(SessionFailure.CLEANUP_FAILED.name(), c.snapshot().error);
        c.requestStop();
        c.prepare(true, false, true);
        assertEquals(-1L, c.requestStart());
        assertEquals(SessionFailure.CLEANUP_FAILED.name(), c.snapshot().error);
    }

    @Test public void delayedCleanupNeverReleasesOwnershipAndClearsAfterCompletion() {
        SessionController c = new SessionController();
        c.prepare(true, false, true);
        long owner = c.requestStart();
        c.requestStop();
        assertFalse(c.cleanupDelayed(owner + 1));
        assertTrue(c.cleanupDelayed(owner));
        assertEquals(SessionController.State.ERROR, c.snapshot().state);
        assertTrue(c.snapshot().cleanupRequired);
        c.prepare(true, false, true);
        assertEquals(-1L, c.requestStart());
        c.requestStop();
        assertEquals(SessionFailure.CLEANUP_TIMEOUT.name(), c.snapshot().error);
        assertTrue(c.stopped(owner));
        assertEquals(SessionController.State.IDLE, c.snapshot().state);
        assertEquals("", c.snapshot().error);
        c.prepare(true, false, true);
        assertTrue(c.requestStart() > owner);
    }

    @Test public void browserFirstAdmitsOneProjectionAndResetsHandshakeClock() throws Exception {
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(10);
        SessionController session = new SessionController(clock::get);
        session.prepare(true, false, true);
        long owner = session.requestStart();
        assertTrue(session.progress(owner, SessionController.Stage.CREDENTIALS));
        assertTrue(session.waitForBrowser(owner));
        assertFalse(session.beginProjection(owner));
        assertFalse(session.awaitProjection(owner, 0));
        clock.set(60_000);
        session.browserHttp(owner + 1);
        assertFalse(session.beginProjection(owner));
        session.browserHttp(owner);
        assertTrue(session.beginProjection(owner));
        assertEquals(60_000L, session.snapshot().startedAt);
        assertFalse(session.beginProjection(owner));
        assertTrue(session.running(owner));
        assertTrue(session.awaitProjection(owner, 0));
        assertFalse(session.awaitProjection(owner + 1, 0));
        session.requestStop();
        assertFalse(session.awaitProjection(owner, 0));
        assertFalse(session.beginProjection(owner));
        session.stopped(owner);
        session.prepare(true, false, true);
        long next = session.requestStart();
        assertTrue(session.progress(next, SessionController.Stage.CREDENTIALS));
        assertTrue(session.waitForBrowser(next));
        session.browserHttp(owner);
        assertFalse(session.beginProjection(next));
    }

    @Test public void waitingHttpClientsWakeOnAdmissionOrStopAndNeverAcceptStaleGeneration() throws Exception {
        for (boolean connect : new boolean[]{true, false}) {
            SessionController session = new SessionController();
            session.prepare(true, false, true);
            long owner = session.requestStart();
            assertTrue(session.progress(owner, SessionController.Stage.CREDENTIALS));
            assertTrue(session.waitForBrowser(owner));
            java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.FutureTask<Boolean> wait = new java.util.concurrent.FutureTask<>(() -> {
                entered.countDown();
                return session.awaitProjection(owner, 10_000);
            });
            Thread worker = new Thread(wait);
            worker.start();
            try {
                assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
                assertFalse(wait.isDone());
                if (connect) {
                    session.browserHttp(owner);
                    assertTrue(session.beginProjection(owner));
                    assertTrue(session.running(owner));
                } else {
                    session.requestStop();
                }
                assertEquals(connect, wait.get(2, java.util.concurrent.TimeUnit.SECONDS));
                session.requestStop();
                assertTrue(session.stopped(owner));
                session.prepare(true, false, true);
                long next = session.requestStart();
                assertNotEquals(owner, next);
                assertFalse(session.awaitProjection(owner, 0));
                assertFalse(session.beginProjection(owner));
            } finally {
                worker.interrupt();
                worker.join(1000);
            }
        }
    }

    @Test public void inactiveWaitEndsOnStopAndFailure() throws Exception {
        for (boolean fail : new boolean[]{false, true}) {
            SessionController session = new SessionController();
            session.prepare(true, false, true);
            long owner = session.requestStart();
            assertTrue(session.running(owner));
            java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.FutureTask<Void> waiter = new java.util.concurrent.FutureTask<>(() -> {
                entered.countDown();
                session.awaitInactive(owner);
                return null;
            });
            Thread worker = new Thread(waiter);
            worker.start();
            try {
                assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
                assertFalse(waiter.isDone());
                if (fail) assertTrue(session.fail(owner, "test"));
                else session.requestStop();
                waiter.get(2, java.util.concurrent.TimeUnit.SECONDS);
                assertFalse(session.isActive(owner));
            } finally {
                worker.interrupt();
                worker.join(1000);
            }
        }
    }

    @Test public void completedEvidenceIsSeparateFromLiveStateAndSurvivesDuplicateCleanup() {
        SessionController session = new SessionController(() -> 100L);
        session.prepare(true, false, true);
        long owner = session.requestStart();
        session.progress(owner, SessionController.Stage.CONNECTING);
        session.running(owner);
        session.browserHttp(owner);
        session.browser(owner, 1);
        session.firstVideo(owner);
        session.firstAck(owner);
        session.requestStop();
        assertTrue(session.stopped(owner));
        assertEquals(SessionController.State.IDLE, session.snapshot().state);
        assertEquals(-1L, session.snapshot().firstAckAt);
        SessionController.Snapshot evidence = session.lastCompleted();
        assertEquals(owner, evidence.generation);
        assertEquals(100L, evidence.firstAckAt);
        assertEquals(1, evidence.attempts);
        session.stopped(owner);
        assertSame(evidence, session.lastCompleted());
        session.prepare(true, false, true);
        long next = session.requestStart();
        assertNotEquals(owner, next);
        assertEquals(-1L, session.snapshot().firstAckAt);
        assertFalse(session.stopped(owner));
    }

    @Test public void newVideoFlowIsCapabilityGatedAndFrozenPerGeneration() {
        SessionController c = new SessionController();
        c.prepare(true,false,true);
        long owner = c.requestStart();
        assertEquals(1,c.videoAckWindow());
        assertFalse(c.admitBrowserProtocol(owner + 1,SessionController.LOW_LATENCY_PROTOCOL));
        assertTrue(c.admitBrowserProtocol(owner,SessionController.LOW_LATENCY_PROTOCOL));
        c.browserHttp(owner);
        assertEquals(2,c.videoAckWindow());
        assertFalse(c.admitBrowserProtocol(owner,SessionController.MODERN_PROTOCOL));
        assertFalse(c.admitBrowserProtocol(owner,0));
        c.requestStop();
        assertTrue(c.stopped(owner));
        c.prepare(true,false,true);
        long next = c.requestStart();
        assertEquals(1,c.videoAckWindow());
        assertTrue(c.admitBrowserProtocol(next,SessionController.MODERN_PROTOCOL));
        assertEquals(1,c.videoAckWindow());
    }

    @Test public void reprojectionRetainsNetworkOwnerAndRejectsOldSocketRevision() {
        SessionController c = new SessionController();
        c.prepare(true, false, true);
        long owner = c.requestStart();
        c.vpn(owner, true);
        assertTrue(c.admitBrowserProtocol(owner, true));
        c.browserHttp(owner);
        assertTrue(c.running(owner));
        c.browser(owner, 1);
        assertTrue(c.acceptsBrowserSocket(owner, "0"));
        assertTrue(c.requestReprojection(owner));
        assertEquals(owner, c.snapshot().generation);
        assertTrue(c.snapshot().vpnActive);
        assertFalse(c.acceptsBrowserSocket(owner, "0"));
        assertFalse(c.acceptsBrowserSocket(owner, "1"));
        assertFalse(c.configReady(owner, 0));
        assertFalse(c.requestReprojection(owner));
        assertTrue(c.running(owner));
        assertTrue(c.acceptsBrowserSocket(owner, "1"));
        assertFalse(c.acceptsBrowserSocket(owner, null));
        c.requestStop();
        assertFalse(c.acceptsBrowserSocket(owner, "1"));
    }
}
