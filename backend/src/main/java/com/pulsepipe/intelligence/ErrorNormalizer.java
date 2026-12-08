package com.pulsepipe.intelligence;

import com.pulsepipe.util.Hashing;

import java.util.regex.Pattern;

/**
 * Collapses variable parts of error messages (ids, numbers, quoted values) so that messages that
 * differ only in data group together. Example:
 * "Timeout after 1503ms calling order 8f3c..." and "Timeout after 1499ms calling order 12ab..."
 * both normalise to "timeout after <n>ms calling order <id>".
 */
public final class ErrorNormalizer {
    private static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern HEX = Pattern.compile("\\b(0x)?[0-9a-fA-F]{12,}\\b");
    private static final Pattern QUOTED = Pattern.compile("'[^']*'|\"[^\"]*\"");
    private static final Pattern NUMBER = Pattern.compile("\\b\\d+(\\.\\d+)?");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private ErrorNormalizer() {
    }

    public static String normalize(String message) {
        if (message == null || message.isBlank()) {
            return "<empty>";
        }
        String s = UUID.matcher(message).replaceAll("<id>");
        s = HEX.matcher(s).replaceAll("<id>");
        s = QUOTED.matcher(s).replaceAll("<value>");
        s = NUMBER.matcher(s).replaceAll("<n>");
        s = SPACES.matcher(s).replaceAll(" ").trim().toLowerCase();
        return s.length() > 300 ? s.substring(0, 300) : s;
    }

    public static String fingerprint(String... parts) {
        return Hashing.sha256Hex(String.join("|", parts)).substring(0, 32);
    }
}
