package rustcore.free;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import rustcore.detect.DetectEngine;
import rustcore.detect.PrivacySanitizer;
import rustcore.detect.ReportStore;
import rustcore.detect.StackClassifier;
import static rustcore.free.ModelTest.check;

/**
 * Offline unit tests for item 28 (runtime concurrency detection, privacy sanitization,
 * report deduplication, mod mapping, auto-lane gating, zip packaging, and -Druby.detect=off).
 */
final class DetectTest {
    /** Fake mod work class (outside skipped packages, via a custom class name check in test). */
    private DetectTest() {}

    static void run() throws Exception {
        testPrivacySanitizer();
        testModMapping();
        testDeduplicationAndAutoLane();
        testLockstepAndLaneOff();
        testDetectOff();
    }

    private static void testPrivacySanitizer() {
        String raw = "Failed for ServerPlayer['AliceCraft'/42, l='ServerLevel[MySecretSMP]', x=123.5, y=64.0, z=-456.25] "
                + "uuid=550e8400-e29b-41d4-a716-446655440000 "
                + "at BlockPos{x=123, y=64, z=-456} "
                + "from 192.168.1.50:25565 and [2001:db8::1]:25565 "
                + "server-ip=203.0.113.9 server-port=25565 "
                + "win=C:\\Users\\Alice\\AppData\\Roaming\\.minecraft\\mods\\create.jar "
                + "unix=/home/bob/mc-server/world/level.dat "
                + "mac=/Users/charlie/Desktop/server.log "
                + "uri=file:///D:/servers/private/server.jar!/foo/Bar.class "
                + "mc=1.20.1 GameProfile{id=550e8400-e29b-41d4-a716-446655440000, name='BobPlayer'} "
                + "player=DaveAdmin level='HiddenWorld' SecretBuddy";

        String clean = PrivacySanitizer.sanitize(raw, List.of("SecretBuddy", "MySecretSMP"));

        check(!clean.contains("Alice"), "sanitizer strips Windows username and player name: " + clean);
        check(!clean.contains("BobPlayer") && !clean.contains("/home/bob"), "sanitizer strips Unix path and GameProfile name");
        check(!clean.contains("charlie"), "sanitizer strips macOS /Users path");
        check(!clean.contains("D:/servers"), "sanitizer strips file:/// URI path");
        check(!clean.contains("550e8400-e29b-41d4-a716-446655440000"), "sanitizer strips UUID");
        check(!clean.contains("192.168.1.50") && !clean.contains("203.0.113.9"), "sanitizer strips IPv4");
        check(!clean.contains("2001:db8::1"), "sanitizer strips IPv6");
        check(!clean.contains("25565"), "sanitizer strips server port");
        check(!clean.contains("123.5") && !clean.contains("-456"), "sanitizer strips coordinates");
        check(!clean.contains("MySecretSMP") && !clean.contains("HiddenWorld"), "sanitizer strips world names");
        check(!clean.contains("DaveAdmin") && !clean.contains("SecretBuddy"), "sanitizer strips player= and extraSecrets");
        check(clean.contains("<path>") && clean.contains("<uuid>") && clean.contains("<ip>")
                && clean.contains("<pos>") && clean.contains("<world>") && clean.contains("<player>"),
                "sanitizer inserts expected placeholders");
        check(clean.contains("mc=1.20.1"), "sanitizer preserves Minecraft version 1.20.1");
    }

