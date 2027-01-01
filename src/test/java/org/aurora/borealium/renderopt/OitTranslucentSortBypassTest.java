package org.aurora.borealium.renderopt;

import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class OitTranslucentSortBypassTest {

    @Test
    void suppressionPredicateRequiresEnabledOitAndNoIris() {
        assertTrue(OitTranslucentSortBypass.evaluateSuppression(true, true, false));

        assertFalse(OitTranslucentSortBypass.evaluateSuppression(false, true, false));
        assertFalse(OitTranslucentSortBypass.evaluateSuppression(true, false, false));
        assertFalse(OitTranslucentSortBypass.evaluateSuppression(true, true, true));
        assertFalse(OitTranslucentSortBypass.evaluateSuppression(false, false, false));
        assertFalse(OitTranslucentSortBypass.evaluateSuppression(false, true, true));
        assertFalse(OitTranslucentSortBypass.evaluateSuppression(true, false, true));
        assertFalse(OitTranslucentSortBypass.evaluateSuppression(false, false, true));
    }

    @Test
    void liveToggleTransitionsTriggerBatchInvalidationAndGfniCatchup() {
        OitTranslucentSortBypass bypass = new OitTranslucentSortBypass();

        // Initially active sorting (OIT OFF)
        assertEquals(OitTranslucentSortBypass.TransitionAction.NONE, bypass.observeState(false));
        bypass.recordActiveSortPosition(10.0, 70.0, -20.0);
        assertFalse(bypass.isPendingCatchup());

        // Turn OIT ON -> ENTER_SUPPRESSED
        assertEquals(OitTranslucentSortBypass.TransitionAction.ENTER_SUPPRESSED, bypass.observeState(true));
        assertTrue(bypass.lastSuppressed());
        assertFalse(bypass.isPendingCatchup());

        // Steady OIT ON frames -> NONE
        assertEquals(OitTranslucentSortBypass.TransitionAction.NONE, bypass.observeState(true));
        bypass.recordSuppressedMovementStart(new Vector3d(99.0, 99.0, 99.0)); // must not clobber active pos

        // Turn OIT OFF -> EXIT_SUPPRESSED + pending catch-up from (10, 70, -20)
        assertEquals(OitTranslucentSortBypass.TransitionAction.EXIT_SUPPRESSED, bypass.observeState(false));
        assertFalse(bypass.lastSuppressed());
        assertTrue(bypass.isPendingCatchup());

        Vector3d catchupStart = bypass.consumeCatchupStartPosition();
        assertNotNull(catchupStart);
        assertEquals(10.0, catchupStart.x);
        assertEquals(70.0, catchupStart.y);
        assertEquals(-20.0, catchupStart.z);
        assertFalse(bypass.isPendingCatchup());
        assertNull(bypass.consumeCatchupStartPosition());
    }

    @Test
    void worldLoadedWithOitOnCapturesFirstSuppressedMovementOrigin() {
        OitTranslucentSortBypass bypass = new OitTranslucentSortBypass();
        assertEquals(OitTranslucentSortBypass.TransitionAction.ENTER_SUPPRESSED, bypass.observeState(true));

        bypass.recordSuppressedMovementStart(new Vector3d(1.0, 64.0, 2.0));
        bypass.recordSuppressedMovementStart(new Vector3d(50.0, 64.0, 80.0));

        assertEquals(OitTranslucentSortBypass.TransitionAction.EXIT_SUPPRESSED, bypass.observeState(false));
        Vector3d start = bypass.consumeCatchupStartPosition();
        assertNotNull(start);
        assertEquals(1.0, start.x);
        assertEquals(64.0, start.y);
        assertEquals(2.0, start.z);

        bypass.reset();
        assertFalse(bypass.lastSuppressed());
        assertFalse(bypass.isPendingCatchup());
        assertNull(bypass.consumeCatchupStartPosition());
    }
}
