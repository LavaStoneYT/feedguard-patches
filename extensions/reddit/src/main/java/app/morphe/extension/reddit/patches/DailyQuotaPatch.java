/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.reddit.domain.model.Link;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import app.morphe.extension.reddit.settings.Settings;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.StringRef;
import app.morphe.extension.shared.theme.ThemeUtils;
import app.morphe.extension.shared.ui.Dim;

/**
 * Limits how many posts are shown per day. The home feed counter is shared by the
 * home, popular, latest and other main feed tabs. The search feed has a counter of
 * its own. Subreddit and profile feeds are not limited.
 * <p>
 * A post is counted only when it is really visible on the screen, with at least half
 * of it inside the viewport, never when it is bound, prefetched or paginated. The
 * feed loads and renders no more posts than the quota allows, and no pagination
 * happens beyond the quota-th loaded post, so pull to refresh and auto refresh
 * cannot bypass the quota. The counted ids and the local date are persisted, and
 * the counters reset after local midnight without timers.
 * <p>
 * The end card appears as the last list item of the feed only when the user truly
 * reaches the end: when the last post the quota allows has been viewed with at
 * least half of it on the screen. It never appears earlier: not when the count hits
 * the quota, not on bind, prefetch or pagination, not at the top of the feed, and
 * never in place of a post. When the quota was already used when a feed loads, the
 * end card shows alone. The animation runs once per day, and only when the card
 * first appears on the screen.
 * <p>
 * The pure rules are in {@link DailyQuotaRules}, which is unit tested. The show and
 * hide rule is {@link DailyQuotaRules#showEndCard}.
 */
@SuppressWarnings({"unused", "deprecation"})
public final class DailyQuotaPatch {
    /**
     * Added to Reddit's feed element base class during patching. The class already
     * has this method.
     */
    public interface FeedElement {
        String getLinkId();
    }

    /**
     * Added to the feed list item class during patching: the key and the index of the
     * item, and its offset and size on the main axis, relative to the viewport.
     */
    public interface ListItem {
        Object patch_getKey();

        int patch_getIndex();

        int patch_getOffset();

        int patch_getSize();
    }

    /**
     * Feed types that share the home feed counter.
     */
    private static final Set<String> HOME_FEED_TYPES = Set.of(
            "HOME", "FOLLOWING", "POPULAR", "LATEST", "ALL", "NEWS", "INTERESTS",
            "TOPIC", "GAMES", "CLUB", "ARENA", "CATEGORY", "COMMUNITIES", "CUSTOM",
            "DYNAMIC", "POST_PERSPECTIVES", "FBP", "MATURE"
    );

    /**
     * Feed types with their own counter. Search posts and search comments both count.
     */
    private static final Set<String> SEARCH_FEED_TYPES = Set.of("SEARCH");

    private static final String POST_ID_PREFIX = "t3_";
    private static final String COMMENT_ID_PREFIX = "t1_";
    private static final String PREFERENCES_NAME = "morphe_daily_quota";

    private static final Object LOCK = new Object();
    private static String storedDate = "";
    private static String animatedDate = "";
    private static final LinkedHashSet<String> homeLoadedIds = new LinkedHashSet<>();
    private static final LinkedHashSet<String> searchLoadedIds = new LinkedHashSet<>();
    private static final LinkedHashSet<String> homeViewedIds = new LinkedHashSet<>();
    private static final LinkedHashSet<String> searchViewedIds = new LinkedHashSet<>();
    private static boolean loaded;

    /**
     * The ordered link ids of the admitted elements of the current feed session of a
     * surface: the elements of the feed list, in the order they were admitted, with
     * null for items that are not posts. The visible list items map to these by index.
     */
    private static final List<String> homeElementOrder = new ArrayList<>();
    private static final List<String> searchElementOrder = new ArrayList<>();

    /**
     * The feed list states registered by the feed screens, telling if they are the
     * search surface. Only the layout passes of registered states are counted.
     */
    private static final Map<Object, Boolean> feedStates = new WeakHashMap<>();

    /**
     * The pending layout info of the list that is being measured, captured by the
     * constructor hook of the layout info class and read by the layout pass hook of
     * the state, which is called with the same instance.
     */
    private static Object pendingLayoutOwner;
    private static List<?> pendingLayoutItems;
    private static int pendingViewportStart;
    private static int pendingViewportEnd;

