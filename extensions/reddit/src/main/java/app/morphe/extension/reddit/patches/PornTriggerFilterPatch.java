/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches;

import androidx.annotation.Nullable;

import com.reddit.domain.model.Comment;
import com.reddit.domain.model.Link;
import com.reddit.domain.model.PostGallery;
import com.reddit.domain.model.PostGalleryItem;
import com.reddit.domain.model.Preview;
import com.reddit.domain.model.RedditVideo;
import com.reddit.domain.model.RichTextResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import app.morphe.extension.reddit.patches.contentfilter.PornFilterScanner;
import app.morphe.extension.reddit.patches.contentfilter.PornFilterStore;
import app.morphe.extension.reddit.settings.Settings;
import app.morphe.extension.reddit.utils.PostMedia;
import app.morphe.extension.shared.Logger;

/**
 * Hides posts and comments that a decision model flags as porn triggers.
 * <p>
 * Posts are hidden by reporting them as NSFW to the app, so the app blurs the
 * media and offers its native tap to view. Comments are collapsed, so the user
 * can expand them to view anyway. Items Reddit marks NSFW are hidden at once,
 * without an API call.
 * <p>
 * Until a scan is finished, and when a scan fails after retries, the item stays
 * hidden. The raw P(yes) of every component is persisted by the content hash of
 * the item, so changing the threshold does not rescan anything.
 */
@SuppressWarnings("unused")
public final class PornTriggerFilterPatch {
    /**
     * Added to Reddit's feed element base class during patching. The class already
     * has this method.
     */
    public interface FeedElement {
        String getLinkId();
    }

    private static final String POST_ID_PREFIX = "t3_";
    private static final String COMMENT_ID_PREFIX = "t1_";

    /**
     * The state of an item.
     */
    private enum State {
        /**
         * The model decided the item is not a porn trigger.
         */
        VISIBLE,

        /**
         * The model decided the item is a porn trigger, or Reddit marked it NSFW.
         */
        HIDDEN,

        /**
         * The scan has not finished, or it failed. The item stays hidden.
         */
        SCANNING,
    }

    /**
     * The registered state of an item, by full id. Posts are registered when Reddit
     * creates their model. Comments are registered when their tree is loaded.
     */
    private static final ConcurrentHashMap<String, Item> ITEMS = new ConcurrentHashMap<>();

    /**
     * Number of items to keep registered.
     */
    private static final int MAX_ITEMS = 1000;

    private static final class Item {
        final String id;
        final String contentHash;
        final boolean redditNsfw;

        Item(String id, String contentHash, boolean redditNsfw) {
            this.id = id;
            this.contentHash = contentHash;
            this.redditNsfw = redditNsfw;
        }
    }

    /**
     * Texts of feed elements by link id, such as the texts of search result comments.
     */
    private static final ConcurrentHashMap<String, StringBuilder> ELEMENT_TEXTS = new ConcurrentHashMap<>();

    @Nullable
    private static Field over18Field;

    private PornTriggerFilterPatch() {
    }

    /**
     * @return If this patch was included during patching.
     */
    @SuppressWarnings("SameReturnValue")
    public static boolean isPatchIncluded() {
        return false; // Modified during patching.
    }

    private static boolean isEnabled() {
        return isPatchIncluded() && Settings.PORN_TRIGGER_FILTER.get();
    }

    /**
     * @return If a scan must be stopped because the filter was turned off.
     */
    public static boolean isDisabledWhileScanning() {
        return !isEnabled();
    }

    /**
     * Called by the scanner when a scan finished. The item is hidden or shown on the
     * next pass of the feed or comment tree.
     */
    public static void onScanFinished(String id) {
        // Nothing to do. The state is read on the next data pass.
    }

    // region Injection points

