/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches.contentfilter;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import app.morphe.extension.reddit.patches.PornTriggerFilterPatch;
import app.morphe.extension.shared.Logger;

/**
 * Scans the components of posts and comments with the decision model providers.
 * <p>
 * Scans run on a small thread pool as items load. Components are retried with
 * backoff, and an item that cannot be scanned stays failed so the caller keeps
 * it hidden. The raw P(yes) of each component is persisted by the store, so
 * changing the threshold never rescans anything.
 */
public final class PornFilterScanner {
    /**
     * Longest edge of an image that is sent to a provider.
     */
    private static final int IMAGE_MAX_EDGE = 512;

    /**
     * Videos larger than this are not sent.
     */
    private static final int VIDEO_MAX_BYTES = 16 * 1024 * 1024;

    /**
     * Videos longer than this are not sent.
     */
    private static final int VIDEO_MAX_SECONDS = 60;

    /**
     * Number of concurrent scans.
     */
    private static final int CONCURRENT_SCANS = 4;

    /**
     * Attempts per component, including the first.
     */
    private static final int MAX_ATTEMPTS = 3;

    private static final long[] BACKOFF_MILLIS = {1000, 4000, 16000};

    /**
     * A component to scan.
     */
    private static final class Component {
        final String kind;
        final String url;
        final String text;

        Component(String kind, String url, String text) {
            this.kind = kind;
            this.url = url;
            this.text = text;
        }
    }

    /**
     * A scan of one item.
     */
    private static final class Scan {
        final String id;
        final String context;
        final List<Component> components;
        final float[] results;
        final boolean[] done;
        int completed;
        boolean failed;

        Scan(String id, String context, List<Component> components) {
            this.id = id;
            this.context = context;
            this.components = components;
            this.results = new float[components.size()];
            this.done = new boolean[components.size()];
        }
    }

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(CONCURRENT_SCANS);

    /**
     * Scans that are queued or running, by item id, so an item is never scanned twice at once.
     */
    private static final ConcurrentHashMap<String, Scan> ACTIVE = new ConcurrentHashMap<>();

    private PornFilterScanner() {
    }

    /**
     * @return If a scan of the item is queued or running.
     */
    public static boolean isScanning(String id) {
        return ACTIVE.containsKey(id);
    }

    /**
     * Queues the scan of an item. The components are scanned in order, and the
     * result is stored as soon as every component is done or has failed.
     *
     * @param id         The id of the post or comment.
     * @param context    The context the components are judged in.
     * @param texts      The text components.
     * @param imageUrls  The image URLs, in order.
     * @param videoUrls  The video URLs, in order.
     * @param contentHash The hash of all component content.
     */
    public static void scan(String id, String context, List<String> texts, List<String> imageUrls,
                              List<String> videoUrls, String contentHash) {
        List<Component> components = new ArrayList<>();
        for (String text : texts) {
            if (text != null && !text.isBlank()) {
                components.add(new Component("text", null, text));
            }
        }
        for (String url : imageUrls) {
            components.add(new Component("image", url, null));
        }
        for (String url : videoUrls) {
            components.add(new Component("video", url, null));
        }

        // Nothing to scan. An empty result lets the item through.
        if (components.isEmpty()) {
            PornFilterStore.put(id, contentHash, new float[0]);
            PornTriggerFilterPatch.onScanFinished(id);
            return;
        }

        Scan scan = new Scan(id, context, components);
        if (ACTIVE.putIfAbsent(id, scan) != null) {
            return; // Already queued or running.
        }

        submit(scan, 0, contentHash);
    }

    private static void submit(Scan scan, int componentIndex, String contentHash) {
        if (PornTriggerFilterPatch.isDisabledWhileScanning()) {
            // The filter was turned off. The scan result is not needed.
            ACTIVE.remove(scan.id);
            return;
        }

        if (componentIndex >= scan.components.size()) {
            finish(scan, contentHash);
            return;
        }

        final int index = componentIndex;
        try {
            EXECUTOR.execute(() -> scanComponent(scan, index, 0, contentHash));
        } catch (RejectedExecutionException ex) {
            Logger.printException(() -> "Scanner rejected a scan", ex);
            ACTIVE.remove(scan.id);
        }
    }