    private static void testModMapping() {
        ConcurrentModificationException cme = new ConcurrentModificationException("concurrent map race");
        cme.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("java.util.HashMap$HashIterator", "nextNode", "HashMap.java", 1597),
                new StackTraceElement("java.util.HashMap$ValueIterator", "next", "HashMap.java", 1625),
                new StackTraceElement("com.simibubi.create.content.trains.graph.TrackGraph", "connectNodes", "TrackGraph.java", 396),
                new StackTraceElement("com.simibubi.create.content.trains.track.TrackPropagator", "onRailAdded", "TrackPropagator.java", 201),
                new StackTraceElement("net.minecraft.server.level.ServerLevel", "tickBlock", "ServerLevel.java", 680),
                new StackTraceElement("rustcore.free.RegionTick", "run", "RegionTick.java", 98)
        });

        StackClassifier.ModResolver resolver = (cls, hint) -> {
            if (cls.startsWith("com.simibubi.create.")) {
                return new StackClassifier.ModInfo("create", "create-1.20.1-6.0.8.jar");
            }
            if ("examplemod".equals(hint)) {
                return new StackClassifier.ModInfo("examplemod", "examplemod-1.0.jar");
            }
            return null;
        };

        StackClassifier.Finding f = StackClassifier.classify(cme, resolver, StackClassifier.MixinResolver.NONE);
        check(f != null, "classify finds Create frame");
        check("create".equals(f.modId()), "modId mapped to create, got " + f.modId());
        check("create-1.20.1-6.0.8.jar".equals(f.jarName()), "jarName mapped, got " + f.jarName());
        check("com.simibubi.create.content.trains.graph.TrackGraph#connectNodes".equals(f.location()),
                "location is TrackGraph#connectNodes, got " + f.location());
        check(StackClassifier.isConcurrencyError(cme), "CME is concurrency error");

        // Mixin frame in a net.minecraft class (Fabric style)
        NullPointerException npe = new NullPointerException("null in mixin");
        npe.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("net.minecraft.server.level.ServerLevel", "handler$zbl000$ruby$internal", "ServerLevel.java", 100),
                new StackTraceElement("net.minecraft.server.level.ServerLevel", "handler$zbl000$examplemod$onTick", "ServerLevel.java", 200),
                new StackTraceElement("rustcore.free.RegionTick", "run", "RegionTick.java", 98)
        });
        StackClassifier.MixinResolver mr = new StackClassifier.MixinResolver() {
            @Override public String mixinClassOf(String targetClass, String methodName) { return null; }
            @Override public String modIdInMethodName(String methodName) {
                String[] p = methodName.split("\\$");
                return p.length >= 4 ? p[2] : null;
            }
        };
        StackClassifier.Finding mf = StackClassifier.classify(npe, resolver, mr);
        check(mf != null && "examplemod".equals(mf.modId()) && mf.mixinFrame(),
                "mixin frame skips ruby and maps to examplemod, got " + mf);

        // VM Error and rustcore internal IllegalStateException are NOT concurrency errors
        check(!StackClassifier.isConcurrencyError(new OutOfMemoryError("oom")), "OOM is not concurrency error");
        IllegalStateException internal = new IllegalStateException("gate invariant");
        internal.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("rustcore.free.Gate", "beginTick", "Gate.java", 491)
        });
        check(!StackClassifier.isConcurrencyError(internal), "rustcore internal ISE is not concurrency error");
    }

    private static void testDeduplicationAndAutoLane() throws Exception {
        Path tempDir = Files.createTempDirectory("ruby-detect-test-");
        Path reportsDir = tempDir.resolve("ruby-reports");
        try {
            StackClassifier.ModResolver resolver = (cls, hint) -> new StackClassifier.ModInfo("create", "create-1.20.1-6.0.8.jar");
            DetectEngine engine = new DetectEngine(true, true, true, reportsDir, resolver, StackClassifier.MixinResolver.NONE);
            ReportStore.EnvironmentInfo env = sampleEnv();

            ConcurrentModificationException cme = new ConcurrentModificationException(
                    "Race for ServerPlayer['SecretPlayer'/7, l='ServerLevel[PrivateWorld]', x=10.0, y=64.0, z=-20.0] at C:\\Users\\Admin\\server\\world 10.20.30.40:25565");
            cme.setStackTrace(new StackTraceElement[] {
                    new StackTraceElement("java.util.HashMap$HashIterator", "nextNode", "HashMap.java", 1597),
                    new StackTraceElement("com.simibubi.create.content.trains.graph.TrackGraph", "connectNodes", "TrackGraph.java", 396),
                    new StackTraceElement("net.minecraft.server.level.ServerLevel", "tickBlock", "ServerLevel.java", 680)
            });

            // 1st occurrence (non-lockstep, tickerType = "create:track")
            DetectEngine.Outcome o1 = engine.onException(cme, "region 5 (blockTicks)", false, null, "create:track", false, env, List.of("SecretPlayer"));
            check(o1.handled() && o1.firstTime() && o1.laneAdded() && o1.absorbException(), "1st error handled, lane added, absorbed");
            check(o1.occurrences() == 1, "1st occurrence count == 1");
            check(engine.hasLanes() && engine.laneFor(null, "create:track") == o1.lane(), "dynamic lane bound to tickerType");
            check("lane detect-create".equals(o1.lane().name), "lane named after mod: " + o1.lane().name);

            // 2nd and 3rd occurrence of exact same (mod, location, exception): deduplicated to same file!
            DetectEngine.Outcome o2 = engine.onException(cme, "region 5 (blockTicks)", false, null, "create:track", false, env, List.of("SecretPlayer"));
            DetectEngine.Outcome o3 = engine.onException(cme, "region 5 (blockTicks)", false, null, "create:track", true, env, List.of("SecretPlayer"));
            check(!o2.firstTime() && o2.occurrences() == 2 && o2.reportFile().equals(o1.reportFile()), "2nd occurrence updates same file");
            check(!o3.firstTime() && o3.occurrences() == 3 && !o3.absorbException(), "3rd occurrence while already holding lane does not absorb");
            check(ReportStore.countExistingReports(reportsDir) == 1, "same issue writes only 1 report file");

            String content = Files.readString(o1.reportFile(), StandardCharsets.UTF_8);
            check(content.contains("Occurrences: 3"), "report file shows updated count 3");
            check(content.contains("Auto Lane Added: yes (lane detect-create)"), "report records auto lane");
            check(content.contains("Ruby Version: 0.1.0"), "report includes Ruby version");
            check(content.contains("Loader: forge 47.4.0"), "report includes loader and version");
            check(content.contains("Minecraft Version: 1.20.1"), "report includes MC version");
            check(content.contains("create=6.0.8"), "report includes mod list");
            check(!content.contains("SecretPlayer") && !content.contains("PrivateWorld")
                    && !content.contains("C:\\Users\\Admin") && !content.contains("10.20.30.40"),
                    "report file contains no PII");

            // Different exception type at same location -> writes a 2nd report
            ArrayIndexOutOfBoundsException aioobe = new ArrayIndexOutOfBoundsException("index 5");
            aioobe.setStackTrace(cme.getStackTrace());
            DetectEngine.Outcome o4 = engine.onException(aioobe, "region 5 (blockTicks)", false, null, "create:track", false, env, List.of());
            check(o4.handled() && o4.firstTime() && !o4.reportFile().equals(o1.reportFile()), "different exception writes separate report");
            check(ReportStore.countExistingReports(reportsDir) == 2, "two distinct issues -> 2 report files");

            // Zip packaging
            Path zip = ReportStore.zipReports(reportsDir);
            check(zip != null && Files.isRegularFile(zip) && zip.getFileName().toString().endsWith(".zip"), "zipReports creates zip");
            List<String> entries = new ArrayList<>();
            try (ZipFile zf = new ZipFile(zip.toFile())) {
                var en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    entries.add(ze.getName());
                }
            }
            check(entries.size() == 2 && entries.stream().allMatch(n -> n.endsWith(".txt")),
                    "zip contains exactly the 2 .txt reports, got " + entries);
        } finally {
            deleteTree(tempDir);
        }
    }

    private static void testLockstepAndLaneOff() throws Exception {
        Path tempDir = Files.createTempDirectory("ruby-detect-lockstep-");
        try {
            StackClassifier.ModResolver resolver = (cls, hint) -> new StackClassifier.ModInfo("somemod", "somemod-1.0.jar");
            ConcurrentModificationException cme = new ConcurrentModificationException("race");
            cme.setStackTrace(new StackTraceElement[] {
                    new StackTraceElement("com.example.somemod.SharedCache", "update", "SharedCache.java", 42)
            });

            // Lockstep = true: records report, NEVER adds lane
            Path lockstepDir = tempDir.resolve("lockstep");
            DetectEngine lockEngine = new DetectEngine(true, true, true, lockstepDir, resolver, StackClassifier.MixinResolver.NONE);
            DetectEngine.Outcome lo = lockEngine.onException(cme, "region 1", true, null, "somemod:tile", false, sampleEnv(), List.of());
            check(lo.handled() && !lo.laneAdded() && !lo.absorbException() && !lockEngine.hasLanes(),
                    "lockstep mode records report without adding lane");
            String lockText = Files.readString(lo.reportFile(), StandardCharsets.UTF_8);
            check(lockText.contains("Auto Lane Added: no (lockstep mode (report only))"), "lockstep reason in report");

            // -Druby.detect.lane=off: records report, NEVER adds lane
            Path laneOffDir = tempDir.resolve("lane-off");
            DetectEngine offLaneEngine = new DetectEngine(true, false, true, laneOffDir, resolver, StackClassifier.MixinResolver.NONE);
            DetectEngine.Outcome lfo = offLaneEngine.onException(cme, "region 1", false, null, "somemod:tile", false, sampleEnv(), List.of());
            check(lfo.handled() && !lfo.laneAdded() && !lfo.absorbException() && !offLaneEngine.hasLanes(),
                    "-Druby.detect.lane=off records report without adding lane");
            String lfoText = Files.readString(lfo.reportFile(), StandardCharsets.UTF_8);
            check(lfoText.contains("Auto Lane Added: no (disabled by -Druby.detect.lane=off)"), "lane=off reason in report");
        } finally {
            deleteTree(tempDir);
        }
    }

    private static void testDetectOff() throws Exception {
        Path tempDir = Files.createTempDirectory("ruby-detect-off-");
        Path reportsDir = tempDir.resolve("ruby-reports");
        try {
            DetectEngine engine = new DetectEngine(false, false, true, reportsDir,
                    (cls, hint) -> new StackClassifier.ModInfo("create", "create.jar"), StackClassifier.MixinResolver.NONE);
            ConcurrentModificationException cme = new ConcurrentModificationException("race");
            cme.setStackTrace(new StackTraceElement[] {
                    new StackTraceElement("com.simibubi.create.TrackGraph", "connectNodes", "TrackGraph.java", 10)
            });
            DetectEngine.Outcome out = engine.onException(cme, "region 1", false, null, "create:track", false, sampleEnv(), List.of());
            DetectEngine.Outcome audit = engine.onAudit("AuditDoubleTick", new Throwable("dup"), "region 1", sampleEnv(), List.of());
            check(!out.handled() && !out.laneAdded() && !out.absorbException(), "-Druby.detect=off ignores exceptions");
            check(!audit.handled(), "-Druby.detect=off ignores audits");
            check(!engine.hasLanes() && engine.store().uniqueIssueCount() == 0, "-Druby.detect=off keeps zero state");
            check(Files.notExists(reportsDir), "-Druby.detect=off does not create ruby-reports/");
        } finally {
            deleteTree(tempDir);
        }
    }

    private static ReportStore.EnvironmentInfo sampleEnv() {
        return new ReportStore.EnvironmentInfo(
                "0.1.0",
                "forge",
                "47.4.0",
                "1.20.1",
                "Windows 11",
                "amd64",
                "10.0",
                16,
                Map.of("ruby.regions", "free", "ruby.mode", "rust"),
                Map.of("create", "6.0.8", "minecraft", "1.20.1", "ruby", "0.1.0")
        );
    }

    private static void deleteTree(Path root) throws Exception {
        if (Files.notExists(root)) return;
        try (var s = Files.walk(root)) {
            for (Path p : s.sorted((a, b) -> b.compareTo(a)).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