    /**
     * Injection point. Called when Reddit creates a post model.
     */
    public static void setLink(Link link) {
        try {
            if (!isEnabled()) return;

            String id = link.getKindWithId();
            if (id == null || id.isEmpty()) return;
            if ( PornFilterStore.isRevealed(id)) return;

            // The content of a crosspost is the content of the original post.
            Link post = PostMedia.getContentPost(link);

            List<String> texts = new ArrayList<>(3);
            addIfNotEmpty(texts, post.getTitle());
            addIfNotEmpty(texts, plainText(post.getSelftext()));
            addIfNotEmpty(texts, getRichTextVisibleText(post.getRtjson()));
            addIfNotEmpty(texts, post.getLinkFlairText());

            List<String> imageUrls = new ArrayList<>();
            List<String> videoUrls = new ArrayList<>();
            collectMedia(post, imageUrls, videoUrls);

            String context = buildPostContext(post);

            String contentHash = PornFilterStore.hash(
                    String.join("\n", texts), String.join("\n", imageUrls), String.join("\n", videoUrls));

            boolean redditNsfw = readOver18(link);
            registerAndScan(id, texts, imageUrls, videoUrls, context, contentHash, redditNsfw);
        } catch (Exception ex) {
            Logger.printException(() -> "setLink failure", ex);
        }
    }

    /**
     * Injection point. Replaces the body of {@code Link.getOver18()}, so posts that the
     * filter hides are reported as NSFW to the app. The app then blurs the media and
     * offers its native tap to view.
     *
     * @return The original value, or true if the filter hides the post.
     */
    public static boolean getOver18(Link link) {
        try {
            boolean original = readOver18(link);
            if (!isEnabled()) return original;

            String id = link.getKindWithId();
            if (id == null || id.isEmpty() || PornFilterStore.isRevealed(id)) return original;

            return original || stateOf(id) != State.VISIBLE;
        } catch (Exception ex) {
            // Never break the app if the filter has a problem. The original value is used.
            Logger.printException(() -> "getOver18 failure", ex);
            return readOver18Quietly(link);
        }
    }

    /**
     * Injection point. Filters the non post elements of modern feeds, such as the comment
     * results of a search. Posts are not removed, they are reported as NSFW instead.
     */
    public static List<?> filterFeedElements(List<?> elements) {
        try {
            if (!isEnabled()) return elements;
            if (!hasElementTexts()) return elements;

            List<Object> filtered = new ArrayList<>(elements.size());
            boolean changed = false;
            for (Object element : elements) {
                if (element instanceof FeedElement feedElement) {
                    String linkId = feedElement.getLinkId();
                    if (linkId != null && linkId.startsWith(COMMENT_ID_PREFIX)
                            && isElementHidden(getFullId(linkId, COMMENT_ID_PREFIX))) {
                        Logger.printDebug(() -> "Hiding comment element: " + linkId);
                        changed = true;
                        continue;
                    }
                }
                filtered.add(element);
            }

            return changed ? filtered : elements;
        } catch (Exception ex) {
            Logger.printException(() -> "filterFeedElements failure", ex);
            return elements;
        }
    }

    /**
     * Injection point. Called with the comments loaded for a post, in tree order,
     * before Reddit builds the comment tree. Hidden comments are collapsed, so the
     * user can expand them to view anyway.
     */
    public static List<?> filterComments(List<?> comments) {
        try {
            if (!isEnabled()) return comments;

            if (comments instanceof ArrayList<?> list) {
                Map<String, Comment> byId = null;
                for (Object item : list) {
                    if (item instanceof Comment comment) {
                        if (byId == null) {
                            byId = new HashMap<>();
                            for (Object other : list) {
                                if (other instanceof Comment otherComment) {
                                    String otherId = otherComment.getKindWithId();
                                    if (otherId != null) {
                                        byId.put(otherId, otherComment);
                                    }
                                }
                            }
                        }
                        processComment(comment, byId, 0);
                    }
                }
            }

            return comments;
        } catch (Exception ex) {
            Logger.printException(() -> "filterComments failure", ex);
            return comments;
        }
    }

