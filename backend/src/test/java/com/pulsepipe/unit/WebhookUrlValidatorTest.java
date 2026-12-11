package com.pulsepipe.unit;

import com.pulsepipe.integration.webhook.WebhookUrlValidator;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookUrlValidatorTest {
    private static WebhookUrlValidator strictValidator(Map<String, InetAddress[]> dns) {
        return new WebhookUrlValidator(false, host -> {
            InetAddress[] addrs = dns.get(host);
            if (addrs == null) {
                return new InetAddress[]{InetAddress.getByAddress(host, new byte[]{93, (byte) 184, (byte) 216, 34})};
            }
            return addrs;
        });
    }

    private static InetAddress addr(int a, int b, int c, int d) throws UnknownHostException {
        return InetAddress.getByAddress(new byte[]{(byte) a, (byte) b, (byte) c, (byte) d});
    }

    @Test
    void acceptsValidPublicHttpsUrl() throws Exception {
        WebhookUrlValidator validator = strictValidator(Map.of(
                "hooks.example.com", new InetAddress[]{addr(93, 184, 216, 34)}));
        WebhookUrlValidator.ValidatedTarget target = validator.validate("https://hooks.example.com/webhooks/pulsepipe");
        assertThat(target.uri().getHost()).isEqualTo("hooks.example.com");
        assertThat(target.resolvedAddresses()).hasSize(1);
    }

    @Test
    void rejectsUnsafeSchemesCredentialsAndFragments() throws Exception {
        WebhookUrlValidator validator = strictValidator(Map.of());
        assertThatThrownBy(() -> validator.validate("http://hooks.example.com/hook")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate("file:///etc/passwd")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate("ftp://hooks.example.com/a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate("https://user:pass@hooks.example.com/hook")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate("https://token@hooks.example.com/hook")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate("https://hooks.example.com/hook#frag")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validator.validate("")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsLoopbackPrivateLinkLocalMetadataAndMulticastAddresses() throws Exception {
        WebhookUrlValidator validator = strictValidator(Map.ofEntries(
                Map.entry("loopback.test", new InetAddress[]{addr(127, 0, 0, 1)}),
                Map.entry("loopback6.test", new InetAddress[]{InetAddress.getByName("::1")}),
                Map.entry("private10.test", new InetAddress[]{addr(10, 0, 0, 5)}),
                Map.entry("private172.test", new InetAddress[]{addr(172, 16, 1, 2)}),
                Map.entry("private192.test", new InetAddress[]{addr(192, 168, 1, 10)}),
                Map.entry("metadata.test", new InetAddress[]{addr(169, 254, 169, 254)}),
                Map.entry("linklocal6.test", new InetAddress[]{InetAddress.getByName("fe80::1")}),
                Map.entry("ula6.test", new InetAddress[]{InetAddress.getByName("fc00::1")}),
                Map.entry("cgnat.test", new InetAddress[]{addr(100, 64, 0, 1)}),
                Map.entry("unspecified.test", new InetAddress[]{addr(0, 0, 0, 0)}),
                Map.entry("multicast.test", new InetAddress[]{addr(224, 0, 0, 1)}),
                Map.entry("mixed.test", new InetAddress[]{addr(93, 184, 216, 34), addr(169, 254, 169, 254)})
        ));

        for (String host : new String[]{"loopback.test", "loopback6.test", "private10.test", "private172.test",
                "private192.test", "metadata.test", "linklocal6.test", "ula6.test", "cgnat.test",
                "unspecified.test", "multicast.test", "mixed.test"}) {
            assertThatThrownBy(() -> validator.validate("https://" + host + "/hook"))
                    .as("Expected rejection for " + host)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void allowsLocalLoopbackHttpOnlyWhenExplicitlyEnabledWhileStillBlockingMetadataAndPrivateIps() {
        WebhookUrlValidator devValidator = new WebhookUrlValidator(true, host -> switch (host) {
            case "localhost", "127.0.0.1" -> new InetAddress[]{addr(127, 0, 0, 1)};
            case "::1" -> new InetAddress[]{InetAddress.getByName("::1")};
            case "169.254.169.254" -> new InetAddress[]{addr(169, 254, 169, 254)};
            case "10.0.0.1" -> new InetAddress[]{addr(10, 0, 0, 1)};
            default -> new InetAddress[]{addr(93, 184, 216, 34)};
        });

        assertThat(devValidator.validate("http://localhost:9000/webhook").uri().getPort()).isEqualTo(9000);
        assertThat(devValidator.validate("http://127.0.0.1:9000/webhook").uri().getHost()).isEqualTo("127.0.0.1");
        assertThat(devValidator.validate("http://[::1]:9000/webhook").uri().getHost()).isEqualTo("[::1]");

        // Even in dev mode, public HTTP, metadata IPs, and private LAN IPs stay blocked.
        assertThatThrownBy(() -> devValidator.validate("http://hooks.example.com/webhook")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> devValidator.validate("http://169.254.169.254/latest/meta-data")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> devValidator.validate("https://10.0.0.1/internal")).isInstanceOf(IllegalArgumentException.class);
    }
}
