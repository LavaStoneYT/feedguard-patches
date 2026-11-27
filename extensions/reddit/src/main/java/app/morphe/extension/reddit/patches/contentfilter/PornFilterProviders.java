/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches.contentfilter;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import app.morphe.extension.shared.Logger;

/**
 * The decision model providers of the porn trigger filter. Both providers answer
 * a single yes/no "noul" question and return P(yes). Media is always sent as
 * base64 data, never as an URL.
 * <p>
 * Primary provider: {@code gemini-decision-1} for text and images.
 * Fallback provider for text and images, and the only provider for videos and GIFs:
 * Cloudflare Workers AI clef and clef-omni.
 */
public final class PornFilterProviders {
    /**
     * The question every component is asked.
     */
    private static final String QUESTION =
            "Could this be a porn trigger (explicit, nude or sexually suggestive)?";

    /**
     * Extra instructions that make the decision very strict while keeping it accurate.
     */
    private static final String INSTRUCTIONS =
            "Be very strict but accurate. Answer yes only if the content, in its full context, "
                    + "is explicit, nude or sexually suggestive. This includes mildly suggestive posing "
                    + "or framing that exists to arouse. Answer no for art, sports, news, fashion and "
                    + "medical or educational content that is not sexually suggestive.";

    private static final String GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/decisions";
    private static final String GEMINI_MODEL = "gemini-decision-1";
    private static final int GEMINI_TIMEOUT_MILLIS = 8000;

    private static final String CLOUDFLARE_URL = "https://api.cloudflare.com/client/v4/accounts/";
    private static final String CLEF_MODEL = "clef";
    private static final String CLEF_OMNI_MODEL = "clef-omni";
    private static final int CLOUDFLARE_TIMEOUT_MILLIS = 8000;

    /**
     * More components than this in a single clef call are not sent.
     */
    private static final int CLEF_MAX_IMAGES = 4;
    private static final int CLEF_OMNI_MAX_VIDEOS = 2;

    private PornFilterProviders() {
    }

    /**
     * Thrown when a provider call fails. The caller retries with backoff and then
     * fails closed by keeping the item hidden.
     */
    public static final class ProviderException extends Exception {
        public ProviderException(String message) {
            super(message);
        }

        ProviderException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * @param context The context of the post or comment: subreddit, title, body, flair, domain.
     * @return P(yes) of the text component, from Gemini with a clef fallback.
     */
    public static float askText(String context) throws ProviderException {
        String question = QUESTION + "\n\nContext:\n" + context;

        if (!SecureKeyStore.get(SecureKeyStore.GEMINI_API_KEY).isEmpty()) {
            try {
                return askGemini(question, null, null);
            } catch (Exception ex) {
                Logger.printDebug(() -> "Gemini text decision failed, falling back to clef");
            }
        }

        return askClefText(question);
    }

    /**
     * @param context  The context of the post or comment.
     * @param image    The image as decoded bytes.
     * @param mimeType The mime type of the image.
     * @return P(yes) of the image component, from Gemini with a clef fallback.
     */
    public static float askImage(String context, byte[] image, String mimeType) throws ProviderException {
        String question = QUESTION + "\n\nContext:\n" + context;

        if (!SecureKeyStore.get(SecureKeyStore.GEMINI_API_KEY).isEmpty()) {
            try {
                return askGemini(question, image, mimeType);
            } catch (Exception ex) {
                Logger.printDebug(() -> "Gemini image decision failed, falling back to clef");
            }
        }

        return askClefImages(question, List.of(toDataUrl(mimeType, image)));
    }