    /**
     * Injection point. Called when Reddit creates a post title element, a preview text
     * element or a rich text element. The texts of feed elements that have no post model,
     * such as the comment results of a search, are collected by link id.
     */
    public static void setElementText(@Nullable FeedElement element, @Nullable String text) {
        try {
            if (!isEnabled()) return;

            String linkId = element == null ? null : element.getLinkId();
            if (linkId == null || linkId.isEmpty() || text == null || text.isBlank()) return;

            String id = linkId.startsWith(COMMENT_ID_PREFIX) || linkId.startsWith(POST_ID_PREFIX)
                    ? linkId
                    : COMMENT_ID_PREFIX + linkId;

            if (id.startsWith(POST_ID_PREFIX)) {
                // Posts are scanned from their own model.
                return;
            }

            StringBuilder builder = ELEMENT_TEXTS.computeIfAbsent(id, key -> new StringBuilder(256));
            synchronized (builder) {
                if (builder.indexOf(text) < 0) {
                    if (builder.length() > 0) {
                        builder.append('\n');
                    }
                    builder.append(text);
                }
            }

            registerCommentScan(id, builder.toString());
        } catch (Exception ex) {
            Logger.printException(() -> "setElementText failure", ex);
        }
    }

    // endregion

    // region Shared state

    /**
     * @return If the filter hides the item, for the daily post quota. Items that are
     * hidden, or that are waiting for a scan, are never counted, also after the user
     * chose to view them anyway.
     */
    public static boolean isHiddenForCounting(String id) {
        return isEnabled() && stateOfIgnoringReveal(id) != State.VISIBLE;
    }

    /**
     * @return The state of an item, also for items the user revealed.
     */
    private static State stateOfIgnoringReveal(String id) {
        Item item = ITEMS.get(id);
        if (item == null) {
            return State.VISIBLE;
        }

        if (item.redditNsfw && Settings.PORN_TRIGGER_FILTER_HIDE_REDDIT_NSFW.get()) {
            return State.HIDDEN;
        }

        PornFilterStore.StoredResult stored = PornFilterStore.get(item.id, item.contentHash);
        if (stored != null) {
            float threshold = Settings.PORN_TRIGGER_FILTER_THRESHOLD.get();
            for (float p : stored.probabilities) {
                if (p >= threshold) {
                    return State.HIDDEN;
                }
            }
            return State.VISIBLE;
        }

        return State.SCANNING;
    }

    private static void registerAndScan(String id, List<String> texts, List<String> imageUrls,
                                         List<String> videoUrls, String context,
                                         String contentHash, boolean redditNsfw) {
        if (ITEMS.size() > MAX_ITEMS) {
            ITEMS.clear();
        }
        ITEMS.put(id, new Item(id, contentHash, redditNsfw));

        // Reddit marked NSFW posts are hidden at once, without an API call.
        if (redditNsfw && Settings.PORN_TRIGGER_FILTER_HIDE_REDDIT_NSFW.get()) {
            return;
        }

        PornFilterStore.StoredResult stored = PornFilterStore.get(id, contentHash);
        if (stored != null) {
            return; // The result is read on every pass, so the threshold applies without a rescan.
        }

        PornFilterScanner.scan(id, context, texts, imageUrls, videoUrls, contentHash);
    }

    private static void registerCommentScan(String id, String text) {
        if (ITEMS.containsKey(id)) return;

        List<String> texts = List.of(text);
        String contentHash = PornFilterStore.hash(text);
        if (PornFilterStore.get(id, contentHash) != null) {
            return;
        }

        // The context of a feed comment element is its text alone.
        registerAndScan(id, texts, List.of(), List.of(), "A Reddit comment.", contentHash, false);
    }

    private static void processComment(Comment comment, Map<String, Comment> byId, int depth) {
        String id = comment.getKindWithId();
        if (id == null || id.isEmpty()) return;

        if (ITEMS.size() <= MAX_ITEMS) {
            List<String> texts = new ArrayList<>(2);
            addIfNotEmpty(texts, comment.getBody());
            addIfNotEmpty(texts, getRichTextVisibleText(comment.getRtjson()));

            String context = buildCommentContext(comment, byId);
            String contentHash = PornFilterStore.hash(String.join("\n", texts));
            registerAndScan(id, texts, List.of(), List.of(), context, contentHash, false);
        }

        if (!PornFilterStore.isRevealed(id) && stateOf(id) != State.VISIBLE) {
            try {
                comment.patch_setCollapsed(true);
            } catch (Exception ex) {
                Logger.printException(() -> "patch_setCollapsed failure", ex);
            }
        }

        List<Comment> replies = comment.getReplies();
        if (replies != null && depth < 16) {
            for (Comment reply : replies) {
                if (reply != null) {
                    processComment(reply, byId, depth + 1);
                }
            }
        }
    }