    /**
     * The activity that is shown, for the end card view.
     */
    @Nullable
    private static WeakReference<Activity> activityRef;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /**
     * The end card of the surface that shows it.
     */
    @Nullable
    private static EndCard endCard;

    /**
     * The cached host view of the end card, found in the view tree.
     */
    @Nullable
    private static ViewGroup endCardHost;

    private DailyQuotaPatch() {
    }

    /**
     * @return If this patch was included during patching.
     */
    @SuppressWarnings("SameReturnValue")
    public static boolean isPatchIncluded() {
        return false; // Modified during patching.
    }

    /**
     * Injection point. Called when the main activity is created.
     */
    public static void onMainActivityCreate(Activity activity) {
        try {
            activityRef = new WeakReference<>(activity);
        } catch (Exception ex) {
            Logger.printException(() -> "onMainActivityCreate failure", ex);
        }
    }

    /**
     * Injection point. Called when Reddit creates a post model. Registers the post for
     * the ad filter of the quota, so promoted posts and blank ads are never counted.
     */
    public static void setLink(Link link) {
        try {
            if (!isPatchIncluded()) return;

            String id = link.getKindWithId();
            if (id != null && !id.isEmpty() && (link.getPromoted() || link.isBlankAd())) {
                AdRegistry.add(id);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "setLink failure", ex);
        }
    }

    /**
     * Injection point. The auto refresh of the home feed reloads the feed and scrolls
     * it to the top. At the quota it cannot show new posts, so it is skipped.
     */
    public static boolean skipAutoRefresh() {
        try {
            return isPatchIncluded() && homeQuotaReached();
        } catch (Exception ex) {
            Logger.printException(() -> "skipAutoRefresh failure", ex);
            return false;
        }
    }

    /**
     * Injection point. Called when a feed screen composes its feed list, with the list
     * state and the feed type. Registers the state of home family feeds and search
     * feeds, so later layout passes of these states are counted.
     */
    public static void onFeedRegistered(Object state, Object feedType) {
        try {
            if (!isPatchIncluded() || state == null || feedType == null) {
                return;
            }

            String name = ((Enum<?>) feedType).name();
            if (HOME_FEED_TYPES.contains(name) || SEARCH_FEED_TYPES.contains(name)) {
                synchronized (LOCK) {
                    feedStates.put(state, SEARCH_FEED_TYPES.contains(name));
                }
            }
        } catch (Exception ex) {
            Logger.printException(() -> "onFeedRegistered failure", ex);
        }
    }

    /**
     * Injection point. Called at the end of the constructor of the layout info class of
     * the feed list, with the constructed instance, so the layout pass hook can check
     * that the layout info belongs to the state that was updated.
     *
     * @param owner The constructed layout info.
     */
    public static void onLayoutInfoOwner(Object owner) {
        try {
            synchronized (LOCK) {
                pendingLayoutOwner = owner;
            }
        } catch (Exception ex) {
            Logger.printException(() -> "onLayoutInfoOwner failure", ex);
        }
    }

    /**
     * Injection point. Called at the end of the constructor of the layout info class of
     * the feed list, with the visible items, the viewport start and the viewport end.
     *
     * @param items         The visible items of the list.
     * @param viewportStart The start offset of the viewport.
     * @param viewportEnd   The end offset of the viewport.
     */
    public static void onLayoutInfo(List<?> items, int viewportStart, int viewportEnd) {
        try {
            synchronized (LOCK) {
                pendingLayoutItems = items;
                pendingViewportStart = viewportStart;
                pendingViewportEnd = viewportEnd;
            }
        } catch (Exception ex) {
            Logger.printException(() -> "onLayoutInfo failure", ex);
        }
    }

