package tz.co.pharmacy.modules.notifications.providers;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tz.co.pharmacy.modules.notifications.ports.outbound.PublicHosts;

/**
 * Where a pharmacy's (or the platform's) own SMTP server may be (adversarial review INT-2). A
 * pharmacy admin types the host, so the server must never be made to reach its own private network
 * (SSRF) nor be used as a port scanner through "Send test":
 *
 * <ul>
 *   <li>the host must be a public name or address, every address it resolves to public: the webhook
 *       targets' rules ({@link PublicHosts}), checked when the provider is saved and again before
 *       every send (a name can be re-pointed later);
 *   <li>the port must be one mail is submitted on: 25, 465, 587, 2525 or 2587;
 *   <li>the connection is always encrypted: implicit TLS on 465, STARTTLS required on every other
 *       port, with the server's certificate and name checked, so no password ever crosses in plain
 *       text.
 * </ul>
 *
 * <p>Hosts listed in {@code pharmacy.notifications.smtp.allowed-hosts} (empty by default; for local
 * development and the test suite only) skip the host and port rules, never the TLS one.
 *
 * <p>Hosts listed in {@code pharmacy.notifications.smtp.plaintext-hosts} (empty by default) may
 * also be reached without TLS, and only when the provider has no username, so no password crosses
 * in plain text: a local mail catcher such as Mailpit (QA-WORLD-3). It is honoured in the {@code
 * local} and {@code sim} profiles only; set in any other profile, the application refuses to start,
 * and a plain-text host must be an allowed host too.
 */
@Component
public class SmtpRules {

  public static final Set<Integer> PORTS = Set.of(25, 465, 587, 2525, 2587);

  /** The port of implicit TLS (SMTPS); every other port must upgrade with STARTTLS. */
  public static final int IMPLICIT_TLS_PORT = 465;

  /** Why a host or port was refused: a stable reason and the words for the admin. */
  public record Refused(String reason, String field, String problem) {}

  private final PublicHosts hosts;
  private final Set<String> allowedHosts;
  private final Set<String> plaintextHosts;

  SmtpRules(PublicHosts hosts, List<String> allowedHosts) {
    this(hosts, allowedHosts, List.of(), false);
  }

  @Autowired
  SmtpRules(
      PublicHosts hosts,
      @Value("${pharmacy.notifications.smtp.allowed-hosts:}") List<String> allowedHosts,
      @Value("${pharmacy.notifications.smtp.plaintext-hosts:}") List<String> plaintextHosts,
      Environment environment) {
    this(
        hosts,
        allowedHosts,
        plaintextHosts,
        environment.matchesProfiles("local") || environment.matchesProfiles("sim"));
  }

  SmtpRules(
      PublicHosts hosts,
      List<String> allowedHosts,
      List<String> plaintextHosts,
      boolean localProfile) {
    this.hosts = hosts;
    this.allowedHosts = normalised(allowedHosts);
    this.plaintextHosts = normalised(plaintextHosts);
    if (!this.plaintextHosts.isEmpty() && !localProfile) {
      throw new IllegalStateException(
          "pharmacy.notifications.smtp.plaintext-hosts is for the local and sim profiles only;"
              + " remove it (mail must be encrypted everywhere else).");
    }
    if (!this.allowedHosts.containsAll(this.plaintextHosts)) {
      throw new IllegalStateException(
          "Every host in pharmacy.notifications.smtp.plaintext-hosts must also be in"
              + " pharmacy.notifications.smtp.allowed-hosts.");
    }
  }

  private static Set<String> normalised(List<String> list) {
    return list == null
        ? Set.of()
        : list.stream()
            .map(host -> host.trim().toLowerCase(Locale.ROOT))
            .filter(host -> !host.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
  }

  /**
   * The JavaMail properties of a connection to {@code host}: as {@link #connection(int, boolean)},
   * except a plain-text host of the local and sim profiles without a login, reached as is.
   */
  public Properties connectionTo(String host, int port, boolean authenticate) {
    if (!authenticate && plaintextHosts.contains(normalHost(host))) {
      Properties props = new Properties();
      props.put("mail.smtp.auth", "false");
      props.put("mail.smtp.starttls.enable", "false");
      props.put("mail.smtp.connectiontimeout", "10000");
      props.put("mail.smtp.timeout", "10000");
      props.put("mail.smtp.writetimeout", "10000");
      return props;
    }
    return connection(port, authenticate);
  }

  /** The host as stored: trimmed, lower case. */
  public static String normalHost(String host) {
    return host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
  }

  /** Why the server may not send through {@code host}:{@code port}, or empty when it may. */
  public Optional<Refused> check(String rawHost, int port) {
    String host = normalHost(rawHost);
    if (!host.matches("[a-z0-9.-]+|\\[?[0-9a-f:.]+]?")) {
      return Optional.of(
          new Refused(
              "smtp_host_not_allowed",
              "settings.host",
              "Enter the mail server's name only, such as smtp.example.com (no scheme, port or"
                  + " path)."));
    }
    if (allowedHosts.contains(host)) {
      return Optional.empty();
    }
    if (!PORTS.contains(port)) {
      return Optional.of(
          new Refused(
              "smtp_port_not_allowed",
              "settings.port",
              "Mail is sent on port 587 (STARTTLS) or 465 (TLS); 25, 2525 and 2587 are also"
                  + " accepted. Port "
                  + port
                  + " is not."));
    }
    return hosts
        .problem(host)
        .map(problem -> new Refused("smtp_host_not_allowed", "settings.host", problem));
  }

  /**
   * The JavaMail properties of a connection: implicit TLS on 465, STARTTLS required elsewhere, the
   * server's identity checked, and 10 second time limits.
   */
  public static Properties connection(int port, boolean authenticate) {
    Properties props = new Properties();
    props.put("mail.smtp.auth", String.valueOf(authenticate));
    if (port == IMPLICIT_TLS_PORT) {
      props.put("mail.smtp.ssl.enable", "true");
    } else {
      props.put("mail.smtp.starttls.enable", "true");
      props.put("mail.smtp.starttls.required", "true");
    }
    props.put("mail.smtp.ssl.checkserveridentity", "true");
    props.put("mail.smtp.connectiontimeout", "10000");
    props.put("mail.smtp.timeout", "10000");
    props.put("mail.smtp.writetimeout", "10000");
    return props;
  }
}
