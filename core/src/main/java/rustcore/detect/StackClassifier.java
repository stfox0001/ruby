package rustcore.detect;

import java.util.ConcurrentModificationException;
import java.util.NoSuchElementException;

/** Classifies region-thread exceptions and attributes them to the first non-Minecraft/loader/Ruby stack frame. */
public final class StackClassifier {
    private StackClassifier() {}

    public record ModInfo(String modId, String jarName) {}

    public record Finding(
            String modId,
            String jarName,
            String className,
            String methodName,
            String exceptionType,
            String exceptionMessage,
            StackTraceElement[] stack,
            boolean mixinFrame
    ) {
        public String location() {
            return className + "#" + methodName;
        }
    }

    @FunctionalInterface
    public interface ModResolver {
        ModInfo resolve(String className, String hintModId);
    }

    public interface MixinResolver {
        String mixinClassOf(String targetClass, String methodName);

        String modIdInMethodName(String methodName);

        MixinResolver NONE = new MixinResolver() {
            @Override public String mixinClassOf(String targetClass, String methodName) { return null; }
            @Override public String modIdInMethodName(String methodName) { return null; }
        };
    }

    /** True for likely concurrency exceptions (excludes VM/linkage errors and rustcore IllegalStateExceptions). */
    public static boolean isConcurrencyError(Throwable t) {
        if (t == null) return false;
        for (Throwable c = t, prev = null; c != null && c != prev; prev = c, c = c.getCause()) {
            if (c instanceof VirtualMachineError || c instanceof LinkageError || c instanceof ThreadDeath) return false;
        }
        if (t instanceof ConcurrentModificationException
                || t instanceof ArrayIndexOutOfBoundsException
                || t instanceof IndexOutOfBoundsException
                || t instanceof NullPointerException
                || t instanceof NoSuchElementException
                || t instanceof NegativeArraySizeException
                || t instanceof ArrayStoreException
                || t instanceof ClassCastException) {
            return true;
        }
        if (t instanceof IllegalStateException) {
            StackTraceElement[] st = t.getStackTrace();
            if (st.length > 0 && st[0].getClassName().startsWith("rustcore.")) return false;
            return true;
        }
        return false;
    }

    /** Unwraps wrapper exceptions (e.g. ReportedException) to find the root concurrency exception. */
    public static Throwable unwrap(Throwable t) {
        if (t == null) return null;
        for (Throwable c = t, prev = null; c != null && c != prev; prev = c, c = c.getCause()) {
            if (c instanceof VirtualMachineError || c instanceof LinkageError || c instanceof ThreadDeath) return c;
            String name = c.getClass().getName();
            if (name.endsWith(".ReportedException") && c.getCause() != null) continue;
            if (isConcurrencyError(c)) return c;
        }
        return t;
    }

    public static boolean isSkippedClass(String className) {
        if (className == null || className.isEmpty()) return true;
        return className.startsWith("java.")
                || className.startsWith("javax.")
                || className.startsWith("jdk.")
                || className.startsWith("sun.")
                || className.startsWith("com.sun.")
                || className.startsWith("rustcore.")
                || className.startsWith("net.minecraft.")
                || className.startsWith("com.mojang.")
                || className.startsWith("net.minecraftforge.")
                || className.startsWith("cpw.")
                || className.startsWith("net.fabricmc.")
                || className.startsWith("net.neoforged.")
                || className.startsWith("org.spongepowered.")
                || className.startsWith("com.llamalad7.")
                || className.startsWith("it.unimi.")
                || className.startsWith("com.google.")
                || className.startsWith("org.slf4j.")
                || className.startsWith("org.apache.")
                || className.startsWith("io.netty.")
                || className.startsWith("org.lwjgl.")
                || className.startsWith("oshi.");
    }