    /**
     * Injection point. The update of the scroll position of a feed list state, which
     * runs on every layout pass of the list. Counts the posts that are really visible
     * and updates the end card. Runs on the UI thread during measure, so it only keeps
     * in-memory state and posts the view work to the next frame.
     *
     * @param state      The list state, only counted when registered as a feed.
     * @param layoutInfo The layout info that was just constructed for this state.
     */
    public static void onLayoutPass(Object state, Object layoutInfo) {
        try {
            if (!isPatchIncluded()) {
                return;
            }

            List<?> items;
            int viewportStart;
            int viewportEnd;
            synchronized (LOCK) {
                if (pendingLayoutOwner != layoutInfo || pendingLayoutItems == null) {
                    // The layout info of another list, or none was captured.
                    return;
                }
                items = pendingLayoutItems;
                viewportStart = pendingViewportStart;
                viewportEnd = pendingViewportEnd;
            }

            boolean search;
            synchronized (LOCK) {
                Boolean knownSearch = feedStates.get(state);
                if (knownSearch == null) {
                    // Not a registered feed list, such as the comments of a post.
                    return;
                }
                search = knownSearch;
            }

            // Only count while the feed is on screen, never while it is composed in
            // the background of the navigation stack.
            if (FeedHookPatch.findOnScreenFeed() == null) {
                return;
            }

            handleLayoutPass(search, items, viewportStart, viewportEnd);
        } catch (Exception ex) {
            Logger.printException(() -> "onLayoutPass failure", ex);
        }
    }

    /**
     * Injection point. Filters the elements of a feed page by the quota of the feed.
     * Admits no more countable posts than the quota allows: the page is truncated at
     * the post beyond the quota and no pagination happens, so refresh cannot bypass
     * the quota. Elements that were already loaded today still render. Records the
     * order of the admitted elements for the visibility counting.
     *
     * @param feedType The feed type of the page.
     * @param elements The elements of the page.
     * @return The elements to show, without the posts beyond the quota.
     */
    public static List<?> filterFeedElements(@Nullable Enum<?> feedType, List<?> elements) {
        try {
            boolean home = false;
            boolean search = false;
            if (feedType != null) {
                String name = feedType.name();
                home = HOME_FEED_TYPES.contains(name);
                search = SEARCH_FEED_TYPES.contains(name);
            }
            if (!home && !search) {
                return elements;
            }

            int quota = home ? Settings.DAILY_POST_QUOTA.get() : Settings.DAILY_SEARCH_QUOTA.get();
            if (quota <= 0) {
                return elements;
            }

            resetIfNewDay();

            Set<String> loadedIds = home ? homeLoadedIds() : searchLoadedIds();
            List<String> elementOrder = home ? homeElementOrder : searchElementOrder;
            Set<String> viewedIds = home ? homeViewedIds : searchViewedIds;
            boolean quotaUsed = viewedIds.size() >= quota;

            // A page that repeats a post of the current feed session starts a fresh
            // session, such as after a pull to refresh.
            if (sessionRestarted(elementOrder, elements)) {
                elementOrder.clear();
            }

            List<Object> filtered = new ArrayList<>(elements.size());
            int loadedToday = loadedIds.size();
            boolean truncated = false;
            boolean changedLoadedIds = false;

            for (Object element : elements) {
                String linkId = linkIdOf(element);
                String id = linkId == null ? null : fullId(linkId);

                boolean countable = id != null && isCountable(id);
                if (home && id != null && !id.startsWith(POST_ID_PREFIX)) {
                    // The home feed counts posts only.
                    countable = false;
                }

                DailyQuotaRules.Admission admission = DailyQuotaRules.admitElement(
                        quota, quotaUsed, loadedToday, countable, id != null && loadedIds.contains(id));

                if (admission == DailyQuotaRules.Admission.ADMIT) {
                    if (countable) {
                        loadedIds.add(id);
                        loadedToday++;
                        changedLoadedIds = true;
                    }
                    filtered.add(element);
                    elementOrder.add(id);
                } else if (admission == DailyQuotaRules.Admission.ADMIT_LOADED) {
                    filtered.add(element);
                    elementOrder.add(id);
                } else {
                    // DROP_AND_TRUNCATE and DROP_ALL: no further element of the page.
                    truncated = true;
                    break;
                }
            }

            if (changedLoadedIds) {
                persist();
            }

            return truncated ? filtered : elements;
        } catch (Exception ex) {
            Logger.printException(() -> "filterFeedElements failure", ex);
            return elements;
        }
    }

    /**
     * @return If an element is countable. Ads, and items hidden by the porn trigger
     * filter, are not countable.
     */
    private static boolean isCountable(String id) {
        if (AdRegistry.isAd(id)) {
            return false;
        }

        // A hidden or not yet scanned item of the porn trigger filter is never counted,
        // also after the user chose to view it anyway.
        if (PornTriggerFilterPatch.isPatchIncluded() && PornTriggerFilterPatch.isHiddenForCounting(id)) {
            return false;
        }

        return true;
    }

