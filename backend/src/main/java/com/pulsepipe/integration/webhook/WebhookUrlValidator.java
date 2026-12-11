package com.pulsepipe.integration.webhook;

import com.pulsepipe.config.PulsePipeProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Validates outbound webhook URLs against SSRF and unsafe-target rules.
 *
 * <p><strong>Connection-time SSRF protection:</strong> Save-time DNS checks alone cannot prevent
 * TOCTOU DNS rebinding or HTTP redirect SSRF. Therefore {@link #resolveAndValidateForConnection} is
 * invoked inside the HTTP client's {@code DnsResolver} at socket-connect time so the exact
 * validated {@link InetAddress} is pinned for the TCP connection, and HTTP redirects are disabled.
 */
@Component
public class WebhookUrlValidator {
    private static final int MAX_URL_LENGTH = 2048;

    private final boolean allowLocalTargets;
    private final DnsResolver dnsResolver;

    @Autowired
    public WebhookUrlValidator(PulsePipeProperties props) {
        this(props != null && props.webhook() != null && props.webhook().allowLocalTargets(), InetAddress::getAllByName);
    }

    public WebhookUrlValidator(boolean allowLocalTargets, DnsResolver dnsResolver) {
        this.allowLocalTargets = allowLocalTargets;
        this.dnsResolver = dnsResolver;
    }

    public ValidatedTarget validate(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("Webhook endpoint URL is required");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > MAX_URL_LENGTH) {
            throw new IllegalArgumentException("Webhook endpoint URL exceeds " + MAX_URL_LENGTH + " characters");
        }
        final URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Webhook endpoint URL is malformed", e);
        }
        if (uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Webhook endpoint URL must not contain a fragment");
        }
        if (uri.getRawUserInfo() != null || (uri.getRawAuthority() != null && uri.getRawAuthority().contains("@"))) {
            throw new IllegalArgumentException("Webhook endpoint URL must not contain embedded user credentials");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !("http".equals(scheme) && allowLocalTargets)) {
            throw new IllegalArgumentException("Webhook endpoint URL must use HTTPS");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Webhook endpoint URL must include a valid host");
        }
        String cleanHost = stripIpv6Brackets(host);
        int port = uri.getPort();
        if (port < -1 || port == 0 || port > 65535) {
            throw new IllegalArgumentException("Webhook endpoint URL has an invalid port");
        }

        final InetAddress[] resolved;
        try {
            resolved = dnsResolver.resolve(cleanHost);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("Webhook host could not be resolved: " + cleanHost, e);
        }
        if (resolved == null || resolved.length == 0) {
            throw new IllegalArgumentException("Webhook host resolved to no addresses: " + cleanHost);
        }

        boolean allLoopback = true;
        for (InetAddress addr : resolved) {
            validateAddress(cleanHost, addr);
            if (!addr.isLoopbackAddress()) {
                allLoopback = false;
            }
        }
        if ("http".equals(scheme) && !allLoopback) {
            throw new UnsafeWebhookTargetException("Plain HTTP is only permitted for local loopback targets when allow-local-targets is enabled");
        }
        return new ValidatedTarget(uri, List.of(resolved));
    }

    /**
     * Resolves and validates {@code host} at actual socket-connect time. Used by
     * {@code WebhookDestinationClient}'s {@code DnsResolver} so Apache HttpClient connects directly
     * to the validated addresses without performing a second unvalidated lookup.
     */
    public InetAddress[] resolveAndValidateForConnection(String host) throws UnknownHostException {
        if (host == null || host.isBlank()) {
            throw new UnsafeWebhookTargetException("Webhook host is empty");
        }
        String cleanHost = stripIpv6Brackets(host);
        InetAddress[] resolved = dnsResolver.resolve(cleanHost);
        if (resolved == null || resolved.length == 0) {
            throw new UnsafeWebhookTargetException("Webhook host resolved to no addresses: " + cleanHost);
        }
        for (InetAddress addr : resolved) {
            validateAddress(cleanHost, addr);
        }
        return resolved;
    }

    private void validateAddress(String host, InetAddress addr) {
        if (addr == null) {
            throw new UnsafeWebhookTargetException("Resolved address is null");
        }
        // Unwrap IPv4-mapped IPv6 addresses (::ffff:0:0/96) if represented as Inet6Address.
        if (addr instanceof Inet6Address inet6 && isIpv4MappedIpv6(inet6.getAddress())) {
            byte[] raw4 = Arrays.copyOfRange(inet6.getAddress(), 12, 16);
            try {
                validateAddress(host, InetAddress.getByAddress(raw4));
                return;
            } catch (UnknownHostException e) {
                throw new UnsafeWebhookTargetException("Invalid IPv4-mapped address", e);
            }
        }
        if (addr.isAnyLocalAddress()) {
            throw new UnsafeWebhookTargetException("Webhook host resolves to an unspecified address");
        }
        if (addr.isLinkLocalAddress()) {
            throw new UnsafeWebhookTargetException("Webhook host resolves to a restricted link-local/metadata address");
        }
        if (addr.isMulticastAddress()) {
            throw new UnsafeWebhookTargetException("Webhook host resolves to a multicast address");
        }
        if (addr.isLoopbackAddress()) {
            if (!allowLocalTargets || !isExplicitLoopbackHost(host)) {
                throw new UnsafeWebhookTargetException("Webhook host resolves to a loopback address");
            }
            return;
        }
        if (addr.isSiteLocalAddress()) {
            throw new UnsafeWebhookTargetException("Webhook host resolves to a private network address");
        }
        if (addr instanceof Inet4Address) {
            byte[] b = addr.getAddress();
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            // Carrier-grade NAT 100.64.0.0/10 and "this network" 0.0.0.0/8.
            if (b0 == 0 || (b0 == 100 && (b1 & 0xC0) == 64)) {
                throw new UnsafeWebhookTargetException("Webhook host resolves to a reserved non-public IPv4 range");
            }
            // Explicit safeguard for 169.254.0.0/16 (link-local / cloud metadata).
            if (b0 == 169 && b1 == 254) {
                throw new UnsafeWebhookTargetException("Webhook host resolves to a restricted metadata/link-local address");
            }
        } else if (addr instanceof Inet6Address) {
            byte[] b = addr.getAddress();
            int first = b[0] & 0xFF;
            // Unique Local IPv6 addresses fc00::/7.
            if ((first & 0xFE) == 0xFC) {
                throw new UnsafeWebhookTargetException("Webhook host resolves to a private IPv6 ULA address");
            }
        }
    }

    private static boolean isExplicitLoopbackHost(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        return "localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h);
    }

    private static boolean isIpv4MappedIpv6(byte[] b) {
        if (b.length != 16) {
            return false;
        }
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    @FunctionalInterface
    public interface DnsResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    public record ValidatedTarget(URI uri, List<InetAddress> resolvedAddresses) {
    }
}