    /**
     * Videos and GIFs always go to clef-omni, which takes data URLs of MP4 or WebM videos.
     *
     * @param context  The context of the post or comment.
     * @param videos   The videos as decoded bytes, MP4 or WebM.
     * @param mimeType The mime type of the videos.
     * @return P(yes) of the video components, the maximum of every video.
     */
    public static float askVideos(String context, List<byte[]> videos, String mimeType) throws ProviderException {
        if (videos.isEmpty()) throw new ProviderException("No videos");

        String question = QUESTION + "\n\nContext:\n" + context;

        List<String> dataUrls = new ArrayList<>(Math.min(videos.size(), CLEF_OMNI_MAX_VIDEOS));
        for (int i = 0; i < videos.size() && i < CLEF_OMNI_MAX_VIDEOS; i++) {
            dataUrls.add(toDataUrl(mimeType, videos.get(i)));
        }

        return askClefOmni(question, dataUrls);
    }

    // region Gemini

    private static float askGemini(String question, byte[] image, String mimeType) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", GEMINI_MODEL);

        List<Object> input = new ArrayList<>();
        input.add(new JSONObject().put("type", "text").put("text", question));
        if (image != null) {
            input.add(new JSONObject()
                    .put("type", "image")
                    .put("data", Base64.encodeToString(image, Base64.NO_WRAP))
                    .put("mime_type", mimeType));
        }
        body.put("input", new JSONArray(input));
        body.put("questions", new JSONObject().put("q",
                new JSONObject().put("type", "noul").put("instructions", INSTRUCTIONS)));

        JSONObject response = post(GEMINI_URL, null, "x-goog-api-key",
                SecureKeyStore.get(SecureKeyStore.GEMINI_API_KEY), body, GEMINI_TIMEOUT_MILLIS);

        // A safety block or a refusal leaves the answer missing, which counts as P(yes) = 1.
        JSONObject answers = response.optJSONObject("answers");
        JSONObject answer = answers == null ? null : answers.optJSONObject("q");
        if (answer == null) return 1f;

        double noul = answer.optDouble("noul", Double.NaN);
        if (Double.isNaN(noul)) return 1f;
        return clamp((float) noul);
    }

    // endregion

    // region Cloudflare

    private static float askClefText(String question) throws ProviderException {
        JSONObject body = clefBody(CLEF_MODEL, question);
        try {
            body.put("state", new JSONObject().put("messages", new JSONArray()
                    .put(new JSONObject().put("role", "user").put("content", question))));
        } catch (JSONException ex) {
            throw new ProviderException("clef text body", ex);
        }

        return readClefAnswer(cloudflare(body, CLEF_MODEL));
    }

    private static float askClefImages(String question, List<String> dataUrls) throws ProviderException {
        if (dataUrls.isEmpty()) throw new ProviderException("No images");

        List<String> limited = dataUrls.size() > CLEF_MAX_IMAGES
                ? new ArrayList<>(dataUrls.subList(0, CLEF_MAX_IMAGES))
                : dataUrls;

        JSONObject body = clefBody(CLEF_MODEL, question);
        try {
            body.put("state", new JSONObject().put("messages", new JSONArray()));
            body.put("images", new JSONArray(limited));
        } catch (JSONException ex) {
            throw new ProviderException("clef image body", ex);
        }

        return readClefAnswer(cloudflare(body, CLEF_MODEL));
    }

    private static float askClefOmni(String question, List<String> dataUrls) throws ProviderException {
        JSONObject body = clefBody(CLEF_OMNI_MODEL, question);
        try {
            body.put("state", new JSONObject().put("messages", new JSONArray()));
            body.put("videos", new JSONArray(dataUrls));
        } catch (JSONException ex) {
            throw new ProviderException("clef omni body", ex);
        }

        return readClefAnswer(cloudflare(body, CLEF_OMNI_MODEL));
    }

    private static JSONObject clefBody(String model, String question) throws ProviderException {
        try {
            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("questions", new JSONObject().put("q",
                    new JSONObject().put("type", "noul").put("instructions", INSTRUCTIONS)));
            return body;
        } catch (JSONException ex) {
            throw new ProviderException("clef body", ex);
        }
    }

