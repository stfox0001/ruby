package rustcore.detect;

import java.util.Collection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Strips personally identifiable information (PII) and local environment details from runtime compatibility reports:
 * local file paths (Windows/Unix/file://), UUIDs, IPv4/IPv6 addresses and ports, coordinates, world/level names, and player names.
 */
public final class PrivacySanitizer {
    private PrivacySanitizer() {}

    // file:///C:/Users/alice/... or file:/home/alice/...
    private static final Pattern FILE_URI = Pattern.compile("file:/{1,3}[^\\s\"'<>|)\\],;!]+");

    // Windows drive paths (C:\Users\..., D:/servers/...) and UNC paths (\\server\share\...)
    private static final Pattern WIN_PATH = Pattern.compile(
            "(?:[A-Za-z]:[/\\\\]|\\\\\\\\[A-Za-z0-9_.-]+\\\\)[^\\s\"'<>|)\\],;]+");

    // Common Unix absolute paths (/home/..., /Users/..., /root/..., /var/..., /opt/..., /srv/..., /tmp/..., /etc/..., /mnt/..., /media/...)
    private static final Pattern UNIX_PATH = Pattern.compile(
            "(?<![A-Za-z0-9_.$-])/(?:home|Users|root|var|opt|srv|tmp|etc|mnt|media|usr|Library|Volumes)/[^\\s\"'<>|)\\],;]+");

    // Standard 8-4-4-4-12 UUID
    private static final Pattern UUID_STD = Pattern.compile(
            "\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b");

    // Compact 32-hex UUID when labeled
    private static final Pattern UUID_COMPACT = Pattern.compile(
            "(?i)(uuid\\s*[=:]\\s*)[0-9a-fA-F]{32}\\b");

    // Bracketed IPv6 with optional :port, e.g. [2001:db8::1]:25565
    private static final Pattern IPV6_BRACKET = Pattern.compile(
            "\\[[0-9a-fA-F:]+(?:%[^\\]]+)?](?::\\d{1,5})?");

    // Unbracketed IPv6 (at least 2 colons with hex groups)
    private static final Pattern IPV6_PLAIN = Pattern.compile(
            "(?<![0-9a-fA-F:])(?:[0-9a-fA-F]{1,4}:){2,7}[0-9a-fA-F]{0,4}(?![0-9a-fA-F:])");

    // IPv4 with optional :port (each octet 0-255, exactly 4 octets so 1.20.1 is untouched)
    private static final Pattern IPV4 = Pattern.compile(
            "(?<![0-9.])(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?::\\d{1,5})?(?![0-9.])");

    // Explicit server-ip / server-port properties
    private static final Pattern SERVER_IP = Pattern.compile("(?i)(server[-_.]?ip\\s*[=:]\\s*)[^\\s,;]+");
    private static final Pattern SERVER_PORT = Pattern.compile("(?i)(server[-_.]?port\\s*[=:]\\s*)\\d+");

    // Coordinates: BlockPos{x=1, y=2, z=3}, x=1.5, y=64.0, z=-20.3, at (10, 64, -20)
    private static final Pattern BLOCK_POS = Pattern.compile(
            "BlockPos\\{x=-?\\d+,\\s*y=-?\\d+,\\s*z=-?\\d+}");
    private static final Pattern XYZ_EQ = Pattern.compile(
            "(?i)\\bx\\s*=\\s*-?\\d+(?:\\.\\d+)?\\s*,\\s*y\\s*=\\s*-?\\d+(?:\\.\\d+)?\\s*,\\s*z\\s*=\\s*-?\\d+(?:\\.\\d+)?");
    private static final Pattern AT_COORDS = Pattern.compile(
            "(?i)\\b(at|pos|position)\\s*\\(\\s*-?\\d+(?:\\.\\d+)?\\s*,\\s*-?\\d+(?:\\.\\d+)?\\s*,\\s*-?\\d+(?:\\.\\d+)?\\s*\\)");

    // World / level names
    private static final Pattern SERVER_LEVEL = Pattern.compile("ServerLevel\\[[^\\]]+]");
    private static final Pattern LEVEL_QUOTED = Pattern.compile("(?i)\\b(level|world)\\s*=\\s*(['\"])[^'\"]*\\2");

    // Player names in Minecraft entity/profile strings
    private static final Pattern SERVER_PLAYER = Pattern.compile("ServerPlayer\\['[^']+'/\\d+");
    private static final Pattern GAME_PROFILE = Pattern.compile("GameProfile\\{id=[^,]+,\\s*name='[^']+'");
    private static final Pattern PLAYER_QUOTED = Pattern.compile("(?i)\\b(Player\\s+)'[^']+'");
    private static final Pattern PLAYER_EQ = Pattern.compile("(?i)\\b(player\\s*[=:]\\s*)[A-Za-z0-9_]{3,16}\\b");

    public static String sanitize(String text) {
        return sanitize(text, null);
    }

    public static String sanitize(String text, Collection<String> extraSecrets) {
        if (text == null || text.isEmpty()) return text == null ? "" : text;
        String s = text;

        // Replace current user's home directory first (in case it's on a non-standard mount).
        String home = System.getProperty("user.home");
        if (home != null && home.length() >= 3) {
            s = s.replace(home, "<path>");
            String homeSlash = home.replace('\\', '/');
            if (!homeSlash.equals(home)) s = s.replace(homeSlash, "<path>");
        }

        // Replace explicit secrets (online player names, world name, etc.) before structural regexes.
        if (extraSecrets != null && !extraSecrets.isEmpty()) {
            for (String secret : extraSecrets) {
                if (secret == null || secret.length() < 3) continue;
                s = replaceLiteralIgnoreCaseWordSafe(s, secret, "<redacted>");
            }
        }

        s = FILE_URI.matcher(s).replaceAll("<path>");
        s = WIN_PATH.matcher(s).replaceAll("<path>");
        s = UNIX_PATH.matcher(s).replaceAll("<path>");

        s = SERVER_PLAYER.matcher(s).replaceAll("ServerPlayer['<player>'/<id>");
        s = GAME_PROFILE.matcher(s).replaceAll("GameProfile{id=<uuid>, name='<player>'");
        s = PLAYER_QUOTED.matcher(s).replaceAll("$1'<player>'");
        s = PLAYER_EQ.matcher(s).replaceAll("$1<player>");

        s = SERVER_LEVEL.matcher(s).replaceAll("ServerLevel[<world>]");
        s = LEVEL_QUOTED.matcher(s).replaceAll("$1=$2<world>$2");

        s = BLOCK_POS.matcher(s).replaceAll("BlockPos{<pos>}");
        s = XYZ_EQ.matcher(s).replaceAll("<pos>");
        s = AT_COORDS.matcher(s).replaceAll("$1 (<pos>)");

        s = UUID_STD.matcher(s).replaceAll("<uuid>");
        s = UUID_COMPACT.matcher(s).replaceAll("$1<uuid>");

        s = SERVER_IP.matcher(s).replaceAll("$1<ip>");
        s = SERVER_PORT.matcher(s).replaceAll("$1<port>");
        s = IPV6_BRACKET.matcher(s).replaceAll("<ip>");
        s = IPV4.matcher(s).replaceAll("<ip>");
        s = IPV6_PLAIN.matcher(s).replaceAll("<ip>");

        return s;
    }

    /** Replaces exact occurrences of secret when bounded by non-identifier characters, so class/method names are not damaged. */
    private static String replaceLiteralIgnoreCaseWordSafe(String text, String secret, String replacement) {
        Pattern p = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(secret) + "(?![A-Za-z0-9_])", Pattern.CASE_INSENSITIVE);
        return p.matcher(text).replaceAll(Matcher.quoteReplacement(replacement));
    }

    /** Produces a safe filename fragment containing only ASCII letters, digits, dashes and underscores. */
    public static String sanitizeFilename(String raw) {
        if (raw == null || raw.isEmpty()) return "unknown";
        String cleaned = raw.replaceAll("[^A-Za-z0-9._-]+", "_");
        while (cleaned.startsWith(".") || cleaned.startsWith("_") || cleaned.startsWith("-")) {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.length() > 48) cleaned = cleaned.substring(0, 48);
        return cleaned.isEmpty() ? "unknown" : cleaned;
    }
}
