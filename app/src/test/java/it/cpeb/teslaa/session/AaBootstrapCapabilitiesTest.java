package it.cpeb.teslaa.session;
import org.junit.Test;
import java.util.Collections;
import static org.junit.Assert.*;
import static it.cpeb.teslaa.session.AaBootstrapCapabilities.*;

public class AaBootstrapCapabilitiesTest {
    private static final String LEGACY = "com.google.android.apps.auto.wireless.setup.service.impl.WirelessStartupActivity";
    private Snapshot snapshot(State state) {
        return new Snapshot("18.1", 181664444L, Collections.singletonList(
                new Entry("legacy_activity", LEGACY, state, null)), true);
    }
    @Test public void inaccessibleLegacyFallsBackToLocal() {
        for (State state : State.values())
            assertEquals(state != State.CANDIDATE, useLocalServer(false, snapshot(state), LEGACY));
    }
    @Test public void preferLocalAlwaysWins() {
        assertTrue(useLocalServer(true, snapshot(State.CANDIDATE), LEGACY));
    }
    @Test public void unknownOrRenamedActivityFallsBack() {
        assertTrue(useLocalServer(false, new Snapshot("unknown", -1, Collections.emptyList(), false), LEGACY));
        assertTrue(useLocalServer(false, snapshot(State.CANDIDATE), "different.Activity"));
    }
}
