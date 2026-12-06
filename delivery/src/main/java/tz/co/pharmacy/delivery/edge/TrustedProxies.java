package tz.co.pharmacy.delivery.edge;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The proxies in front of the API whose forwarding headers are believed (QA-AUTH-10, QA-OPS-5):
 * {@code pharmacy.edge.trusted-proxies}, IP addresses and CIDR blocks separated by commas, or the
 * word {@code private} for every loopback, private (RFC 1918, IPv6 unique local), link-local and
 * shared (100.64.0.0/10) address. A request whose connection comes from anywhere else is taken as
 * it is: its {@code X-Real-IP}, {@code X-Forwarded-For} and {@code X-Forwarded-Proto} are ignored.
 *
 * <p>{@code pharmacy.edge.client-ip-header} names the header that carries the client's address:
 * {@code X-Real-IP} (Railway's edge writes it, replacing any copy a client sent) or {@code
 * X-Forwarded-For} (an AWS load balancer appends to it and passes X-Real-IP through untouched).
 *
 * <ul>
 *   <li>Railway (the default): {@code private} and {@code X-Real-IP}. Its edge and its private
 *       network (the web app passing {@code /api} on) reach the API from private addresses.
 *   <li>AWS behind an Application Load Balancer: the VPC's CIDR, or the ALB's subnets (such as
 *       {@code 10.20.0.0/16}), and {@code X-Forwarded-For}.
 * </ul>
 */
@Component
public class TrustedProxies {

  /** Every private address, as Railway reaches the API, reading X-Real-IP: the default. */
  public static final TrustedProxies DEFAULT = new TrustedProxies("private", ClientAddress.REAL_IP);

  private final boolean privateNetworks;
  private final List<Block> blocks;
  private final boolean realIp;

  public TrustedProxies(
      @Value("${pharmacy.edge.trusted-proxies:private}") String trusted,
      @Value("${pharmacy.edge.client-ip-header:X-Real-IP}") String clientIpHeader) {
    boolean any = false;
    List<Block> parsed = new ArrayList<>();
    for (String entry : (trusted == null ? "" : trusted).split(",")) {
      String value = entry.trim();
      if (value.isEmpty()) {
        continue;
      }
      if ("private".equalsIgnoreCase(value)) {
        any = true;
        continue;
      }
      parsed.add(Block.parse(value));
    }
    this.privateNetworks = any;
    this.blocks = List.copyOf(parsed);
    String header = clientIpHeader == null ? "" : clientIpHeader.trim().toLowerCase(Locale.ROOT);
    if (!header.equals("x-real-ip") && !header.equals("x-forwarded-for")) {
      throw new IllegalArgumentException(
          "pharmacy.edge.client-ip-header must be X-Real-IP or X-Forwarded-For, not "
              + clientIpHeader);
    }
    this.realIp = header.equals("x-real-ip");
  }

  /** Whether {@code address} (an IP literal) is one of the trusted proxies. */
  public boolean trusts(String address) {
    InetAddress parsed = ClientAddress.parse(address);
    if (parsed == null) {
      return false;
    }
    if (privateNetworks && ClientAddress.isPrivate(address)) {
      return true;
    }
    for (Block block : blocks) {
      if (block.contains(parsed)) {
        return true;
      }
    }
    return false;
  }

  /** Whether the client's address is read from X-Real-IP (else only from X-Forwarded-For). */
  boolean readsRealIp() {
    return realIp;
  }

  /**
   * Whether the request reached us over HTTPS: the connection itself, or a trusted proxy's {@code
   * X-Forwarded-Proto} (its first value, the scheme the client used with the first proxy).
   */
  public boolean secure(HttpServletRequest request) {
    if (request.isSecure()) {
      return true;
    }
    String proto = request.getHeader("X-Forwarded-Proto");
    if (proto == null || !trusts(request.getRemoteAddr())) {
      return false;
    }
    return proto.split(",")[0].trim().equalsIgnoreCase("https");
  }

  /** An address block: {@code 10.0.0.0/8}, {@code fd00::/8}, or one address. */
  private record Block(byte[] network, int prefix) {

    static Block parse(String value) {
      int slash = value.indexOf('/');
      String address = slash < 0 ? value : value.substring(0, slash);
      InetAddress parsed = ClientAddress.parse(address);
      if (parsed == null) {
        throw new IllegalArgumentException(
            "pharmacy.edge.trusted-proxies: not an IP address or CIDR block: " + value);
      }
      byte[] bytes = parsed.getAddress();
      int bits = bytes.length * 8;
      int prefix;
      try {
        prefix = slash < 0 ? bits : Integer.parseInt(value.substring(slash + 1).trim());
      } catch (NumberFormatException notANumber) {
        throw new IllegalArgumentException(
            "pharmacy.edge.trusted-proxies: not a CIDR block: " + value, notANumber);
      }
      if (prefix < 0 || prefix > bits) {
        throw new IllegalArgumentException(
            "pharmacy.edge.trusted-proxies: prefix out of range: " + value);
      }
      return new Block(bytes, prefix);
    }

    boolean contains(InetAddress address) {
      byte[] bytes = address.getAddress();
      if (bytes.length != network.length) {
        return false;
      }
      int whole = prefix / 8;
      for (int i = 0; i < whole; i++) {
        if (bytes[i] != network[i]) {
          return false;
        }
      }
      int rest = prefix % 8;
      if (rest == 0) {
        return true;
      }
      int mask = (0xff << (8 - rest)) & 0xff;
      return (bytes[whole] & mask) == (network[whole] & mask);
    }
  }
}