    // region Counting

    /**
     * Handles a layout pass of a registered feed: counts the posts that are really
     * visible with at least half of them on the screen, and shows, hides, positions
     * and animates the end card.
     *
     * @param search        If the layout pass belongs to the search feed.
     * @param items         The visible items of the list.
     * @param viewportStart The start offset of the viewport.
     * @param viewportEnd   The end offset of the viewport.
     */
    private static void handleLayoutPass(boolean search, List<?> items, int viewportStart, int viewportEnd) {
        List<String> elementOrder = search ? searchElementOrder : homeElementOrder;
        Set<String> viewedIds = search ? searchViewedIds : homeViewedIds;
        Set<String> loadedIds = search ? searchLoadedIds : homeLoadedIds;
        int quota = search ? Settings.DAILY_SEARCH_QUOTA.get() : Settings.DAILY_POST_QUOTA.get();
        if (quota <= 0 || elementOrder.isEmpty() || items.isEmpty()) {
            updateEndCard(false, search, true, null, viewportStart, viewportEnd);
            return;
        }

        // The offset of the list items over the element order: a header item before
        // the first element shifts the indices. The best consistent offset wins.
        int offset = itemIndexOffset(items, elementOrder);
        int lastPostIndex = lastPostIndex(elementOrder);

        boolean changedViewedIds = false;
        DailyQuotaRules.VisibleItem lastAllowedVisible = null;
        String lastAllowedId = null;

        for (Object item : items) {
            if (!(item instanceof ListItem listItem)) {
                continue;
            }

            int elementIndex = listItem.patch_getIndex() - offset;
            if (elementIndex < 0 || elementIndex >= elementOrder.size()) {
                continue;
            }

            String id = elementOrder.get(elementIndex);
            if (id == null || !isCountable(id)) {
                // Shelves, ads and hidden posts are never counted.
                continue;
            }

            int itemOffset = listItem.patch_getOffset();
            int itemSize = listItem.patch_getSize();

            if (DailyQuotaRules.isViewed(itemOffset, itemSize, viewportStart, viewportEnd)) {
                // The post is really visible with at least half of it on the screen.
                if (viewedIds.add(id)) {
                    changedViewedIds = true;
                }
            }

            if (elementIndex == lastPostIndex) {
                // The last allowed post: the end card appears right below it.
                lastAllowedId = id;
                lastAllowedVisible = new DailyQuotaRules.VisibleItem(id, itemOffset, itemSize);
            }
        }

        if (changedViewedIds) {
            persist();
        }

        boolean quotaUsed = viewedIds.size() >= quota;
        boolean lastAllowedViewed = lastAllowedVisible != null && DailyQuotaRules.isViewed(
                lastAllowedVisible.offset, lastAllowedVisible.size, viewportStart, viewportEnd);
        boolean show = DailyQuotaRules.showEndCard(
                quota, quotaUsed, loadedIds.size(), lastAllowedId, lastAllowedViewed);

        updateEndCard(show, search, elementOrder.isEmpty(), lastAllowedVisible,
                viewportStart, viewportEnd);
    }

    /**
     * @return The element index offset of the list items: how many list items are in
     * front of the first element of the element order, such as a header. Chosen so
     * that the item keys match the link ids of the elements, and 0 when the keys
     * cannot be matched.
     */
    private static int itemIndexOffset(List<?> items, List<String> elementOrder) {
        int bestOffset = 0;
        int bestMatches = -1;

        for (int offset = 0; offset <= 2; offset++) {
            int matches = 0;
            for (Object item : items) {
                if (!(item instanceof ListItem listItem)) {
                    continue;
                }
                int elementIndex = listItem.patch_getIndex() - offset;
                if (elementIndex < 0 || elementIndex >= elementOrder.size()) {
                    continue;
                }
                String id = elementOrder.get(elementIndex);
                if (id != null && keyContains(listItem.patch_getKey(), id)) {
                    matches++;
                }
            }
            if (matches > bestMatches) {
                bestMatches = matches;
                bestOffset = offset;
            }
        }

        return bestOffset;
    }

    /**
     * @param key    The key of a list item.
     * @param linkId The link id of the element at the same position.
     * @return If the key of the item contains the link id, which confirms the mapping
     * of items to elements.
     */
    private static boolean keyContains(Object key, String linkId) {
        if (key == null) {
            return false;
        }
        String text = key.toString();
        return text.contains(linkId) || linkId.contains(text);
    }

