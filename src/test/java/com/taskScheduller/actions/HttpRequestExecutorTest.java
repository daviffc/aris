
package com.taskScheduller.actions;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpRequestExecutorTest {

    @Test
    void shouldRejectRequestsWhenDisabled() {
        HttpRequestExecutor executor =
                new HttpRequestExecutor(false, "example.com");

        assertThrows(
                IllegalStateException.class,
                () -> executor.execute(
                        Map.of("url", "https://example.com")
                )
        );
    }

    @Test
    void shouldRejectHttpUrls() {
        HttpRequestExecutor executor =
                new HttpRequestExecutor(true, "example.com");

        assertThrows(
                IllegalArgumentException.class,
                () -> executor.execute(
                        Map.of("url", "http://example.com")
                )
        );
    }

    @Test
    void shouldRejectUnknownHosts() {
        HttpRequestExecutor executor =
                new HttpRequestExecutor(true, "example.com");

        assertThrows(
                IllegalArgumentException.class,
                () -> executor.execute(
                        Map.of("url", "https://another-domain.com")
                )
        );
    }

    @Test
    void shouldRejectUrlWithoutHost() {
        HttpRequestExecutor executor = new HttpRequestExecutor(
                true,
                "example.com"
        );

        assertThrows(
                IllegalArgumentException.class,
                () -> executor.execute(
                        Map.of("url", "https:///path")
                )
        );
    }

    @Test
    void shouldRejectUnapprovedMethods() {
        HttpRequestExecutor executor =
                new HttpRequestExecutor(true, "example.com");

        assertThrows(
                IllegalArgumentException.class,
                () -> executor.execute(
                        Map.of(
                                "url", "https://example.com",
                                "method", "DELETE"
                        )
                )
        );
    }

    @Test
    void shouldRejectUserInfoInUrl() {
        HttpRequestExecutor executor =
                new HttpRequestExecutor(true, "example.com");

        assertThrows(
                IllegalArgumentException.class,
                () -> executor.execute(
                        Map.of(
                                "url",
                                "https://user:password@example.com"
                        )
                )
        );
    }

    @Test
    void shouldRejectPrivateResolvedAddressEvenWhenHostIsAllowed()
            throws Exception {
        AtomicBoolean dnsWasCalled = new AtomicBoolean(false);

        DnsResolver fakeResolver = new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host)
                    throws UnknownHostException {
                dnsWasCalled.set(true);

                return new InetAddress[]{
                        InetAddress.getByName("127.0.0.1")
                };
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };

        HttpRequestExecutor executor = new HttpRequestExecutor(
                true,
                "example.com",
                new PublicAddressDnsResolver(fakeResolver)
        );

        assertThrows(
                IOException.class,
                () -> executor.execute(
                        Map.of("url", "https://example.com")
                )
        );

        assertTrue(
                dnsWasCalled.get(),
                "The DNS resolver should have been called"
        );
    }

    private static final URI TARGET = URI.create("https://example.com/hooks");

    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @Test
    void requestOfATracedStep_carriesTheTraceparentHeader() {
        TraceHeaders current = setter -> setter.accept("traceparent", TRACEPARENT);

        ClassicHttpRequest request = HttpRequestExecutor.buildRequest(
                "POST", TARGET, Map.of("body", "{}"), "execution-1:step-1", current);

        assertEquals(TRACEPARENT, request.getFirstHeader("traceparent").getValue());
        assertEquals(
                "execution-1:step-1",
                request.getFirstHeader(HttpRequestExecutor.IDEMPOTENCY_KEY_HEADER).getValue()
        );
    }

    @Test
    void traceHeadersCannotReplaceTheIdempotencyKey() {
        TraceHeaders hostile = setter -> setter.accept(HttpRequestExecutor.IDEMPOTENCY_KEY_HEADER, "forged");

        ClassicHttpRequest request = HttpRequestExecutor.buildRequest(
                "GET", TARGET, Map.of(), "execution-1:step-1", hostile);

        assertEquals(1, request.getHeaders(HttpRequestExecutor.IDEMPOTENCY_KEY_HEADER).length);
        assertEquals(
                "execution-1:step-1",
                request.getFirstHeader(HttpRequestExecutor.IDEMPOTENCY_KEY_HEADER).getValue()
        );
    }

    @Test
    void withoutTracing_noTraceHeaderIsAdded() {
        ClassicHttpRequest request = HttpRequestExecutor.buildRequest(
                "GET", TARGET, Map.of(), "execution-1:step-1", TraceHeaders.of(null, null));

        assertNull(request.getFirstHeader("traceparent"));
    }

    @Test
    void requestOfAStep_carriesItsIdempotencyKey() {
        ClassicHttpRequest request = HttpRequestExecutor.buildRequest(
                "GET", TARGET, Map.of(), "execution-1:step-1");

        assertEquals(
                "execution-1:step-1",
                request.getFirstHeader(HttpRequestExecutor.IDEMPOTENCY_KEY_HEADER).getValue()
        );
    }

    @Test
    void requestWithoutAStepContext_hasNoIdempotencyKey() {
        ClassicHttpRequest request = HttpRequestExecutor.buildRequest(
                "HEAD", TARGET, Map.of(), null);

        assertEquals("HEAD", request.getMethod());
        assertNull(request.getFirstHeader(HttpRequestExecutor.IDEMPOTENCY_KEY_HEADER));
    }

    @Test
    void postSendsTheConfiguredBodyAsJsonByDefault() throws Exception {
        ClassicHttpRequest request = HttpRequestExecutor.buildRequest(
                "POST", TARGET, Map.of("body", "{\"invoice\":42}"), "execution-1:step-2");

        assertEquals("POST", request.getMethod());
        assertTrue(request.getEntity().getContentType().startsWith("application/json"));
        assertEquals("{\"invoice\":42}", EntityUtils.toString(request.getEntity()));
        assertEquals(
                "execution-1:step-2",
                request.getFirstHeader(HttpRequestExecutor.IDEMPOTENCY_KEY_HEADER).getValue()
        );
    }

    @Test
    void postRejectsBodiesAboveTheLimit() {
        String body = "x".repeat(HttpRequestExecutor.MAX_BODY_BYTES + 1);

        assertThrows(
                IllegalArgumentException.class,
                () -> HttpRequestExecutor.buildRequest("POST", TARGET, Map.of("body", body), null)
        );
    }

    @Test
    void postRejectsContentTypesOtherThanJsonAndText() {
        assertThrows(
                IllegalArgumentException.class,
                () -> HttpRequestExecutor.buildRequest(
                        "POST", TARGET, Map.of("contentType", "application/x-www-form-urlencoded"), null)
        );
    }
}
