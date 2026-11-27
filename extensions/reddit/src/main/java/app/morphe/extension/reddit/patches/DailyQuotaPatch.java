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
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Pair;
import android.view.Gravity;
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
import java.util.Locale;
import java.util.Set;

import app.morphe.extension.reddit.settings.Settings;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.StringRef;
import app.morphe.extension.shared.theme.ThemeUtils;
import app.morphe.extension.shared.ui.CustomDialog;
import app.morphe.extension.shared.ui.Dim;

/**
 * Limits how many posts are shown per day. The home feed counter is shared by the
 * home, popular, latest and other main feed tabs. The search feed has a counter of
 * its own. Subreddit and profile feeds are not limited.
 * <p>
 * A post is counted once, on the day it is first shown. The count and the local date
 * are persisted, and the count resets when the stored date is not today. Ads, shelves
 * and posts hidden by other filters are never counted.
 * <p>
 * When the quota is reached, the feed shows no new posts and no pagination, and an end
 * card is shown: an animated checkmark with "You've reached the end" and suggested
 * communities on the home feed, and a text only card on search. The animation runs
 * once per day.
 */
@SuppressWarnings("unused")
public final class DailyQuotaPatch {
    /**
     * Added to Reddit's feed element base class during patching. The class already
     * has this method.
     */
    public interface FeedElement {
        String getLinkId();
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
    private static final Set<String> homeIds = new LinkedHashSet<>();
    private static final Set<String> searchIds = new LinkedHashSet<>();
    private static boolean loaded;