    /**
     * @return The index of the last countable post of the element order, or -1.
     */
    private static int lastPostIndex(List<String> elementOrder) {
        for (int i = elementOrder.size() - 1; i >= 0; i--) {
            String id = elementOrder.get(i);
            if (id != null && isCountable(id)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * @return If a page starts a fresh feed session, which resets the element order:
     * a page that repeats a post of the current session, such as the first page after
     * a pull to refresh.
     */
    private static boolean sessionRestarted(List<String> elementOrder, List<?> elements) {
        if (elementOrder.isEmpty()) {
            return false;
        }
        for (Object element : elements) {
            String linkId = linkIdOf(element);
            String id = linkId == null ? null : fullId(linkId);
            if (id != null && elementOrder.contains(id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return The home ids, reset if the stored date is not today.
     */
    private static Set<String> homeLoadedIds() {
        synchronized (LOCK) {
            resetIfNewDay();
            return homeLoadedIds;
        }
    }

    /**
     * @return The search ids, reset if the stored date is not today.
     */
    private static Set<String> searchLoadedIds() {
        synchronized (LOCK) {
            resetIfNewDay();
            return searchLoadedIds;
        }
    }

    private static boolean homeQuotaReached() {
        int quota = Settings.DAILY_POST_QUOTA.get();
        if (quota <= 0) return false;
        return homeViewedIds.size() >= quota;
    }

    /**
     * Compares the stored date with today's local date, and resets the counters if the
     * day changed. There are no timers, the comparison runs on every read.
     */
    private static void resetIfNewDay() {
        load();
        String today = today();
        if (!today.equals(storedDate)) {
            storedDate = today;
            animatedDate = "";
            homeLoadedIds.clear();
            searchLoadedIds.clear();
            homeViewedIds.clear();
            searchViewedIds.clear();
            homeElementOrder.clear();
            searchElementOrder.clear();
            removeEndCard();
            persist();
        }
    }

    private static String today() {
        return LocalDate.now().toString();
    }

    private static void load() {
        synchronized (LOCK) {
            if (loaded) return;
            loaded = true;

            try {
                Context context = app.morphe.extension.shared.Utils.getContext();
                if (context == null) return;

                JSONObject json = new JSONObject(context
                        .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
                        .getString("count", "{}"));
                storedDate = json.optString("date", "");
                animatedDate = json.optString("animated", "");

                for (String id : toStringList(json.optJSONArray("home"))) {
                    homeLoadedIds.add(id);
                }
                for (String id : toStringList(json.optJSONArray("search"))) {
                    searchLoadedIds.add(id);
                }
                for (String id : toStringList(json.optJSONArray("homeViewed"))) {
                    homeViewedIds.add(id);
                }
                for (String id : toStringList(json.optJSONArray("searchViewed"))) {
                    searchViewedIds.add(id);
                }

                if (!json.has("homeViewed") && !json.has("searchViewed")) {
                    // The old format counted the ids when they were bound, so they were
                    // shown: they count as viewed as well, which keeps the quota reached
                    // for the rest of the day.
                    homeViewedIds.addAll(homeLoadedIds);
                    searchViewedIds.addAll(searchLoadedIds);
                }
            } catch (Exception ex) {
                Logger.printException(() -> "DailyQuota load failure", ex);
            }
        }
    }

    private static void persist() {
        try {
            Context context = app.morphe.extension.shared.Utils.getContext();
            if (context == null) return;

            JSONObject json = new JSONObject();
            json.put("date", storedDate);
            json.put("animated", animatedDate);
            json.put("home", new JSONArray(homeLoadedIds));
            json.put("search", new JSONArray(searchLoadedIds));
            json.put("homeViewed", new JSONArray(homeViewedIds));
            json.put("searchViewed", new JSONArray(searchViewedIds));

            app.morphe.extension.shared.Utils.runOnBackgroundThread(() ->
                    context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
                            .edit().putString("count", json.toString()).apply());
        } catch (Exception ex) {
            Logger.printException(() -> "DailyQuota persist failure", ex);
        }
    }

    private static List<String> toStringList(@Nullable JSONArray array) {
        List<String> list = new ArrayList<>();
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                String id = array.optString(i, null);
                if (id != null) {
                    list.add(id);
                }
            }
        }
        return list;
    }

    /**
     * @return The link id of a feed element, or null.
     */
    @Nullable
    private static String linkIdOf(Object element) {
        return element instanceof FeedElement feedElement ? feedElement.getLinkId() : null;
    }

    private static String fullId(String linkId) {
        if (linkId.startsWith(POST_ID_PREFIX) || linkId.startsWith(COMMENT_ID_PREFIX)) {
            return linkId;
        }
        // Element link ids of posts are the plain id.
        return POST_ID_PREFIX + linkId;
    }

    // endregion

    // region End card

    /**
     * Shows, hides, positions and animates the end card after a layout pass of a feed.
     * The card is a real view in the view tree only while it shows, and it sits right
     * below the last allowed post as the last list item, moving with the feed as the
     * user scrolls. Never earlier than the last allowed post being viewed, never at the
     * top, and never over a post.
     *
     * @param show            If the card should show now.
     * @param search          If the feed is the search feed.
     * @param alone           If the feed shows nothing, so the end card shows alone.
     * @param lastAllowedPost The visible last allowed post, or null when it is not
     *                        visible, which keeps the position of the last pass.
     * @param viewportStart   The start offset of the viewport.
     * @param viewportEnd     The end offset of the viewport.
     */
    private static void updateEndCard(boolean show, boolean search, boolean alone,
                                      @Nullable DailyQuotaRules.VisibleItem lastAllowedPost,
                                      int viewportStart, int viewportEnd) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> updateEndCard(show, search, alone, lastAllowedPost, viewportStart, viewportEnd));
            return;
        }

        try {
            if (!show) {
                removeEndCard();
                return;
            }

            Activity activity = activityRef == null ? null : activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                return;
            }

            if (endCard != null && (endCard.removed() || endCard.surfaceIsNot(search))) {
                removeEndCard();
            }

            ViewGroup parent = cachedFeedComposeView(activity);
            if (parent == null) {
                return;
            }

            if (endCard == null) {
                endCard = new EndCard(activity, search);
                parent.addView(endCard.view());
            }

            // The card sits right below the last allowed post, or at the viewport start
            // when it shows alone. When the last allowed post is not visible, the
            // position of the last layout pass holds, because the user is at the end of
            // the feed, where no scrolling past it is possible.
            if (alone || lastAllowedPost != null) {
                int position = DailyQuotaRules.endCardPosition(alone, lastAllowedPost);
                endCard.update(position, viewportStart, viewportEnd);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "updateEndCard failure", ex);
        }
    }

    private static void removeEndCard() {
        if (endCard != null) {
            endCard.remove();
            endCard = null;
        }
    }

    /**
     * @return The cached ComposeView that hosts the on screen feed, which the end card
     * is placed in, or null if none is found. The feed screen fills its host view, so
     * the largest visible ComposeView of the activity is the feed host.
     */
    @Nullable
    private static ViewGroup cachedFeedComposeView(Activity activity) {
        if (endCardHost != null && endCardHost.isAttachedToWindow() && endCardHost.getWidth() > 0) {
            return endCardHost;
        }

        endCardHost = findFeedComposeView(activity);
        return endCardHost;
    }

    @Nullable
    private static ViewGroup findFeedComposeView(Activity activity) {
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content == null) {
            return null;
        }

        ViewGroup best = null;
        int bestArea = 0;

        for (int i = 0; i < content.getChildCount(); i++) {
            View child = content.getChildAt(i);
            if (child == null || child.getWidth() <= 0 || child.getHeight() <= 0) {
                continue;
            }
            if (child instanceof ViewGroup group) {
                ViewGroup found = findComposeView(group, child.getWidth() * child.getHeight());
                if (found != null && found.getWidth() * found.getHeight() > bestArea) {
                    bestArea = found.getWidth() * found.getHeight();
                    best = found;
                }
            }
        }

        return best;
    }

