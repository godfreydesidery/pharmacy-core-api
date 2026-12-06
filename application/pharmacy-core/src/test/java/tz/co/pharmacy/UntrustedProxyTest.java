package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;

/**
 * QA-AUTH-10 (#124) and QA-OPS-5 (#85) with the connection coming from an address that is not a
 * trusted proxy (here loopback, as on AWS where only the load balancer's subnets are trusted): the
 * client cannot name another address to escape the per-address limit, nor claim HTTPS.
 */
@TestPropertySource(
    properties = {
      "pharmacy.edge.auth-requests-per-minute=5",
      // TEST-NET-1 only: loopback, where the tests connect from, is not a trusted proxy.
      "pharmacy.edge.trusted-proxies=192.0.2.10/32, 2001:db8::/32",
      "pharmacy.edge.client-ip-header=X-Forwarded-For"
    })
class UntrustedProxyTest extends IntegrationTest {

  @Test
  @DisplayName(
      "QA-AUTH-10: from an untrusted peer, X-Real-IP and X-Forwarded-For are ignored: rotating them"
          + " does not escape the limit")
  void headersOfAnUntrustedPeerAreIgnored() {
    Api anonymous = api();
    String body = "{\"email\":\"nobody-untrusted@example.com\"}";
    int accepted = 0;
    boolean limited = false;
    for (int i = 1; i <= 10; i++) {
      Response reset =
          anonymous.post(
              "/api/v1/auth/password-reset",
              body,
              "X-Real-IP",
              "10.99." + i + ".7",
              "X-Forwarded-For",
              "203.0.113." + i);
      if (reset.status() == 202) {
        accepted++;
      } else {
        assertThat(reset.status()).isEqualTo(429);
        assertThat(reset.string("$.reason")).isEqualTo("too_many_requests");
        limited = true;
      }
    }
    // All ten count against the one connection's address: five a minute.
    assertThat(accepted).isLessThanOrEqualTo(5);
    assertThat(limited).isTrue();
  }

  @Test
  @DisplayName("QA-OPS-5 (#85): an untrusted peer's X-Forwarded-Proto does not make it HTTPS")
  void forwardedProtoOfAnUntrustedPeerIsIgnored() {
    Response api = api().get("/api/v1/auth/me", "X-Forwarded-Proto", "https");
    assertThat(api.header("Strict-Transport-Security")).isNull();
    assertThat(api.header("X-Content-Type-Options")).isEqualTo("nosniff");
  }
}
