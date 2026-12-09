package com.ragworkbench.mcp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.regex.Pattern;

final class McpHttpSecurityFilter extends OncePerRequestFilter {
    private static final Pattern LOOPBACK_AUTHORITY =
            Pattern.compile("(?:127\\.0\\.0\\.1|localhost|\\[::1\\])(?::([0-9]{1,5}))?", Pattern.CASE_INSENSITIVE);
    private static final String TOKEN = "[!#$%&'*+.^_\u0060|~0-9a-z-]++";
    private static final String QUOTED = "\"(?:[^\"\\\\\\p{Cntrl}]|\\t|\\\\[\\t\\x20-\\x7e])*+\"";
    private static final Pattern JSON_MEDIA_TYPE = Pattern.compile(
            "[ \\t]*application/json(?:[ \\t]*;[ \\t]*" + TOKEN + "[ \\t]*=[ \\t]*(?:"
                    + TOKEN + "|" + QUOTED + "))*+[ \\t]*", Pattern.CASE_INSENSITIVE);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var hosts = request.getHeaders(HttpHeaders.HOST);
        var origins = request.getHeaders(HttpHeaders.ORIGIN);
        if (!hosts.hasMoreElements() || !loopback(hosts.nextElement()) || hosts.hasMoreElements()
                || (origins.hasMoreElements() && (!validOrigin(origins.nextElement()) || origins.hasMoreElements()))) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        if ("POST".equals(request.getMethod())) {
            var types = request.getHeaders(HttpHeaders.CONTENT_TYPE);
            if (!types.hasMoreElements() || !JSON_MEDIA_TYPE.matcher(types.nextElement()).matches() || types.hasMoreElements()) {
                response.setStatus(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE);
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private static boolean validOrigin(String origin) {
        try {
            var uri = URI.create(origin);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getRawUserInfo() == null && uri.getHost() != null && loopback(uri.getRawAuthority())
                    && uri.getRawPath().isEmpty() && uri.getRawQuery() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean loopback(String authority) {
        var match = LOOPBACK_AUTHORITY.matcher(authority);
        return match.matches() && (match.group(1) == null || Integer.parseInt(match.group(1)) <= 65_535);
    }
}
