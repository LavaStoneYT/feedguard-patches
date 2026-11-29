/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Unit tests of the pure rules of the daily post quota: the admission of feed
 * elements, the visibility of items, the show rule of the end card, and its animation.
 */
public class DailyQuotaRulesTest {

    @Test
    public void pagesAreAdmittedUntilTheQuotaThPostIsLoaded() {
        // The first three posts of a page are admitted with a quota of 3.
        assertEquals(DailyQuotaRules.Admission.ADMIT,
                DailyQuotaRules.admitElement(3, false, 0, true, false));
        assertEquals(DailyQuotaRules.Admission.ADMIT,
                DailyQuotaRules.admitElement(3, false, 1, true, false));
        assertEquals(DailyQuotaRules.Admission.ADMIT,
                DailyQuotaRules.admitElement(3, false, 2, true, false));

        // The fourth post is dropped and the page is truncated at it.
        assertEquals(DailyQuotaRules.Admission.DROP_AND_TRUNCATE,
                DailyQuotaRules.admitElement(3, false, 3, true, false));
        assertEquals(DailyQuotaRules.Admission.DROP_AND_TRUNCATE,
                DailyQuotaRules.admitElement(3, false, 25, true, false));
    }

    @Test
    public void nonPostsAndFilteredItemsAreNeverCountedOrDropped() {
        // Shelves and other elements without a post id pass through.
        assertEquals(DailyQuotaRules.Admission.ADMIT,
                DailyQuotaRules.admitElement(3, false, 3, false, false));

        // Ads and posts hidden by the porn trigger filter pass and are not counted.
        assertEquals(DailyQuotaRules.Admission.ADMIT,
                DailyQuotaRules.admitElement(3, false, 3, false, false));
        assertEquals(DailyQuotaRules.Admission.ADMIT,
                DailyQuotaRules.admitElement(3, false, 0, false, true));
    }

    @Test
    public void alreadyLoadedPostsStillRender() {
        assertEquals(DailyQuotaRules.Admission.ADMIT_LOADED,
                DailyQuotaRules.admitElement(3, false, 3, true, true));
        assertEquals(DailyQuotaRules.Admission.ADMIT_LOADED,
                DailyQuotaRules.admitElement(3, false, 0, true, true));
    }

    @Test
    public void aUsedQuotaDropsEverythingSoTheEndCardShowsAlone() {
        assertEquals(DailyQuotaRules.Admission.DROP_ALL,
                DailyQuotaRules.admitElement(3, true, 3, true, false));
        assertEquals(DailyQuotaRules.Admission.DROP_ALL,
                DailyQuotaRules.admitElement(3, true, 3, true, true));
        assertEquals(DailyQuotaRules.Admission.DROP_ALL,
                DailyQuotaRules.admitElement(3, true, 0, true, false));
    }

    @Test
    public void aQuotaOfZeroIsOff() {
        assertEquals(DailyQuotaRules.Admission.ADMIT,
                DailyQuotaRules.admitElement(0, false, 100, true, false));
        assertEquals(DailyQuotaRules.Admission.ADMIT,
                DailyQuotaRules.admitElement(0, true, 100, true, false));
    }

    @Test
    public void anItemIsViewedWhenHalfOfItIsOnTheScreen() {
        // Fully on screen.
        assertTrue(DailyQuotaRules.isViewed(0, 100, 0, 800));
        // Exactly half on screen.
        assertTrue(DailyQuotaRules.isViewed(0, 100, 0, 50));
        assertTrue(DailyQuotaRules.isViewed(-50, 100, 0, 800));
        assertTrue(DailyQuotaRules.isViewed(750, 100, 0, 800));
        // Less than half on screen.
        assertFalse(DailyQuotaRules.isViewed(0, 100, 0, 49));
        assertFalse(DailyQuotaRules.isViewed(-51, 100, 0, 800));
        assertFalse(DailyQuotaRules.isViewed(751, 100, 0, 800));
        // Fully off screen.
        assertFalse(DailyQuotaRules.isViewed(-100, 100, 0, 800));
        assertFalse(DailyQuotaRules.isViewed(800, 100, 0, 800));
        // Degenerate.
        assertFalse(DailyQuotaRules.isViewed(0, 0, 0, 800));
        assertFalse(DailyQuotaRules.isViewed(0, 100, 0, 0));
    }

    @Test
    public void theEndCardOnlyShowsWhenTheLastAllowedPostIsViewed() {
        // Not when the count hits the quota.
        assertFalse(DailyQuotaRules.showEndCard(3, false, 3, "t3_last", false));
        // Not before the quota is loaded.
        assertFalse(DailyQuotaRules.showEndCard(3, false, 2, "t3_last", false));
        assertFalse(DailyQuotaRules.showEndCard(3, false, 2, "t3_last", true));
        // Not with a quota of 0.
        assertFalse(DailyQuotaRules.showEndCard(0, false, 3, "t3_last", true));
        // Not without a last allowed post.
        assertFalse(DailyQuotaRules.showEndCard(3, false, 3, null, true));

        // Only when the quota-th loaded post has been viewed.
        assertTrue(DailyQuotaRules.showEndCard(3, false, 3, "t3_last", true));

        // When the quota was already used at load, the card shows alone.
        assertTrue(DailyQuotaRules.showEndCard(3, true, 3, null, false));
        assertTrue(DailyQuotaRules.showEndCard(3, true, 3, "t3_last", false));
    }

    @Test
    public void theEndCardSitsRightBelowTheLastAllowedPost() {
        DailyQuotaRules.VisibleItem lastPost = new DailyQuotaRules.VisibleItem("t3_last", 2200, 800);

        assertEquals(3000, DailyQuotaRules.endCardPosition(false, lastPost));
        // Alone: at the viewport start.
        assertEquals(0, DailyQuotaRules.endCardPosition(true, null));
        assertEquals(0, DailyQuotaRules.endCardPosition(true, lastPost));
    }

    @Test
    public void theAnimationRunsOncePerDayOnlyWhenTheCardIsOnTheScreen() {
        // First appearance on screen: animate and consume the day flag.
        assertTrue(DailyQuotaRules.shouldAnimate(false, true));

        // The day flag is not consumed off screen.
        assertFalse(DailyQuotaRules.shouldAnimate(false, false));
        // Later appearances are static.
        assertFalse(DailyQuotaRules.shouldAnimate(true, true));
        assertFalse(DailyQuotaRules.shouldAnimate(true, false));
    }

    @Test
    public void theCardIsOnTheScreenWhenAnyPartIsVisible() {
        assertTrue(DailyQuotaRules.isCardOnScreen(100, 200, 0, 800));
        assertTrue(DailyQuotaRules.isCardOnScreen(700, 200, 0, 800));
        assertTrue(DailyQuotaRules.isCardOnScreen(799, 200, 0, 800));
        // Just below the viewport.
        assertFalse(DailyQuotaRules.isCardOnScreen(800, 200, 0, 800));
        // Scrolled above the viewport.
        assertFalse(DailyQuotaRules.isCardOnScreen(-200, 200, 0, 800));
    }
}
