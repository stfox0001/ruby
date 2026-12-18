package rustcore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** JNI entry points and native library loader; must never be relocated because JNI symbols bind to this class name. */
public final class NativeLib {
    private static final int ABI = 5;

    private NativeLib() {}

    public static native int abi();

    public static native int scan(long address, int length);

    public static native int boxes(long table, int capacity, int rows, long out, double minX, double minY, double minZ, double maxX, double maxY, double maxZ);

    public static native int path(long request, long states, int statesLength, long columns, int columnsLength, long out, long reads);

    public static native int pathRequestSize();

    /** The size of a request with the 1.21.1 path rules (Request1211 in path.rs). Missing in libraries from before them. */
    public static native int pathRequestSize1211();

    public static native long terrainLoad(long words, int length);

    /** Frees a program handle from terrainLoad once unused (0 is ignored). */
    public static native void terrainFree(long program);

    public static native double terrainAt(long program, int node, int x, int y, int z, int areaX, int areaZ, int areaSize);

    public static native int terrainHighest(long program, int node, int x, int z, int top, int bottom, int step, double limit, int areaX, int areaZ, int areaSize);

    public static native int terrainFill(long program, int node, long points, int count, int step, int areaX, int areaZ, int areaSize, long out);

    public static native int look(long batch, long states, int statesLength);

    public static native long lookAbi();

    /** Must match LOOK_ABI in native/src/look.rs. */
    public static final long LOOK_ABI = 0x4F52_4401L;

    private static boolean tried;
    private static String problem;
    private static String lookProblem = "ordered parallel is off";

    /** Loads the native library once and returns null on success, else the error reason. */
    public static synchronized String load() {
        if (!tried) {
            problem = tryLoad();
            if (rustcore.ordered.OrderedFlag.ON) lookProblem = problem != null ? problem : checkLook();
        }
        tried = true;
        return problem;
    }

    /** Loads the library and returns null if ordered look batches are supported, else the reason. */
    public static synchronized String lookProblem() {
        load();
        return lookProblem;
    }

    private static String checkLook() {
        try {
            long abi = lookAbi();
            return abi == LOOK_ABI ? null : "look ABI " + Long.toHexString(abi) + " instead of " + Long.toHexString(LOOK_ABI);
        } catch (LinkageError e) {
            return "no look in the library: " + e;
        }
    }

    /** Only deletes temp copies older than 10 minutes so concurrent servers are not disrupted. */
    private static void deleteOldCopies() {
        long before = System.currentTimeMillis() - 10 * 60_000L;
        try (var files = Files.newDirectoryStream(Path.of(System.getProperty("java.io.tmpdir")), "rustcore*" + LIB[1])) {
            for (Path file : files) {
                try {
                    if (Files.getLastModifiedTime(file).toMillis() > before) continue;
                    Files.delete(file);
                } catch (IOException e) {
                }
            }
        } catch (IOException | RuntimeException e) {
        }
    }

    private static final String[] LIB = lib();

    private static String[] lib() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(java.util.Locale.ROOT);
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64");
        if (os.startsWith("windows")) return new String[] {"/rustcore/rustcore.dll", ".dll"};
        if (os.startsWith("linux") && x64) return new String[] {"/rustcore/linux-x86_64/librustcore.so", ".so"};
        return new String[] {null, ".none"};
    }

    private static String tryLoad() {
        if (LIB[0] == null) return "no library for " + System.getProperty("os.name") + " " + System.getProperty("os.arch");
        try (InputStream in = NativeLib.class.getResourceAsStream(LIB[0])) {
            if (in == null) return "no library in the jar";
            deleteOldCopies();
            Path file = Files.createTempFile("rustcore", LIB[1]);
            file.toFile().deleteOnExit();
            Files.write(file, in.readAllBytes());
            System.load(file.toAbsolutePath().toString());
            return abi() == ABI ? null : "wrong library version";
        } catch (Exception | LinkageError e) {
            return e.toString();
        }
    }
}