    /** Finds the first mod frame on t's stack, falling back to "minecraft" at the top non-JDK frame. */
    public static Finding classify(Throwable t, ModResolver modResolver, MixinResolver mixinResolver) {
        Throwable root = unwrap(t);
        if (root == null) return null;
        StackTraceElement[] stack = root.getStackTrace();
        MixinResolver mr = mixinResolver != null ? mixinResolver : MixinResolver.NONE;

        for (StackTraceElement f : stack) {
            String cls = f.getClassName();
            String method = f.getMethodName();
            if (cls.startsWith("rustcore.") || cls.startsWith("java.") || cls.startsWith("javax.")
                    || cls.startsWith("jdk.") || cls.startsWith("sun.") || cls.startsWith("com.sun.")) {
                continue;
            }
            // Check mixin-merged methods inside Minecraft/loader classes first.
            if (method.indexOf('$') >= 0) {
                String mixinCls = mr.mixinClassOf(cls, method);
                if (mixinCls != null) {
                    if (mixinCls.startsWith("rustcore.")) continue;
                    ModInfo info = resolveSafe(modResolver, mixinCls, null);
                    return new Finding(info.modId(), info.jarName(), mixinCls, method,
                            root.getClass().getName(), root.getMessage(), stack, true);
                }
                String embeddedId = mr.modIdInMethodName(method);
                if (embeddedId != null) {
                    if ("ruby".equals(embeddedId) || "rustcore".equals(embeddedId)) continue;
                    ModInfo info = resolveSafe(modResolver, cls, embeddedId);
                    return new Finding(info.modId(), info.jarName(), cls, method,
                            root.getClass().getName(), root.getMessage(), stack, true);
                }
            }
            if (isSkippedClass(cls)) continue;
            ModInfo info = resolveSafe(modResolver, cls, null);
            return new Finding(info.modId(), info.jarName(), cls, method,
                    root.getClass().getName(), root.getMessage(), stack, false);
        }

        StackTraceElement fallback = null;
        for (StackTraceElement f : stack) {
            String cls = f.getClassName();
            if (!cls.startsWith("java.") && !cls.startsWith("jdk.") && !cls.startsWith("sun.")) {
                fallback = f;
                break;
            }
        }
        if (fallback == null && stack.length > 0) fallback = stack[0];
        String cls = fallback != null ? fallback.getClassName() : "unknown";
        String method = fallback != null ? fallback.getMethodName() : "unknown";
        return new Finding("minecraft", "minecraft", cls, method,
                root.getClass().getName(), root.getMessage(), stack, false);
    }

    private static ModInfo resolveSafe(ModResolver resolver, String className, String hintModId) {
        ModInfo info = null;
        if (resolver != null) {
            try {
                info = resolver.resolve(className, hintModId);
            } catch (RuntimeException ignored) {
            }
        }
        String modId = info != null && info.modId() != null && !info.modId().isBlank() ? info.modId() : hintModId;
        if (modId == null || modId.isBlank()) modId = guessModIdFromClass(className);
        String jar = info != null && info.jarName() != null && !info.jarName().isBlank() ? info.jarName() : "unknown";
        return new ModInfo(modId, jar);
    }

    /** Fallback mod ID guessed from package name when the loader cannot resolve a class. */
    public static String guessModIdFromClass(String className) {
        if (className == null || className.isEmpty()) return "unknown";
        String[] parts = className.split("\\.");
        if (parts.length >= 3 && (parts[0].equals("com") || parts[0].equals("net") || parts[0].equals("org")
                || parts[0].equals("io") || parts[0].equals("me") || parts[0].equals("dev") || parts[0].equals("de"))) {
            if (parts.length >= 4 && (parts[2].equals("mod") || parts[2].equals("mods") || parts[2].equals("mc"))) {
                return parts[1].toLowerCase(java.util.Locale.ROOT);
            }
            return parts[2].toLowerCase(java.util.Locale.ROOT);
        }
        if (parts.length >= 2) return parts[0].toLowerCase(java.util.Locale.ROOT);
        return "unknown";
    }
}
