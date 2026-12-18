package com.ragworkbench.ingest;

import com.ragworkbench.config.UrlSubdocProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * SSRF-hardened HTTPS fetcher for PDF 1-level URL sub-documents (default OFF).
 * Enforces {@code https://}, explicit domain allowlist, private/loopback/link-local IP blocking
 * on EVERY redirect hop (max 3), response byte cap, timeout, and content-type allowlist.
 */
@Component
public class SafeUrlFetcher {
    private static final int MAX_REDIRECTS = 3;
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s<>\"'\\])}>，。；！？]+", Pattern.CASE_INSENSITIVE);

    public record HttpReply(int statusCode, String contentType, String location, byte[] body) {}
    public record FetchedResource(String finalUrl, String contentType, String ext, byte[] bytes) {}

    @FunctionalInterface
    public interface Transport {
        HttpReply get(URI uri, long timeoutMs, long maxBytes) throws IOException, InterruptedException;
    }

    private final UrlSubdocProperties properties;
    private final Function<String, List<InetAddress>> dnsResolver;
    private final Transport transport;

    @Autowired
    public SafeUrlFetcher(UrlSubdocProperties properties) {
        this(properties, SafeUrlFetcher::defaultDns, SafeUrlFetcher::defaultGet);
    }

    public SafeUrlFetcher(UrlSubdocProperties properties,
                          Function<String, List<InetAddress>> dnsResolver,
                          Transport transport) {
        this.properties = properties == null ? UrlSubdocProperties.disabled() : properties;
        this.dnsResolver = dnsResolver;
        this.transport = transport;
    }

    public UrlSubdocProperties properties() {
        return properties;
    }

    public static List<String> extractUrls(Collection<String> texts, int limit) {
        var found = new LinkedHashSet<String>();
        for (String text : texts) {
            if (text == null || text.isBlank()) continue;
            var m = URL_PATTERN.matcher(text);
            while (m.find()) {
                String url = m.group().replaceAll("[.,;:!?)]+$", "");
                found.add(url);
                if (found.size() >= limit) return List.copyOf(found);
            }
        }
        return List.copyOf(found);
    }

    public FetchedResource fetch(String rawUrl) throws IOException {
        if (!properties.enabled()) {
            throw new IOException("URL_SUBDOC_DISABLED");
        }
        URI current = parseAndValidate(rawUrl);
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpReply reply;
            try {
                reply = transport.get(current, properties.timeoutMs(), properties.maxBytes());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("URL_FETCH_INTERRUPTED", e);
            }
            if (reply.statusCode() >= 300 && reply.statusCode() < 400 && reply.location() != null && !reply.location().isBlank()) {
                if (hop == MAX_REDIRECTS) {
                    throw new IOException("URL_TOO_MANY_REDIRECTS");
                }
                URI next = current.resolve(reply.location().strip());
                current = parseAndValidate(next.toString());
                continue;
            }
            if (reply.statusCode() < 200 || reply.statusCode() >= 300) {
                throw new IOException("URL_HTTP_STATUS_" + reply.statusCode());
            }
            byte[] body = reply.body() == null ? new byte[0] : reply.body();
            if (body.length > properties.maxBytes()) {
                throw new IOException("URL_RESPONSE_TOO_LARGE");
            }
            String mime = normalizeMime(reply.contentType());
            if (!isAllowedContentType(mime)) {
                throw new IOException("URL_DISALLOWED_CONTENT_TYPE:" + mime);
            }
            String ext = extForMime(mime);
            return new FetchedResource(current.toString(), mime, ext, body);
        }
        throw new IOException("URL_TOO_MANY_REDIRECTS");
    }

    URI parseAndValidate(String rawUrl) throws IOException {
        URI uri;
        try {
            uri = URI.create(rawUrl.strip());
        } catch (IllegalArgumentException e) {
            throw new IOException("URL_INVALID", e);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IOException("URL_SCHEME_NOT_HTTPS");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IOException("URL_MISSING_HOST");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if (!isDomainAllowed(lowerHost)) {
            throw new IOException("URL_DOMAIN_NOT_ALLOWED:" + lowerHost);
        }
        List<InetAddress> addrs = dnsResolver.apply(lowerHost);
        if (addrs == null || addrs.isEmpty()) {
            throw new IOException("URL_DNS_FAILED:" + lowerHost);
        }
        for (InetAddress addr : addrs) {
            if (isBlockedAddress(addr)) {
                throw new IOException("URL_SSRF_BLOCKED:" + addr.getHostAddress());
            }
        }
        return uri;
    }

    private boolean isDomainAllowed(String host) {
        if (properties.allowedDomains().isEmpty()) return false;
        for (String allowed : properties.allowedDomains()) {
            if (allowed == null || allowed.isBlank()) continue;
            String norm = allowed.strip().toLowerCase(Locale.ROOT);
            if (host.equals(norm) || host.endsWith("." + norm)) return true;
        }
        return false;
    }

    private boolean isAllowedContentType(String mime) {
        for (String allowed : properties.allowedContentTypes()) {
            if (allowed != null && mime.equalsIgnoreCase(allowed.strip())) return true;
        }
        return false;
    }

    private static String normalizeMime(String header) {
        if (header == null) return "";
        int semi = header.indexOf(';');
        return (semi >= 0 ? header.substring(0, semi) : header).strip().toLowerCase(Locale.ROOT);
    }

    private static String extForMime(String mime) {
        return switch (mime) {
            case "application/pdf" -> "pdf";
            case "text/markdown" -> "md";
            default -> "txt";
        };
    }

    public static boolean isBlockedAddress(InetAddress addr) {
        if (addr == null) return true;
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (raw.length == 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            // 100.64.0.0/10 (CGNAT) and 169.254.0.0/16 (link-local / cloud metadata)
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
            if (b0 == 169 && b1 == 254) return true;
            if (b0 == 0 || b0 == 127 || b0 == 10) return true;
            if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
            if (b0 == 192 && b1 == 168) return true;
        } else if (raw.length == 16) {
            int b0 = raw[0] & 0xFF;
            // fc00::/7 unique local IPv6
            if ((b0 & 0xFE) == 0xFC) return true;
        }
        return false;
    }

    private static List<InetAddress> defaultDns(String host) {
        try {
            return List.of(InetAddress.getAllByName(host));
        } catch (UnknownHostException e) {
            return List.of();
        }
    }

    private static HttpReply defaultGet(URI uri, long timeoutMs, long maxBytes) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(timeoutMs))
                .GET()
                .build();
        HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        String ct = resp.headers().firstValue("Content-Type").orElse("");
        String loc = resp.headers().firstValue("Location").orElse(null);
        try (InputStream in = resp.body()) {
            var out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) throw new IOException("URL_RESPONSE_TOO_LARGE");
                out.write(buf, 0, n);
            }
            return new HttpReply(resp.statusCode(), ct, loc, out.toByteArray());
        }
    }
}
