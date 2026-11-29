/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches;

/**
 * The pure rules of the daily post quota: which feed elements a page may admit, when a
 * post counts as viewed, when the end card is shown, and when it animates. The rules
 * are functions of the counters and the viewport, so they are unit tested. The Android
 * glue is in {@link DailyQuotaPatch}.
 * <p>
 * A post counts as viewed when it is really visible on the screen, at least half of it,
 * never when it is bound, prefetched or paginated. The feed loads and renders no more
 * posts than the quota allows. The end card appears as the last item of the feed only
 * when the user truly reached the end: when the last allowed post has been viewed, and
 * not earlier: not when the count hits the quota, not on bind, prefetch or pagination,
 * not at the top of the feed, and never in place of a post.
 */
public final class DailyQuotaRules {
    /**
     * The decision for one element of an incoming feed page.
     */
    public enum Admission {
        /**
         * The element passes through the filter: it is shown.
         */
        ADMIT,
        /**
         * The element passes through, because it was already loaded today: already
         * loaded posts still render.
         */
        ADMIT_LOADED,
        /**
         * The element is dropped and the page is truncated at it: no further elements
         * of the page are shown, and no pagination happens.
         */
        DROP_AND_TRUNCATE,
        /**
         * The element is dropped, because the quota is already used and the end card
         * shows alone. The rest of the page is dropped as well.
         */
        DROP_ALL
    }

    /**
     * The visible state of one item of the feed list.
     */
    public static final class VisibleItem {
        /**
         * The item key, the link id of the element.
         */
        public final String linkId;

        /**
         * The offset of the item on the main axis, relative to the viewport start.
         */
        public final int offset;

        /**
         * The size of the item on the main axis.
         */
        public final int size;

        public VisibleItem(String linkId, int offset, int size) {
            this.linkId = linkId;
            this.offset = offset;
            this.size = size;
        }
    }

    private DailyQuotaRules() {
    }

    /**
     * Decides whether an element of an incoming feed page is admitted.
     * <p>
     * Non-post elements (shelves and other items without a link id) always pass. Posts
     * hidden by filters, ads and pending items are never counted and always pass. A
     * post that was loaded today still renders. A fresh countable post is admitted
     * while the loaded count of the day is under the quota. When the quota is used, the
     * page is truncated: no new posts and no pagination, so refresh cannot bypass the
     * quota.
     *
     * @param quota          The quota of the feed surface, 0 is off.
     * @param quotaUsed      If the quota of the day is already used, so the end card
     *                       shows alone.
     * @param loadedToday    How many countable posts of the surface were loaded today,
     *                       before this element.
     * @param isCountable    If the element is a post that is not an ad and not hidden
     *                       or pending in the porn trigger filter.
     * @param alreadyLoaded  If the post id of the element was already loaded today.
     * @return The admission decision for the element.
     */
    public static Admission admitElement(
            int quota, boolean quotaUsed, int loadedToday, boolean isCountable, boolean alreadyLoaded) {
        if (quota <= 0) {
            return Admission.ADMIT;
        }

        if (!isCountable) {
            // Shelves, comments and posts hidden by filters pass and are not counted.
            return Admission.ADMIT;
        }

        if (quotaUsed) {
            // The quota of the day is already used when the feed loads: the end card
            // shows alone.
            return Admission.DROP_ALL;
        }

        if (alreadyLoaded) {
            return Admission.ADMIT_LOADED;
        }

        if (loadedToday < quota) {
            return Admission.ADMIT;
        }

        // The quota-th post is loaded: no further posts, and no pagination.
        return Admission.DROP_AND_TRUNCATE;
    }

    /**
     * Computes if an item of the feed list is viewed: at least half of it is inside the
     * viewport. Items are only ever counted this way, never on bind or prefetch.
     *
     * @param offset          The offset of the item on the main axis, relative to the
     *                        viewport start.
     * @param size            The size of the item on the main axis.
     * @param viewportStart   The start offset of the viewport.
     * @param viewportEnd     The end offset of the viewport.
     * @return If at least half of the item is on the screen.
     */
    public static boolean isViewed(int offset, int size, int viewportStart, int viewportEnd) {
        if (size <= 0 || viewportEnd <= viewportStart) {
            return false;
        }

        int overlapStart = Math.max(offset, viewportStart);
        int overlapEnd = Math.min(offset + size, viewportEnd);
        int overlap = overlapEnd - overlapStart;
        return overlap * 2 >= size;
    }

    /**
     * The show rule of the end card. The card appears as the last list item only when
     * the user truly reached the end: the last post the quota allows, the quota-th
     * loaded post, has been viewed with at least half of it on the screen. Never
     * earlier: not when the count hits the quota, not on bind, prefetch or pagination,
     * not at the top of the feed, not as an overlay and never in place of a post.
     *
     * @param quota               The quota of the feed surface, 0 is off.
     * @param quotaUsed          If the quota of the day was already used when the feed
     *                           loaded, so the end card shows alone.
     * @param loadedToday        How many countable posts of the surface were loaded
     *                           today.
     * @param lastAllowedPostId   The post id of the last allowed post, the quota-th
     *                           loaded post, or null when none was loaded.
     * @param lastAllowedViewed  If the last allowed post has been viewed, with at least
     *                           half of it on the screen.
     * @return If the end card shows as the last list item.
     */
    public static boolean showEndCard(
            int quota, boolean quotaUsed, int loadedToday,
            String lastAllowedPostId, boolean lastAllowedViewed) {
        if (quota <= 0) {
            return false;
        }

        if (quotaUsed) {
            // The feed loaded with an already used quota: the end card alone.
            return true;
        }

        if (loadedToday < quota) {
            // Nothing was truncated yet, so the end is not reached.
            return false;
        }

        if (lastAllowedPostId == null) {
            return false;
        }

        // Only the viewed last allowed post shows the end card, never the count alone,
        // never a bind, a prefetch or a pagination.
        return lastAllowedViewed;
    }

    /**
     * The position of the end card on the main axis of the feed, in viewport
     * coordinates: right below the last allowed post, or at the viewport start when
     * the end card shows alone.
     *
     * @param quotaUsed          If the end card shows alone.
     * @param lastAllowedPost    The last item of the last allowed post, or null.
     * @return The main axis position where the end card begins.
     */
    public static int endCardPosition(boolean quotaUsed, VisibleItem lastAllowedPost) {
        if (quotaUsed || lastAllowedPost == null) {
            return 0;
        }
        return lastAllowedPost.offset + lastAllowedPost.size;
    }

    /**
     * The animation rule of the end card. The animation runs once per day, and only
     * when the card first appears on the screen: the day flag is set then, not when the
     * card is bound or attached off screen. Later appearances on the same day are
     * static.
     *
     * @param animatedToday If the animation already ran today.
     * @param cardOnScreen  If the card is at least partly visible on the screen now.
     * @return If the animation should run now.
     */
    public static boolean shouldAnimate(boolean animatedToday, boolean cardOnScreen) {
        return !animatedToday && cardOnScreen;
    }

    /**
     * Computes if the end card is at least partly on the screen, from its position and
     * height in viewport coordinates.
     *
     * @param position      The main axis position of the card.
     * @param height        The height of the card.
     * @param viewportStart The start offset of the viewport.
     * @param viewportEnd   The end offset of the viewport.
     * @return If any part of the card is on the screen.
     */
    public static boolean isCardOnScreen(int position, int height, int viewportStart, int viewportEnd) {
        return position < viewportEnd && position + height > viewportStart;
    }
}