    private static JSONObject cloudflare(JSONObject body, String model) throws ProviderException {
        String account = SecureKeyStore.get(SecureKeyStore.CLOUDFLARE_ACCOUNT_ID);
        String token = SecureKeyStore.get(SecureKeyStore.CLOUDFLARE_API_TOKEN);
        if (account.isEmpty() || token.isEmpty()) {
            throw new ProviderException("Cloudflare keys are not set");
        }

        String url = CLOUDFLARE_URL + account + "/ai/run/@cf/cloudflare/" + model;
        return post(url, "Bearer " + token, null, null, body, CLOUDFLARE_TIMEOUT_MILLIS);
    }

    private static float readClefAnswer(JSONObject response) throws ProviderException {
        if (!response.optBoolean("success", false)) {
            throw new ProviderException("clef request was not successful");
        }

        JSONObject result = response.optJSONObject("result");
        JSONObject answers = result == null ? null : result.optJSONObject("answers");
        JSONObject answer = answers == null ? null : answers.optJSONObject("q");
        if (answer == null) throw new ProviderException("clef answer is missing");

        double noul = answer.optDouble("noul", Double.NaN);
        if (Double.isNaN(noul)) throw new ProviderException("clef noul is missing");
        return clamp((float) noul);
    }

    // endregion

    // region Shared

    /**
     * Result of a key test.
     */
    public static final class TestResult {
        /**
         * If the provider answered the question.
         */
        public final boolean ok;

        /**
         * The P(yes) of the benign test text, or NaN if the test failed.
         */
        public final float p;

        TestResult(boolean ok, float p) {
            this.ok = ok;
            this.p = p;
        }
    }

    /**
     * Tests the stored Gemini key with one benign text request.
     */
    public static TestResult testGeminiKey() {
        if (SecureKeyStore.get(SecureKeyStore.GEMINI_API_KEY).isEmpty()) {
            return new TestResult(false, Float.NaN);
        }

        try {
            return new TestResult(true, askGemini(
                    QUESTION + "\n\nContext:\nA test of a benign text: The sky is blue.", null, null));
        } catch (Exception ex) {
            return new TestResult(false, Float.NaN);
        }
    }

    /**
     * Tests the stored Cloudflare keys with one benign text request.
     */
    public static TestResult testCloudflareKeys() {
        if (SecureKeyStore.get(SecureKeyStore.CLOUDFLARE_ACCOUNT_ID).isEmpty()
                || SecureKeyStore.get(SecureKeyStore.CLOUDFLARE_API_TOKEN).isEmpty()) {
            return new TestResult(false, Float.NaN);
        }

        try {
            return new TestResult(true, askClefText(
                    QUESTION + "\n\nContext:\nA test of a benign text: The sky is blue."));
        } catch (Exception ex) {
            return new TestResult(false, Float.NaN);
        }
    }

    private static String toDataUrl(String mimeType, byte[] data) {
        return "data:" + mimeType + ";base64," + Base64.encodeToString(data, Base64.NO_WRAP);
    }

    private static JSONObject post(String urlString, String authorization, String headerName,
                                   String headerValue, JSONObject body, int timeoutMillis)
            throws ProviderException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(urlString).openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(timeoutMillis);
            connection.setReadTimeout(timeoutMillis);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");

            if (authorization != null) {
                connection.setRequestProperty("Authorization", authorization);
            }
            if (headerName != null && headerValue != null) {
                connection.setRequestProperty(headerName, headerValue);
            }

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(payload.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(payload);
            }

            int code = connection.getResponseCode();
            String response = readFully(code >= 200 && code < 300
                    ? connection.getInputStream()
                    : connection.getErrorStream());

            if (code == 429 || code >= 500) {
                throw new ProviderException("HTTP " + code);
            }
            if (code < 200 || code >= 300) {
                // A bad request or a forbidden key is a permanent failure for this provider.
                throw new ProviderException("HTTP " + code + ": " + response);
            }

            return new JSONObject(response);
        } catch (IOException | JSONException ex) {
            throw new ProviderException("Request failed", ex);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String readFully(InputStream stream) throws IOException {
        if (stream == null) return "";
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = stream.read(buffer)) > 0) {
            output.write(buffer, 0, read);
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    private static float clamp(float p) {
        return Math.max(0f, Math.min(1f, p));
    }

    // endregion
}
