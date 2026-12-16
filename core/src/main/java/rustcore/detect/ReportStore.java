package rustcore.detect;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Deduplicated local report writer and zip packager for {@code ruby-reports/}.
 * Each distinct (modId, class#method, exceptionType) writes one sanitized report file;
 * subsequent occurrences increment the counter in place.
 */
public final class ReportStore {
    private static final DateTimeFormatter ZIP_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private static final long REWRITE_THROTTLE_NS = 5_000_000_000L;

    public record IssueKey(String modId, String location, String exceptionType) {}

    public record EnvironmentInfo(
            String rubyVersion,
            String loaderName,
            String loaderVersion,
            String minecraftVersion,
            String osName,
            String osArch,
            String osVersion,
            int cpuCores,
            Map<String, String> rubyProperties,
            Map<String, String> mods
    ) {
        /** Collects JVM-level -Druby.* and -Drustcore.* properties, sorted and sanitized. */
        public static Map<String, String> collectRubyProperties() {
            Map<String, String> out = new TreeMap<>();
            for (String key : System.getProperties().stringPropertyNames()) {
                if (key.startsWith("ruby.") || key.startsWith("rustcore.")) {
                    String val = System.getProperty(key);
                    out.put(key, PrivacySanitizer.sanitize(val == null ? "" : val));
                }
            }
            return Collections.unmodifiableMap(out);
        }
    }

    public record RecordResult(boolean firstTime, long count, Path file) {}

    private static final class IssueRecord {
        final IssueKey key;
        final Path file;
        final Instant firstSeen;
        final String modId;
        final String jarName;
        final String location;
        final String exceptionType;
        final String sanitizedMessage;
        final List<String> sanitizedStack;
        final String regionLabel;
        final EnvironmentInfo env;
        final AtomicLong occurrences = new AtomicLong(0);
        volatile boolean laneAdded;
        volatile String laneName;
        volatile String laneReason;
        volatile long lastWriteNs;
        volatile boolean dirty;

        IssueRecord(IssueKey key, Path file, Instant firstSeen, StackClassifier.Finding f,
                    String regionLabel, boolean laneAdded, String laneName, String laneReason,
                    EnvironmentInfo env, Collection<String> extraSecrets) {
            this.key = key;
            this.file = file;
            this.firstSeen = firstSeen;
            this.modId = f.modId();
            this.jarName = PrivacySanitizer.sanitize(f.jarName(), extraSecrets);
            this.location = f.location();
            this.exceptionType = f.exceptionType();
            this.sanitizedMessage = PrivacySanitizer.sanitize(f.exceptionMessage() == null ? "" : f.exceptionMessage(), extraSecrets);
            List<String> frames = new ArrayList<>();
            if (f.stack() != null) {
                int limit = Math.min(f.stack().length, 64);
                for (int i = 0; i < limit; i++) {
                    frames.add(PrivacySanitizer.sanitize(f.stack()[i].toString(), extraSecrets));
                }
                if (f.stack().length > limit) {
                    frames.add("... " + (f.stack().length - limit) + " more");
                }
            }
            this.sanitizedStack = Collections.unmodifiableList(frames);
            this.regionLabel = PrivacySanitizer.sanitize(regionLabel == null ? "unknown" : regionLabel, extraSecrets);
            this.laneAdded = laneAdded;
            this.laneName = laneName;
            this.laneReason = laneReason;
            this.env = env;
        }
    }

    private final Path reportsDir;
    private final ConcurrentHashMap<IssueKey, IssueRecord> records = new ConcurrentHashMap<>();

    public ReportStore(Path reportsDir) {
        this.reportsDir = reportsDir;
    }

    public Path reportsDir() {
        return reportsDir;
    }

    public int uniqueIssueCount() {
        return records.size();
    }

    public RecordResult record(StackClassifier.Finding finding, String regionLabel,
                               boolean laneAdded, String laneName, String laneReason,
                               EnvironmentInfo env, Collection<String> extraSecrets) {
        IssueKey key = new IssueKey(finding.modId(), finding.location(), finding.exceptionType());
        boolean[] created = {false};
        IssueRecord rec = records.computeIfAbsent(key, k -> {
            created[0] = true;
            Path file = reportsDir.resolve(fileNameFor(k));
            return new IssueRecord(k, file, Instant.now(), finding, regionLabel, laneAdded, laneName, laneReason, env, extraSecrets);
        });
        long count = rec.occurrences.incrementAndGet();
        if (laneAdded && !rec.laneAdded) {
            rec.laneAdded = true;
            rec.laneName = laneName;
            rec.laneReason = laneReason;
            rec.dirty = true;
        }
        long now = System.nanoTime();
        // Always write on first 10 occurrences (keeps tests and initial occurrences immediately up to date),
        // then throttle rewrites to at most once every 5 seconds until flush().
        if (created[0] || count <= 10 || rec.dirty || (now - rec.lastWriteNs) >= REWRITE_THROTTLE_NS) {
            writeRecord(rec, now);
        } else {
            rec.dirty = true;
        }
        return new RecordResult(created[0], count, rec.file);
    }

    public void flush() {
        long now = System.nanoTime();
        for (IssueRecord rec : records.values()) {
            if (rec.dirty) writeRecord(rec, now);
        }
    }

    private void writeRecord(IssueRecord rec, long now) {
        synchronized (rec) {
            try {
                Files.createDirectories(reportsDir);
                String content = format(rec);
                Files.writeString(rec.file, content, StandardCharsets.UTF_8);
                rec.lastWriteNs = now;
                rec.dirty = false;
            } catch (IOException ignored) {
                // Disk errors must never crash a region tick.
            }
        }
    }

    static String fileNameFor(IssueKey key) {
        String mod = PrivacySanitizer.sanitizeFilename(key.modId());
        String loc = key.location();
        int dot = loc.lastIndexOf('.');
        String shortLoc = dot >= 0 ? loc.substring(dot + 1) : loc;
        String locPart = PrivacySanitizer.sanitizeFilename(shortLoc.replace('#', '_'));
        String ex = key.exceptionType();
        int exDot = ex.lastIndexOf('.');
        String shortEx = PrivacySanitizer.sanitizeFilename(exDot >= 0 ? ex.substring(exDot + 1) : ex);
        String hash = shortHash(key.modId() + "|" + key.location() + "|" + key.exceptionType());
        return mod + "-" + locPart + "-" + shortEx + "-" + hash + ".txt";
    }

    private static String shortHash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private static String format(IssueRecord r) {
        StringBuilder b = new StringBuilder(2048);
        b.append("# Ruby Runtime Compatibility Report\n");
        b.append("# Privacy notice: player names, UUIDs, IPs, coordinates, world names and local paths have been stripped.\n\n");

        b.append("[Issue]\n");
        b.append("Mod ID: ").append(r.modId).append('\n');
        b.append("Mod JAR: ").append(r.jarName).append('\n');
        b.append("Location: ").append(r.location).append('\n');
        b.append("Exception: ").append(r.exceptionType).append('\n');
        if (!r.sanitizedMessage.isEmpty()) {
            b.append("Message: ").append(r.sanitizedMessage).append('\n');
        }
        b.append("Region: ").append(r.regionLabel).append('\n');
        b.append("First Seen (UTC): ").append(r.firstSeen.toString()).append('\n');
        b.append("Occurrences: ").append(r.occurrences.get()).append('\n');
        b.append("Auto Lane Added: ").append(r.laneAdded ? "yes" : "no");
        if (r.laneAdded && r.laneName != null) {
            b.append(" (").append(r.laneName).append(')');
        } else if (r.laneReason != null && !r.laneReason.isEmpty()) {
            b.append(" (").append(r.laneReason).append(')');
        }
        b.append("\n\n");

        b.append("[Environment]\n");
        EnvironmentInfo e = r.env;
        if (e != null) {
            b.append("Ruby Version: ").append(nonNull(e.rubyVersion())).append('\n');
            b.append("Loader: ").append(nonNull(e.loaderName())).append(' ').append(nonNull(e.loaderVersion())).append('\n');
            b.append("Minecraft Version: ").append(nonNull(e.minecraftVersion())).append('\n');
            b.append("OS: ").append(PrivacySanitizer.sanitize(nonNull(e.osName())))
                    .append(" (").append(PrivacySanitizer.sanitize(nonNull(e.osArch())))
                    .append(", ").append(PrivacySanitizer.sanitize(nonNull(e.osVersion()))).append(")\n");
            b.append("CPU Cores: ").append(e.cpuCores()).append('\n');
        }
        b.append('\n');

        b.append("[Ruby Settings]\n");
        if (e == null || e.rubyProperties() == null || e.rubyProperties().isEmpty()) {
            b.append("(default)\n");
        } else {
            for (Map.Entry<String, String> p : new TreeMap<>(e.rubyProperties()).entrySet()) {
                b.append("-D").append(p.getKey()).append('=').append(PrivacySanitizer.sanitize(p.getValue())).append('\n');
            }
        }
        b.append('\n');

        b.append("[Stack Trace]\n");
        b.append(r.exceptionType);
        if (!r.sanitizedMessage.isEmpty()) b.append(": ").append(r.sanitizedMessage);
        b.append('\n');
        for (String frame : r.sanitizedStack) {
            b.append("\tat ").append(frame).append('\n');
        }
        b.append('\n');

        b.append("[Mods]\n");
        if (e == null || e.mods() == null || e.mods().isEmpty()) {
            b.append("(unavailable)\n");
        } else {
            for (Map.Entry<String, String> m : new TreeMap<>(e.mods()).entrySet()) {
                b.append(m.getKey()).append('=').append(nonNull(m.getValue())).append('\n');
            }
        }
        return b.toString();
    }

    private static String nonNull(String s) {
        return s == null || s.isEmpty() ? "unknown" : s;
    }

    /** Counts existing {@code .txt} report files in {@code dir}. */
    public static int countExistingReports(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return 0;
        try (Stream<Path> s = Files.list(dir)) {
            return (int) s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".txt")).count();
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * Packages all {@code .txt} reports in {@code dir} into a zip file inside {@code dir}.
     * Returns the created zip path, or {@code null} if there are no reports to package.
     */
    public static Path zipReports(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) return null;
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".txt"))
                    .sorted()
                    .toList();
        }
        if (files.isEmpty()) return null;
        String baseName = "ruby-reports-" + ZIP_TIME.format(Instant.now());
        Path zipPath = dir.resolve(baseName + ".zip");
        for (int i = 1; Files.exists(zipPath); i++) {
            zipPath = dir.resolve(baseName + "-" + i + ".zip");
        }
        try (OutputStream out = Files.newOutputStream(zipPath);
             ZipOutputStream zos = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            for (Path f : files) {
                zos.putNextEntry(new ZipEntry(f.getFileName().toString()));
                Files.copy(f, zos);
                zos.closeEntry();
            }
        }
        return zipPath;
    }
}