    /**
     * @return The state of an item. Unknown items are visible, so items the filter
     * cannot scan are never hidden. Registered items fail closed while they are scanned.
     */
    private static State stateOf(String id) {
        Item item = ITEMS.get(id);
        if (item == null) {
            return State.VISIBLE;
        }

        if (item.redditNsfw && Settings.PORN_TRIGGER_FILTER_HIDE_REDDIT_NSFW.get()) {
            return State.HIDDEN;
        }

        PornFilterStore.StoredResult stored = PornFilterStore.get(item.id, item.contentHash);
        if (stored != null) {
            float threshold = Settings.PORN_TRIGGER_FILTER_THRESHOLD.get();
            for (float p : stored.probabilities) {
                if (p >= threshold) {
                    return State.HIDDEN;
                }
            }
            return State.VISIBLE;
        }

        // No result and no exception path: the item is waiting for its scan.
        // A scan that failed after retries also stays here, and fails closed.
        return State.SCANNING;
    }

    private static boolean isElementHidden(String id) {
        // Comment elements of feeds are only hidden once their text is known,
        // so search results that have no text yet are never hidden.
        if (!ELEMENT_TEXTS.containsKey(id) && !ITEMS.containsKey(id)) {
            return false;
        }

        return !PornFilterStore.isRevealed(id) && stateOf(id) != State.VISIBLE;
    }

    private static boolean hasElementTexts() {
        return !ELEMENT_TEXTS.isEmpty() || !ITEMS.isEmpty();
    }

    // endregion

    // region Content

    private static String buildPostContext(Link post) {
        return "A Reddit post"
                + append(" in r/", post.getSubreddit())
                + append(", titled ", post.getTitle())
                + append(", flair ", post.getLinkFlairText())
                + append(", domain ", post.getDomain())
                + ".";
    }

    private static String buildCommentContext(Comment comment, @Nullable Map<String, Comment> byId) {
        StringBuilder context = new StringBuilder("A Reddit comment")
                .append(append(" in r/", comment.getSubreddit()))
                .append(append(" on the post titled ", comment.getLinkTitle()))
                .append(".");

        // The parent chain of the comment, up to three parents.
        if (byId != null) {
            String parentId = comment.getParentKindWithId();
            int parents = 0;
            while (parentId != null && parentId.startsWith(COMMENT_ID_PREFIX) && parents < 3) {
                Comment parent = byId.get(parentId);
                if (parent == null) break;

                String body = parent.getBody();
                if (body != null && !body.isBlank()) {
                    context.append("\nParent comment: ").append(body, 0, Math.min(body.length(), 2000));
                }
                parentId = parent.getParentKindWithId();
                parents++;
            }
        }

        return context.toString();
    }

    private static String append(String prefix, @Nullable String value) {
        return value == null || value.isBlank() ? "" : prefix + value;
    }

    private static void addIfNotEmpty(List<String> texts, @Nullable String text) {
        if (text != null && !text.isBlank()) {
            texts.add(text);
        }
    }

    @Nullable
    private static String plainText(@Nullable String selftext) {
        return selftext == null || selftext.isBlank() || "null".equals(selftext) ? null : selftext;
    }

    /**
     * Rich text is a JSON document. Only the visible text is used, not the JSON keys.
     */
    @Nullable
    private static String getRichTextVisibleText(@Nullable RichTextResponse richText) {
        if (richText == null) return null;
        try {
            String json = richText.getRichTextString();
            if (json == null || json.isBlank()) return null;

            StringBuilder text = new StringBuilder();
            appendRichText(new JSONObject(json).optJSONArray("document"), text);
            return text.length() == 0 ? null : text.toString();
        } catch (Exception ex) {
            return null;
        }
    }

