package com.taskScheduller.actions;

import com.taskScheduller.domain.ActionContext;
import com.taskScheduller.domain.ActionExecutor;
import com.taskScheduller.domain.enums.ActionType;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpHead;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;

import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Runs {@code HTTP_REQUEST} steps: {@code GET}, {@code HEAD} or {@code POST} to an allowlisted HTTPS
 * host that resolves to a public address.
 *
 * <p>When it runs as part of an execution, every request carries an {@code Idempotency-Key} header
 * built from the execution id and the step id. A step can be sent more than once: it is retried after
 * a failure, and a scheduled run is executed again when its instance dies (at-least-once). The key is
 * the same in all those cases, so a receiver that stores it can apply the effect of a {@code POST}
 * once.
 *
 * <p>When tracing is on, the request also carries the W3C {@code traceparent} header of the step's
 * span (see {@link TraceHeaders}), so the receiver's spans join the execution's trace.
 */
@Component
public class HttpRequestExecutor implements ActionExecutor {

    static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    /** Largest {@code POST} body, in UTF-8 bytes. */
    static final int MAX_BODY_BYTES = 64 * 1024;

    private static final Set<String> BODY_CONTENT_TYPES = Set.of("application/json", "text/plain");

    private static final Logger log = LoggerFactory.getLogger(HttpRequestExecutor.class);

    private final boolean enabled;
    private final Set<String> allowedHosts;
    private final DnsResolver dnsResolver;
    private final TraceHeaders traceHeaders;

    public HttpRequestExecutor(boolean enabled, String hosts) {
        this(enabled, hosts, new PublicAddressDnsResolver(), TraceHeaders.NONE);
    }

    @Autowired
    public HttpRequestExecutor(
            @Value("${aris.http-actions.enabled:false}") boolean enabled,
            @Value("${aris.http-actions.allowed-hosts:}") String hosts,
            ObjectProvider<Tracer> tracer,
            ObjectProvider<Propagator> propagator) {
        this(enabled, hosts, new PublicAddressDnsResolver(),
                TraceHeaders.of(tracer.getIfAvailable(), propagator.getIfAvailable()));
    }

    HttpRequestExecutor(
            boolean enabled,
            String hosts,
            DnsResolver dnsResolver) {
        this(enabled, hosts, dnsResolver, TraceHeaders.NONE);
    }

    HttpRequestExecutor(
            boolean enabled,
            String hosts,
            DnsResolver dnsResolver,
            TraceHeaders traceHeaders) {
        this.enabled = enabled;
        this.allowedHosts = Arrays.stream(hosts.split(","))
                .map(String::trim)
                .map(host -> host.toLowerCase(Locale.ROOT))
                .filter(host -> !host.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        this.dnsResolver = dnsResolver;
        this.traceHeaders = traceHeaders;
    }

    @Override
    public ActionType supports() {
        return ActionType.HTTP_REQUEST;
    }

    @Override
    public void execute(Map<String, String> config) throws Exception {
        send(config, null);
    }

    @Override
    public void execute(ActionContext context, Map<String, String> config) throws Exception {
        send(config, context.idempotencyKey());
    }

    private void send(Map<String, String> config, String idempotencyKey) throws Exception {
        if (!enabled) {
            throw new IllegalStateException("HTTP actions are disabled");
        }

        String url = config.get("url");

        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException(
                    "HTTP action requires a URL"
            );
        }

        URI uri = URI.create(url);

        if (!"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)) {
            throw new IllegalArgumentException(
                    "Invalid HTTPS destination"
            );
        }

        String host = uri.getHost();

        host = host.toLowerCase(Locale.ROOT);

        if (!allowedHosts.contains(host)) {
            throw new IllegalArgumentException(
                    "Destination is not allowed"
            );
        }

        String method = config.getOrDefault("method", "GET")
                .trim()
                .toUpperCase(Locale.ROOT);

        ClassicHttpRequest request = buildRequest(method, uri, config, idempotencyKey, traceHeaders);

        ConnectionConfig connectionConfig = ConnectionConfig.custom()
                .setConnectTimeout(Timeout.ofSeconds(5))
                .build();

        PoolingHttpClientConnectionManager connectionManager =
                PoolingHttpClientConnectionManagerBuilder.create()
                        .setDnsResolver(dnsResolver)
                        .setDefaultConnectionConfig(connectionConfig)
                        .build();

        RequestConfig requestConfig = RequestConfig.custom()
                .setResponseTimeout(Timeout.ofSeconds(5))
                .setRedirectsEnabled(false)
                .build();

        try (CloseableHttpClient client = HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .build()) {

            try (ClassicHttpResponse response =
                         client.executeOpen(null, request, null)) {
                int responseCode = response.getCode();

                if (responseCode < 200 || responseCode >= 300) {
                    throw new IOException(
                            "HTTP request failed with status " + responseCode
                    );
                }

                log.info("[HTTP_REQUEST] {} {} -> {}", method, host, responseCode);
            }
        }
    }

    /**
     * Builds the request for one step. Package-private so tests can check method, headers and body
     * without a network call.
     */
    static ClassicHttpRequest buildRequest(
            String method,
            URI uri,
            Map<String, String> config,
            String idempotencyKey) {
        return buildRequest(method, uri, config, idempotencyKey, TraceHeaders.NONE);
    }

    /**
     * Same as {@link #buildRequest(String, URI, Map, String)}, plus the trace headers. They are written
     * first, so they can never replace the {@code Idempotency-Key}.
     */
    static ClassicHttpRequest buildRequest(
            String method,
            URI uri,
            Map<String, String> config,
            String idempotencyKey,
            TraceHeaders traceHeaders) {

        ClassicHttpRequest request = switch (method) {
            case "GET" -> new HttpGet(uri);
            case "HEAD" -> new HttpHead(uri);
            case "POST" -> {
                HttpPost post = new HttpPost(uri);
                post.setEntity(body(config));
                yield post;
            }
            default -> throw new IllegalArgumentException("Unsupported HTTP method");
        };

        traceHeaders.inject(request::setHeader);

        if (idempotencyKey != null) {
            request.setHeader(IDEMPOTENCY_KEY_HEADER, idempotencyKey);
        }

        return request;
    }

    private static StringEntity body(Map<String, String> config) {
        String body = config.getOrDefault("body", "");

        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_BODY_BYTES) {
            throw new IllegalArgumentException(
                    "HTTP body is larger than " + MAX_BODY_BYTES + " bytes"
            );
        }

        String mimeType = config.getOrDefault("contentType", "application/json")
                .trim()
                .toLowerCase(Locale.ROOT);

        if (!BODY_CONTENT_TYPES.contains(mimeType)) {
            throw new IllegalArgumentException(
                    "Unsupported content type; use application/json or text/plain"
            );
        }

        return new StringEntity(body, ContentType.create(mimeType, StandardCharsets.UTF_8));
    }
}
