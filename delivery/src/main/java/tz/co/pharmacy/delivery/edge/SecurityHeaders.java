package tz.co.pharmacy.delivery.edge;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Response headers that keep an API response from being sniffed, framed or cached: the API serves
 * JSON only, so its Content-Security-Policy allows nothing. Account routes are never cached.
 */
final class SecurityHeaders {

  private SecurityHeaders() {}

  static void apply(HttpServletRequest request, HttpServletResponse response) {
    apply(request, response, TrustedProxies.DEFAULT);
  }

  static void apply(
      HttpServletRequest request, HttpServletResponse response, TrustedProxies trusted) {
    response.setHeader("X-Content-Type-Options", "nosniff");
    response.setHeader("X-Frame-Options", "DENY");
    response.setHeader("Referrer-Policy", "no-referrer");
    response.setHeader(
        "Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'; base-uri 'none'");
    response.setHeader("Cross-Origin-Opener-Policy", "same-origin");
    response.setHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
    // HTTPS only from the first visit on (QA-OPS-5): the API may be reached on its own domain, not
    // only through the web app's proxy, which already sends it. Sent on HTTPS answers: the
    // connection's own, or a trusted proxy's X-Forwarded-Proto (#85); a browser ignores it over
    // plain HTTP (RFC 6797 §8.1).
    if (trusted.secure(request)) {
      response.setHeader("Strict-Transport-Security", "max-age=31536000; includeSubDomains");
    }
    if (EdgeFilter.path(request).startsWith(EdgeFilter.AUTH_PREFIX)
        || request.getHeader("Authorization") != null) {
      // A signed-in answer is the person's own data: no shared or browser cache keeps it.
      response.setHeader("Cache-Control", "no-store");
    }
  }
}