    /**
     * The activity that is shown, for the end card. The main activity is where the
     * quota is reached.
     */
    @Nullable
    private static WeakReference<Activity> activityRef;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /**
     * The last time an end card was shown, so a burst of feed passes shows it once.
     */
    private static volatile long lastEndCardTime;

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
     * the quota, so promoted posts and blank ads are never counted, and captures the
     * suggested communities of the end card.
     */
    public static void setLink(Link link) {
        try {
            if (!isPatchIncluded()) return;

            String id = link.getKindWithId();
            if (id != null && !id.isEmpty() && (link.getPromoted() || link.isBlankAd())) {
                AdRegistry.add(id);
            }

            SuggestedCommunities.capture(link);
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
     * Injection point. Filters the elements of a feed page by the quota of the feed.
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

            Set<String> counted = new LinkedHashSet<>(home ? homeIds() : searchIds());
            int remaining = quota - counted.size();
            if (remaining < 0) {
                remaining = 0;
            }

            List<Object> filtered = new ArrayList<>(elements.size());
            List<String> newlyCounted = new ArrayList<>();
            boolean truncated = false;

            for (Object element : elements) {
                String linkId = linkIdOf(element);
                if (linkId == null) {
                    // Shelves and other elements without a link id are not posts.
                    filtered.add(element);
                    continue;
                }

                String id = fullId(linkId);
                if (counted.contains(id) || newlyCounted.contains(id)) {
                    // Already counted today. The post is still shown and re rendered.
                    filtered.add(element);
                    continue;
                }

                if (!isCountable(id)) {
                    // Ads and posts hidden by the porn trigger filter are never counted.
                    filtered.add(element);
                    continue;
                }

                if (home && !id.startsWith(POST_ID_PREFIX)) {
                    // The home feed counts posts only.
                    filtered.add(element);
                    continue;
                }

                if (remaining > 0) {
                    newlyCounted.add(id);
                    remaining--;
                    filtered.add(element);
                } else {
                    // The quota is reached. No new posts and no pagination.
                    truncated = true;
                    break;
                }
            }

            if (!newlyCounted.isEmpty()) {
                synchronized (LOCK) {
                    if (home) {
                        homeIds.addAll(newlyCounted);
                    } else {
                        searchIds.addAll(newlyCounted);
                    }
                }
                persist();
            }

            if (truncated) {
                showEndCard(home);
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
     * @return The home ids, reset if the stored date is not today.
     */
    private static Set<String> homeIds() {
        synchronized (LOCK) {
            resetIfNewDay();
            return homeIds;
        }
    }

    /**
     * @return The search ids, reset if the stored date is not today.
     */
    private static Set<String> searchIds() {
        synchronized (LOCK) {
            resetIfNewDay();
            return searchIds;
        }
    }

    private static boolean homeQuotaReached() {
        int quota = Settings.DAILY_POST_QUOTA.get();
        if (quota <= 0) return false;
        return homeIds().size() >= quota;
    }

    /**
     * Compares the stored date with today's local date, and resets the count if the
     * day changed. There are no timers, the comparison runs on every read.
     */
    private static void resetIfNewDay() {
        load();
        String today = today();
        if (!today.equals(storedDate)) {
            storedDate = today;
            homeIds.clear();
            searchIds.clear();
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
                    homeIds.add(id);
                }
                for (String id : toStringList(json.optJSONArray("search"))) {
                    searchIds.add(id);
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
            json.put("home", new JSONArray(homeIds));
            json.put("search", new JSONArray(searchIds));

            context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
                    .edit().putString("count", json.toString()).commit();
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
     * Shows the end card. The home feed shows an animated checkmark, "You've reached
     * the end" and suggested communities. The search feed shows the text only.
     * The animation runs once per day.
     */
    private static void showEndCard(boolean home) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastEndCardTime < 5000) {
            return; // A burst of feed passes shows the card once.
        }
        lastEndCardTime = now;

        MAIN.post(() -> {
            try {
                Activity activity = activityRef == null ? null : activityRef.get();
                if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }

                boolean animate = !today().equals(animatedDate);
                if (animate) {
                    animatedDate = today();
                    persist();
                }

                if (home) {
                    showHomeEndCard(activity, animate);
                } else {
                    showSearchEndCard(activity);
                }
            } catch (Exception ex) {
                Logger.printException(() -> "showEndCard failure", ex);
            }
        });
    }

    private static void showHomeEndCard(Activity activity, boolean animate) {
        List<String> communities = SuggestedCommunities.get();

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(Dim.dp8, Dim.dp4, Dim.dp8, Dim.dp4);

        CheckmarkView checkmark = new CheckmarkView(activity);
        LinearLayout.LayoutParams checkmarkParams = new LinearLayout.LayoutParams(Dim.dp48, Dim.dp48);
        checkmarkParams.gravity = Gravity.CENTER_HORIZONTAL;
        content.addView(checkmark, checkmarkParams);

        TextView title = new TextView(activity);
        title.setText(StringRef.str("morphe_daily_quota_end_title"));
        title.setTextSize(20);
        title.setTextColor(ThemeUtils.getAppForegroundColor());
        title.setGravity(Gravity.CENTER);
        content.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (animate) {
            animateEndCard(checkmark, title);
        } else {
            checkmark.setProgress(1f);
            title.setAlpha(1f);
        }

        TextView communitiesTitle = new TextView(activity);
        communitiesTitle.setText(StringRef.str("morphe_daily_quota_end_communities"));
        communitiesTitle.setTextSize(16);
        communitiesTitle.setTextColor(ThemeUtils.getAppForegroundColor());
        communitiesTitle.setPadding(0, Dim.dp16, 0, Dim.dp4);
        content.addView(communitiesTitle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (communities.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText(StringRef.str("morphe_daily_quota_end_communities_empty"));
            empty.setTextSize(14);
            empty.setTextColor(ThemeUtils.getAppForegroundColor());
            content.addView(empty, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            for (String community : communities) {
                TextView row = new TextView(activity);
                row.setText("r/" + community);
                row.setTextSize(16);
                row.setTextColor(ThemeUtils.getAppForegroundColor());
                row.setPadding(Dim.dp8, Dim.dp12, Dim.dp8, Dim.dp12);
                row.setOnClickListener(view -> openCommunity(activity, community));
                content.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
        }

        Pair<Dialog, LinearLayout> dialogPair = CustomDialog.create(
                activity,
                null,
                null,
                null,
                StringRef.str("morphe_settings_close"),
                () -> { },
                null,
                null,
                null,
                true
        );

        dialogPair.second.addView(content, 0, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialogPair.first.show();
    }

    private static void showSearchEndCard(Activity activity) {
        CustomDialog.create(
                activity,
                StringRef.str("morphe_daily_quota_end_title"),
                StringRef.str("morphe_daily_quota_end_search"),
                null,
                StringRef.str("morphe_settings_close"),
                () -> { },
                null,
                null,
                null,
                true
        ).first.show();
    }

    private static void animateEndCard(CheckmarkView checkmark, TextView title) {
        title.setAlpha(0f);
        title.setTranslationY(Dim.dp8);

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

    private static void openCommunity(Activity activity, String community) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.reddit.com/r/" + community + "/"));
            activity.startActivity(intent);
        } catch (Exception ex) {
            Logger.printException(() -> "openCommunity failure", ex);
        }
    }

    // endregion

    /**
     * A checkmark that is drawn with a sweep animation. The circle is drawn first,
     * then the check mark.
     */
    private static final class CheckmarkView extends android.view.View {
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
     * The communities the end card suggests. They come from the recommendations of
     * the posts that Reddit served, and from the subreddits of those posts.
     */
    private static final class SuggestedCommunities {
        private static final int MAX_COMMUNITIES = 8;

        private static final LinkedHashSet<String> communities = new LinkedHashSet<>();

        static void capture(Link link) {
            try {
                String source = null;
                if (link.getRecommendationContext() != null) {
                    source = link.getRecommendationContext().getSourceSubredditName();
                }
                if (source != null && !source.isBlank()) {
                    add(source);
                }

                String subreddit = link.getSubreddit();
                if (subreddit != null && !subreddit.isBlank()) {
                    add(subreddit);
                }
            } catch (Exception ex) {
                Logger.printException(() -> "SuggestedCommunities capture failure", ex);
            }
        }

        private static void add(String community) {
            synchronized (communities) {
                if (communities.size() >= MAX_COMMUNITIES) {
                    return;
                }
                communities.add(community.replace("r/", "").trim().toLowerCase(Locale.ROOT));
            }
        }

        static List<String> get() {
            synchronized (communities) {
                return new ArrayList<>(communities);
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