    private static void appendRichText(@Nullable Object node, StringBuilder text) {
        if (node instanceof JSONArray array) {
            for (int i = 0, length = array.length(); i < length; i++) {
                appendRichText(array.opt(i), text);
            }
        } else if (node instanceof JSONObject object) {
            if (object.opt("t") instanceof String string) {
                text.append(string);
            }
            appendRichText(object.opt("c"), text);
            appendRichText(object.opt("h"), text);
            appendRichText(object.opt("rows"), text);
            switch (object.optString("e")) {
                case "par", "h", "br", "li", "tr" -> text.append('\n');
            }
        }
    }

    private static void collectMedia(Link post, List<String> imageUrls, List<String> videoUrls) {
        try {
            // Gallery images.
            PostGallery gallery = post.getGallery();
            List<PostGalleryItem> items = gallery == null ? null : gallery.getItems();
            if (items != null) {
                for (PostGalleryItem item : items) {
                    addUrl(imageUrls, item.getUrl());
                }
            }
        } catch (Exception ex) {
            Logger.printException(() -> "collectMedia gallery failure", ex);
        }

        try {
            // Video of the post.
            collectVideo(post.getMedia() == null ? null : post.getMedia().getRedditVideo(),
                    imageUrls, videoUrls);
        } catch (Exception ex) {
            Logger.printException(() -> "collectMedia video failure", ex);
        }

        try {
            // Video of the link preview.
            Preview preview = post.getPreview();
            collectVideo(preview == null ? null : preview.getRedditVideoPreview(),
                    imageUrls, videoUrls);
        } catch (Exception ex) {
            Logger.printException(() -> "collectMedia preview failure", ex);
        }

        try {
            // Single image posts and link preview thumbnails.
            String url = post.getUrl();
            if (url != null && isImageUrl(url)) {
                addUrl(imageUrls, url);
            }

            String thumbnail = post.getThumbnail();
            if (thumbnail != null && thumbnail.startsWith("http")) {
                addUrl(imageUrls, thumbnail);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "collectMedia image failure", ex);
        }
    }

    private static void collectVideo(@Nullable RedditVideo video, List<String> imageUrls,
                                      List<String> videoUrls) {
        if (video == null) return;

        // Videos longer than about a minute are not sent. The thumbnail is sent instead.
        if (video.getDuration() > 60) {
            return;
        }

        String packaged = video.getPackagedMp4Url();
        if (packaged != null && !packaged.isBlank()) {
            addUrl(videoUrls, packaged);
            return;
        }

        String fallback = video.getFallBackUrl();
        if (fallback != null && (fallback.endsWith(".mp4") || fallback.endsWith(".webm"))) {
            addUrl(videoUrls, fallback);
        }

        // No MP4 or WebM of the host. Reddit GIFs have a fallback MP4 in almost all
        // cases, so a GIF without one is not sent as a video.
    }

    private static boolean isImageUrl(String url) {
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".webp") || lower.endsWith(".gif");
    }

    private static void addUrl(List<String> urls, @Nullable String url) {
        if (url == null || url.isBlank()) return;

        String downloadUrl = PostMedia.toDownloadUrl(url.trim());
        if (!downloadUrl.startsWith("http") && !downloadUrl.startsWith("//")) {
            return;
        }
        if (!urls.contains(downloadUrl)) {
            urls.add(downloadUrl);
        }
    }

    /**
     * @return The id with the full prefix, such as {@code t1_abc} for a comment id.
     */
    private static String getFullId(String linkId, String prefix) {
        return linkId.startsWith(prefix) ? linkId : prefix + linkId;
    }

    // endregion

    // region Over18

    /**
     * Reads the original over18 field of a link. The getter is replaced by this patch,
     * so the field is read directly. Reading a field with reflection always works,
     * also for final fields.
     */
    private static boolean readOver18(Link link) {
        try {
            Field field = over18Field;
            if (field == null) {
                field = Link.class.getDeclaredField("over18");
                field.setAccessible(true);
                over18Field = field;
            }
            return field.getBoolean(link);
        } catch (Exception ex) {
            Logger.printException(() -> "readOver18 failure", ex);
            return false;
        }
    }

    private static boolean readOver18Quietly(Link link) {
        try {
            return readOver18(link);
        } catch (Exception ex) {
            return false;
        }
    }

    // endregion
}
