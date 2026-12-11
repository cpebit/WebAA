package it.cpeb.teslaa.session;
import org.junit.Test;
import static org.junit.Assert.*;
public class BrowserGenerationTest {
 @Test public void onlyNeverConnectedRunningGenerationQualifiesForInitialWssExpiry() {
    SessionController state = new SessionController(() -> 100L);
    state.prepare(true,false,true);
    long owner=state.requestStart();
    assertFalse(state.waitingForInitialBrowser(owner));
    assertTrue(state.running(owner));
    assertTrue(state.waitingForInitialBrowser(owner));
    assertFalse(state.waitingForInitialBrowser(owner-1));
    assertTrue(state.markBrowserConfigSent(owner));
    assertFalse(state.markBrowserConfigSent(owner));
    assertFalse(state.markBrowserConfigSent(owner+1));
    state.browser(owner,1);
    assertFalse(state.waitingForInitialBrowser(owner));
    state.browser(owner,0);
    assertFalse(state.waitingForInitialBrowser(owner));
    state.requestStop();
    assertFalse(state.waitingForInitialBrowser(owner));
    assertFalse(state.markBrowserConfigSent(owner));
    state.stopped(owner);
    state.prepare(true,false,true);
    long next=state.requestStart(); state.running(next);
    assertTrue(state.waitingForInitialBrowser(next));
    assertTrue(state.markBrowserConfigSent(next));
    assertFalse(state.waitingForInitialBrowser(owner));
 }

 @Test public void reconnectRequiresNewFrameAndAck() {
    SessionController state = new SessionController(() -> 100L);
    state.prepare(true,false,true); long owner=state.requestStart(); state.running(owner);
    state.browser(owner,1); assertFalse(state.firstAck(owner)); assertEquals(-1,state.snapshot().firstAckAt);
    assertTrue(state.firstVideo(owner)); assertFalse(state.firstVideo(owner));
    assertTrue(state.firstAck(owner)); assertFalse(state.firstAck(owner)); assertEquals(100,state.snapshot().firstAckAt);
    state.browser(owner,0); assertEquals(-1,state.snapshot().firstAckAt);
    assertEquals(100,state.snapshot().sessionFirstAckAt);
    state.browser(owner,1); assertEquals(-1,state.snapshot().firstAckAt);
    assertFalse(state.firstVideo(owner-1)); assertFalse(state.firstAck(owner-1)); assertEquals(-1,state.snapshot().firstAckAt);
    state.requestStop(); assertFalse(state.firstVideo(owner)); assertFalse(state.firstAck(owner)); state.stopped(owner);
    assertEquals(SessionController.State.IDLE,state.snapshot().state);
    assertEquals(100,state.lastCompleted().sessionFirstVideoAt);
    assertEquals(100,state.lastCompleted().sessionFirstAckAt);
    assertEquals(-1,state.snapshot().sessionFirstAckAt);
    state.prepare(true,false,true); long next=state.requestStart(); state.running(next);
    assertEquals(-1,state.snapshot().sessionFirstVideoAt);
    assertEquals(-1,state.snapshot().sessionFirstAckAt);
 }

 @Test public void heartbeatSuspensionClearsLiveButPreservesHistory() {
    SessionController state = new SessionController(() -> 100L);
    state.prepare(true,false,true); long owner=state.requestStart(); state.running(owner);
    state.browser(owner,1);
    assertTrue(state.firstVideo(owner)); assertTrue(state.firstAck(owner));
    state.browserVideoSuspended(owner-1,true);
    assertEquals(100,state.snapshot().firstAckAt);
    state.browserVideoSuspended(owner,true);
    assertEquals(-1,state.snapshot().firstVideoAt);
    assertEquals(-1,state.snapshot().firstAckAt);
    assertEquals(100,state.snapshot().sessionFirstAckAt);
    assertFalse(state.firstVideo(owner)); assertFalse(state.firstAck(owner));
    state.browserVideoSuspended(owner,false);
    assertTrue(state.firstVideo(owner)); assertTrue(state.firstAck(owner));
    assertTrue(state.noteBrowserResume(owner));
    assertFalse(state.noteBrowserResume(owner));
    assertFalse(state.noteBrowserResume(owner+1));
 }
}