    private static void scanComponent(Scan scan, int index, int attempt, String contentHash) {
        Component component = scan.components.get(index);
        try {
            float p = switch (component.kind) {
                case "text" -> PornFilterProviders.askText(scan.context + "\n\nText:\n" + component.text);
                case "image" -> scanImage(scan, component);
                case "video" -> scanVideo(scan, component);
                default -> 0f;
            };

            scan.results[index] = p;
            scan.done[index] = true;
        } catch (Exception ex) {
            int nextAttempt = attempt + 1;
            if (nextAttempt < MAX_ATTEMPTS) {
                try {
                    Thread.sleep(BACKOFF_MILLIS[Math.min(nextAttempt, BACKOFF_MILLIS.length - 1)]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    ACTIVE.remove(scan.id);
                    return;
                }

                final int retry = nextAttempt;
                try {
                    EXECUTOR.execute(() -> scanComponent(scan, index, retry, contentHash));
                    return;
                } catch (RejectedExecutionException re) {
                    Logger.printException(() -> "Scanner rejected a retry", re);
                }
            }

            // The component could not be scanned. Fail closed: the maximum possible
            // probability keeps the item hidden, and the failure is not persisted,
            // so a later feed pass scans it again.
            scan.failed = true;
            scan.results[index] = 1f;
            scan.done[index] = true;
            Logger.printDebug(() -> "Component scan failed: " + scan.id);
        }

        scan.completed++;
        if (scan.completed >= scan.components.size()) {
            finish(scan, contentHash);
        } else {
            submit(scan, nextPendingIndex(scan), contentHash);
        }
    }

    private static int nextPendingIndex(Scan scan) {
        for (int i = 0; i < scan.components.size(); i++) {
            if (!scan.done[i]) {
                return i;
            }
        }
        return scan.components.size();
    }

    private static void finish(Scan scan, String contentHash) {
        ACTIVE.remove(scan.id);

        if (scan.failed) {
            // Fail closed: no result is stored, the item stays hidden and is retried later.
            PornTriggerFilterPatch.onScanFinished(scan.id);
            return;
        }

        PornFilterStore.put(scan.id, contentHash, scan.results);
        PornTriggerFilterPatch.onScanFinished(scan.id);
    }

    // region Media

    private static float scanImage(Scan scan, Component component) throws Exception {
        byte[] image = fetchImage(component.url);
        if (image == null) {
            throw new PornFilterProviders.ProviderException("Image could not be loaded");
        }
        return PornFilterProviders.askImage(scan.context, image, "image/jpeg");
    }

    private static float scanVideo(Scan scan, Component component) throws Exception {
        MediaData video = fetchVideo(component.url);
        if (video != null) {
            List<byte[]> videos = new ArrayList<>(1);
            videos.add(video.data);
            return PornFilterProviders.askVideos(scan.context, videos, video.mimeType);
        }

        // No MP4 or WebM of the host, such as a hosted GIF without a video.
        // The first frame of the animation is sent as an image instead.
        byte[] frame = fetchFirstFrame(component.url);
        if (frame != null) {
            return PornFilterProviders.askImage(scan.context, frame, "image/jpeg");
        }

        throw new PornFilterProviders.ProviderException("Video could not be loaded");
    }

    /**
     * Downloads an image and scales it down to about 512 pixels on the longest edge.
     *
     * @return The JPEG bytes, or null if the image could not be loaded.
     */
    @Nullable
    private static byte[] fetchImage(String urlString) {
        HttpURLConnection connection = null;
        try {
            connection = open(urlString);
            if (!isImage(connection.getContentType())) {
                return null;
            }

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            byte[] raw = readLimited(connection.getInputStream(), VIDEO_MAX_BYTES);

            BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }

            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight);
            Bitmap bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.length, options);
            if (bitmap == null) {
                return null;
            }

