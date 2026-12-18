package rustcore.detect;

import java.util.Collection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Removes local identifiers and environment details from runtime compatibility reports. */
public final class PrivacySanitizer {
    private PrivacySanitizer() {}

    private static final Pattern FILE_URI = Pattern.compile("file:/{1,3}[^\\s\"'<>|)\\],;!]+");

    private static final Pattern WIN_PATH = Pattern.compile(
            "(?:[A-Za-z]:[/\\\\]|\\\\\\\\[A-Za-z0-9_.-]+\\\\)[^\\s\"'<>|)\\],;]+");

    private static final Pattern UNIX_PATH = Pattern.compile(
            "(?<![A-Za-z0-9_.$-])/(?:home|Users|root|var|opt|srv|tmp|etc|mnt|media|usr|Library|Volumes)/[^\\s\"'<>|)\\],;]+");

    private static final Pattern UUID_STD = Pattern.compile(
            "\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b");

    private static final Pattern UUID_COMPACT = Pattern.compile(
            "(?i)(uuid\\s*[=:]\\s*)[0-9a-fA-F]{32}\\b");

    private static final Pattern IPV6_BRACKET = Pattern.compile(
            "\\[[0-9a-fA-F:]+(?:%[^\\]]+)?](?::\\d{1,5})?");

    private static final Pattern IPV6_PLAIN = Pattern.compile(
            "(?<![0-9a-fA-F:])(?:[0-9a-fA-F]{1,4}:){2,7}[0-9a-fA-F]{0,4}(?![0-9a-fA-F:])");

    private static final Pattern IPV4 = Pattern.compile(
            "(?<![0-9.])(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?::\\d{1,5})?(?![0-9.])");

    private static final Pattern SERVER_IP = Pattern.compile("(?i)(server[-_.]?ip\\s*[=:]\\s*)[^\\s,;]+");
    private static final Pattern SERVER_PORT = Pattern.compile("(?i)(server[-_.]?port\\s*[=:]\\s*)\\d+");

    private static final Pattern BLOCK_POS = Pattern.compile(
            "BlockPos\\{x=-?\\d+,\\s*y=-?\\d+,\\s*z=-?\\d+}");
    private static final Pattern XYZ_EQ = Pattern.compile(
            "(?i)\\bx\\s*=\\s*-?\\d+(?:\\.\\d+)?\\s*,\\s*y\\s*=\\s*-?\\d+(?:\\.\\d+)?\\s*,\\s*z\\s*=\\s*-?\\d+(?:\\.\\d+)?");
    private static final Pattern AT_COORDS = Pattern.compile(
            "(?i)\\b(at|pos|position)\\s*\\(\\s*-?\\d+(?:\\.\\d+)?\\s*,\\s*-?\\d+(?:\\.\\d+)?\\s*,\\s*-?\\d+(?:\\.\\d+)?\\s*\\)");

    private static final Pattern SERVER_LEVEL = Pattern.compile("ServerLevel\\[[^\\]]+]");
    private static final Pattern LEVEL_QUOTED = Pattern.compile("(?i)\\b(level|world)\\s*=\\s*(['\"])[^'\"]*\\2");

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

        // Replace user.home first in case it sits on a non-standard mount.
        String home = System.getProperty("user.home");
        if (home != null && home.length() >= 3) {
            s = s.replace(home, "<path>");
            String homeSlash = home.replace('\\', '/');
            if (!homeSlash.equals(home)) s = s.replace(homeSlash, "<path>");
        }

        // Replace explicit secrets (player/world names) before structural regexes.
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

    /** Word-bounded case-insensitive literal replacement so class/method names stay intact. */
    private static String replaceLiteralIgnoreCaseWordSafe(String text, String secret, String replacement) {
        Pattern p = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(secret) + "(?![A-Za-z0-9_])", Pattern.CASE_INSENSITIVE);
        return p.matcher(text).replaceAll(Matcher.quoteReplacement(replacement));
    }

    /** Produces a safe ASCII filename fragment (max 48 chars) or "unknown". */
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