    @Nullable
    private static ViewGroup findComposeView(ViewGroup group, int limitArea) {
        if (group.getClass().getName().equals("androidx.compose.ui.platform.ComposeView")) {
            return group;
        }
        if (group.getWidth() * group.getHeight() < limitArea / 2) {
            return null;
        }
        ViewGroup best = null;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof ViewGroup childGroup) {
                ViewGroup found = findComposeView(childGroup, limitArea);
                if (found != null) {
                    best = found;
                }
            }
        }
        return best;
    }

    /**
     * The end card: the animated checkmark and the animated text on the home feed, and
     * the text only on search. A real view in the view tree, positioned as the last
     * list item right below the last allowed post, and animated once per day only when
     * it first appears on the screen.
     * <p>
     * The host view of the feed does not measure or place ordinary Android views, so
     * the card measures and places itself, from inside this class.
     */
    private static final class EndCard {
        private final CardContent content;
        private final boolean searchSurface;
        private boolean removed;

        EndCard(Context context, boolean searchSurface) {
            this.searchSurface = searchSurface;
            this.content = new CardContent(context, searchSurface);
        }

        /**
         * @return If the card was removed from the view tree.
         */
        boolean removed() {
            return removed || content.getParent() == null;
        }

        /**
         * @param search If the surface that shows the card is the search feed.
         * @return If the card belongs to another surface than the given one.
         */
        boolean surfaceIsNot(boolean search) {
            return searchSurface != search;
        }

        /**
         * Places the card after a layout pass: right below the last allowed post,
         * moving with the feed, and animated once per day when it first appears on the
         * screen.
         *
         * @param position      The main axis position of the card, in viewport
         *                      coordinates.
         * @param viewportStart The start offset of the viewport.
         * @param viewportEnd   The end offset of the viewport.
         */
        void update(int position, int viewportStart, int viewportEnd) {
            if (removed()) {
                return;
            }

            if (!content.measureWithHost()) {
                // The host view has no width yet: the next layout pass places the card.
                return;
            }

            int height = content.getMeasuredHeight();
            content.placeAt(position);

            boolean onScreen = DailyQuotaRules.isCardOnScreen(
                    position, height, viewportStart, viewportEnd);
            boolean animatedBefore = today().equals(animatedDate);

            if (DailyQuotaRules.shouldAnimate(animatedBefore, onScreen)) {
                // The day flag is set when the card first appears on the screen, not
                // when the card is attached or bound.
                animatedDate = today();
                persist();
                content.animateCard();
            } else {
                // Static: after the animation of today, or until the card is on the
                // screen.
                content.showStatic();
            }
        }

        /**
         * Removes the card from the view tree.
         */
        void remove() {
            removed = true;
            try {
                if (content.getParent() instanceof ViewGroup parent) {
                    parent.removeView(content);
                }
            } catch (Exception ex) {
                Logger.printException(() -> "EndCard remove failure", ex);
            }
        }

        /**
         * @return The view of the card.
         */
        View view() {
            return content;
        }
    }

    /**
     * The content of the end card. Lays out itself, because the Compose host of the
     * feed does not measure or place ordinary Android views.
     */
    private static final class CardContent extends LinearLayout {
        private final CheckmarkView checkmark;
        private final TextView title;
        private final boolean searchSurface;

        CardContent(Context context, boolean searchSurface) {
            super(context);
            this.searchSurface = searchSurface;
            setOrientation(LinearLayout.VERTICAL);
            setPadding(Dim.dp8, Dim.dp4, Dim.dp8, Dim.dp4);

            if (searchSurface) {
                checkmark = null;
            } else {
                checkmark = new CheckmarkView(context);
                LinearLayout.LayoutParams checkmarkParams = new LinearLayout.LayoutParams(Dim.dp48, Dim.dp48);
                checkmarkParams.gravity = Gravity.CENTER_HORIZONTAL;
                addView(checkmark, checkmarkParams);
            }

            title = new TextView(context);
            title.setText(StringRef.str("morphe_daily_quota_end_title"));
            title.setTextSize(20);
            title.setTextColor(ThemeUtils.getAppForegroundColor());
            title.setGravity(Gravity.CENTER);
            addView(title, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            if (searchSurface) {
                TextView subtitle = new TextView(context);
                subtitle.setText(StringRef.str("morphe_daily_quota_end_search"));
                subtitle.setTextSize(16);
                subtitle.setTextColor(ThemeUtils.getAppForegroundColor());
                subtitle.setGravity(Gravity.CENTER);
                subtitle.setPadding(0, Dim.dp8, 0, 0);
                addView(subtitle, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }

            // Static until the animation runs.
            title.setAlpha(0f);
            title.setTranslationY(Dim.dp8);
        }

        /**
         * Measures the card with the width of the host view.
         *
         * @return If the host view has a width to measure with.
         */
        boolean measureWithHost() {
            ViewGroup parent = (ViewGroup) getParent();
            if (parent == null || parent.getWidth() <= 0) {
                return false;
            }

            if (getMeasuredHeight() == 0 || getWidth() != parent.getWidth()) {
                int widthSpec = View.MeasureSpec.makeMeasureSpec(parent.getWidth(), View.MeasureSpec.EXACTLY);
                int heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
                measure(widthSpec, heightSpec);
            }
            return getMeasuredHeight() > 0;
        }

        /**
         * Places the card at the given position, from inside the class, which also
         * places the children of the card through the framework layout logic.
         *
         * @param position The main axis position, in viewport coordinates.
         */
        void placeAt(int position) {
            layout(0, position, getMeasuredWidth(), position + getMeasuredHeight());
        }

        /**
         * Shows the card without the animation.
         */
        void showStatic() {
            if (checkmark != null) {
                checkmark.setProgress(1f);
            }
            title.setAlpha(1f);
            title.setTranslationY(0f);
        }

        /**
         * Animates the checkmark and the text of the card once.
         */
        void animateCard() {
            title.setAlpha(0f);
            title.setTranslationY(Dim.dp8);

            if (checkmark != null) {
                ValueAnimator checkmarkAnimator = ValueAnimator.ofFloat(0f, 1f);
                checkmarkAnimator.setDuration(700);
                checkmarkAnimator.setInterpolator(new DecelerateInterpolator());
                checkmarkAnimator.addUpdateListener(animation ->
                        checkmark.setProgress((float) animation.getAnimatedValue()));
                checkmarkAnimator.addListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        checkmark.setProgress(1f);
                    }
                });
                checkmarkAnimator.start();
            }

            ValueAnimator titleAnimator = ValueAnimator.ofFloat(0f, 1f);
            titleAnimator.setStartDelay(500);
            titleAnimator.setDuration(400);
            titleAnimator.setInterpolator(new DecelerateInterpolator());
            titleAnimator.addUpdateListener(animation -> {
                float fraction = (float) animation.getAnimatedValue();
                title.setAlpha(fraction);
                title.setTranslationY(Dim.dp8 * (1 - fraction));
            });
            titleAnimator.start();
        }
    }

    // endregion

    /**
     * A checkmark that is drawn with a sweep animation. The circle is drawn first,
     * then the check mark.
     */
    private static final class CheckmarkView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final Path partial = new Path();
        private final PathMeasure measure = new PathMeasure();

        private float progress;

        CheckmarkView(Context context) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Dim.dp4);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        void setProgress(float progress) {
            this.progress = progress;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            float size = Math.min(getWidth(), getHeight());
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float radius = size / 2f - Dim.dp4;

            paint.setColor(ThemeUtils.getAppForegroundColor());
            paint.setAlpha(255);

            // The circle sweeps in the first half.
            float circleProgress = Math.min(1f, progress / 0.5f);
            if (circleProgress > 0) {
                canvas.drawArc(cx - radius, cy - radius, cx + radius, cy + radius,
                        -90, 360 * circleProgress, false, paint);
            }

            // The check mark sweeps in the second half.
            float checkProgress = Math.max(0f, (progress - 0.5f) / 0.5f);
            if (checkProgress > 0) {
                path.reset();
                path.moveTo(cx - radius * 0.45f, cy + radius * 0.05f);
                path.lineTo(cx - radius * 0.1f, cy + radius * 0.4f);
                path.lineTo(cx + radius * 0.5f, cy - radius * 0.35f);

                measure.setPath(path, false);
                partial.reset();
                if (measure.getSegment(0, measure.getLength() * checkProgress, partial, true)) {
                    canvas.drawPath(partial, paint);
                }
            }
        }
    }

    /**
     * Posts that the quota never counts: promoted posts and blank ads.
     */
    private static final class AdRegistry {
        private static final int MAX_ADS = 500;
        private static final LinkedHashSet<String> ads = new LinkedHashSet<>();

        static boolean isAd(String id) {
            synchronized (ads) {
                return ads.contains(id);
            }
        }

        static void add(String id) {
            synchronized (ads) {
                if (ads.size() > MAX_ADS) {
                    ads.clear();
                }
                ads.add(id);
            }
        }
    }
}
