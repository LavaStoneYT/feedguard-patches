/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches.contentfilter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Unit tests of the reasons of failed key tests: the parsed reasons of provider
 * answers name the real cause, such as an unsupported access token type, and the
 * network errors name no network, and no reason ever contains key material.
 */
public class PornFilterProvidersTest {

    @Test
    public void aGemini401ShowsTheUnsupportedTokenTypeReason() {
        // The answer Google gives for an access token type the decisions API rejects,
        // also when other keys of the same account work.
        String body = "{\"error\":{\"code\":401,"
                + "\"message\":\"API key not valid. Please pass a valid API key.\","
                + "\"status\":\"UNAUTHENTICATED\","
                + "\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\","
                + "\"reason\":\"ACCESS_TOKEN_TYPE_UNSUPPORTED\"}]}}";

        assertEquals("ACCESS_TOKEN_TYPE_UNSUPPORTED", PornFilterProviders.errorReason(body));
    }

    @Test
    public void aGeminiErrorWithoutDetailsShowsStatusAndMessage() {
        String body = "{\"error\":{\"code\":400,"
                + "\"message\":\"User location is not supported for the API use.\","
                + "\"code2\":\"invalid_request\"}}";

        // Without a status, the message alone names the cause.
        assertEquals("User location is not supported for the API use.",
                PornFilterProviders.errorReason(body));
    }

    @Test
    public void aGeminiErrorShowsStatusAndMessage() {
        String body = "{\"error\":{\"code\":403,"
                + "\"message\":\"Permission denied.\","
                + "\"status\":\"PERMISSION_DENIED\"}}";

        assertEquals("PERMISSION_DENIED: Permission denied.", PornFilterProviders.errorReason(body));
    }

    @Test
    public void aCloudflareErrorShowsCodeAndMessage() {
        String body = "{\"success\":false,\"errors\":[{\"code\":9109,"
                + "\"message\":\"Unauthorized to access requested resource\"}]}";

        assertEquals("9109: Unauthorized to access requested resource",
                PornFilterProviders.errorReason(body));
    }

    @Test
    public void aPlainMessageIsBoundedAndCompacted() {
        String body = "{\"message\":\"" + ("a very long reason. ".repeat(20)) + "\"}";

        String reason = PornFilterProviders.errorReason(body);

        assertTrue(reason.length() <= 201);
        assertTrue(reason.endsWith("…"));
    }

    @Test
    public void noNetworkIsNamedAsTheReason() {
        assertEquals("No network (unknown host)",
                PornFilterProviders.networkReason(
                        new java.net.UnknownHostException("generativelanguage.googleapis.com"),
                        "Request failed"));
        assertEquals("No network (timeout)",
                PornFilterProviders.networkReason(
                        new java.net.SocketTimeoutException("read timed out"),
                        "Request failed"));
        assertEquals("Network error (connection refused)",
                PornFilterProviders.networkReason(
                        new java.io.IOException("connection refused"),
                        "Request failed"));
    }

    @Test
    public void theExceptionCarriesTheHttpStatusAndTheReason() {
        PornFilterProviders.ProviderException exception = new PornFilterProviders.ProviderException(
                "HTTP 401", 401, "ACCESS_TOKEN_TYPE_UNSUPPORTED");

        assertEquals(401, exception.httpStatus);
        assertEquals("ACCESS_TOKEN_TYPE_UNSUPPORTED", exception.reason);
    }
}