            Bitmap scaled = scaleDown(bitmap);
            try {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, output);
                return output.toByteArray();
            } finally {
                if (scaled != bitmap) {
                    scaled.recycle();
                }
                bitmap.recycle();
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "Image fetch failed");
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static final class MediaData {
        final byte[] data;
        final String mimeType;

        MediaData(byte[] data, String mimeType) {
            this.data = data;
            this.mimeType = mimeType;
        }
    }

    /**
     * Downloads a video, if it is an MP4 or WebM within the size and duration limits.
     * A GIF is sent as its first frame by the caller, after a failed video fetch.
     *
     * @return The video bytes and mime type, or null.
     */
    @Nullable
    private static MediaData fetchVideo(String urlString) {
        HttpURLConnection connection = null;
        try {
            connection = open(urlString);
            String mimeType = connection.getContentType();
            if (mimeType != null) {
                int semicolon = mimeType.indexOf(';');
                if (semicolon >= 0) {
                    mimeType = mimeType.substring(0, semicolon);
                }
                mimeType = mimeType.trim().toLowerCase(java.util.Locale.ROOT);
            }

            if (!"video/mp4".equals(mimeType) && !"video/webm".equals(mimeType)) {
                return null;
            }
            if (contentLength(connection) > VIDEO_MAX_BYTES) {
                return null;
            }

            byte[] data = readLimited(connection.getInputStream(), VIDEO_MAX_BYTES + 1);
            if (data.length == 0 || data.length > VIDEO_MAX_BYTES) {
                return null;
            }

            return new MediaData(data, mimeType);
        } catch (Exception ex) {
            Logger.printDebug(() -> "Video fetch failed");
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    /**
     * GIFs without a video of the host are sent as a still image. The first frame
     * of the GIF is enough for the decision.
     *
     * @return The first frame as JPEG bytes, or null.
     */
    @Nullable
    static byte[] fetchFirstFrame(String urlString) {
        HttpURLConnection connection = null;
        try {
            connection = open(urlString);
            byte[] raw = readLimited(connection.getInputStream(), VIDEO_MAX_BYTES);

            Bitmap bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.length, null);
            if (bitmap == null) {
                return null;
            }

            Bitmap scaled = scaleDown(bitmap);
            try {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, output);
                return output.toByteArray();
            } finally {
                if (scaled != bitmap) {
                    scaled.recycle();
                }
                bitmap.recycle();
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "GIF frame fetch failed");
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static Bitmap scaleDown(Bitmap bitmap) {
        int longest = Math.max(bitmap.getWidth(), bitmap.getHeight());
        if (longest <= IMAGE_MAX_EDGE) {
            return bitmap;
        }

        float scale = IMAGE_MAX_EDGE / (float) longest;
        Bitmap scaled = Bitmap.createScaledBitmap(
                bitmap, Math.round(bitmap.getWidth() * scale), Math.round(bitmap.getHeight() * scale), true);
        return scaled == null ? bitmap : scaled;
    }

    private static int sampleSize(int width, int height) {
        int longest = Math.max(width, height);
        int sample = 1;
        while (longest / (sample * 2) >= IMAGE_MAX_EDGE) {
            sample *= 2;
        }
        return sample;
    }

    private static boolean isImage(@Nullable String contentType) {
        if (contentType == null) return false;
        String type = contentType.toLowerCase(java.util.Locale.ROOT);
        // An animated GIF is decoded as its first frame, which is enough for the decision.
        return (type.startsWith("image/") || type.equals("application/octet-stream"))
                && !type.startsWith("image/svg");
    }

    private static long contentLength(HttpURLConnection connection) {
        long length = connection.getContentLengthLong();
        return length < 0 ? Long.MAX_VALUE : length;
    }

    private static HttpURLConnection open(String urlString) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new java.net.URL(urlString).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        connection.setInstanceFollowRedirects(true);

        int code = connection.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            connection.disconnect();
            throw new IOException("HTTP " + code);
        }
        return connection;
    }

    private static byte[] readLimited(InputStream stream, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = stream.read(buffer)) > 0) {
            if (output.size() + read > limit) {
                throw new IOException("Too large");
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    // endregion
}
