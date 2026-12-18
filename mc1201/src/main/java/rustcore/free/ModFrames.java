package rustcore.free;

import java.lang.reflect.Method;
import java.net.URL;

/** Identifies the mod responsible for a stack trace or merged mixin method for diagnostics,
 * inspecting non-vanilla frames, MixinMerged annotations, and Fabric mixin method names. */
public final class ModFrames {
    private ModFrames() {}

    public static final String NONE = "Minecraft or the loader (no mod frame on the stack)";

    public static String of(StackTraceElement[] st) {
        for (StackTraceElement f : st) {
            String c = f.getClassName();
            String m = f.getMethodName();
            if (c.startsWith("rustcore.") || c.startsWith("java.") || c.startsWith("jdk.") || c.startsWith("sun.")) continue;
            if (m.indexOf('$') > 0) {
                String mixin = mixinOf(c, m);
                if (mixin != null) {
                    if (mixin.startsWith("rustcore.")) continue;
                    return "mixin " + mixin + jarOf(mixin) + " (merged into " + c + "." + m + ")";
                }
                String id = modIdIn(m);
                if (id != null) {
                    if (id.equals("ruby")) continue;
                    return "mod " + id + " (mixin code " + m + " merged into " + c + ")";
                }
            }
            if (skipped(c)) continue;
            String mod = f.getModuleName() == null ? "" : " (" + f.getModuleName() + (f.getModuleVersion() == null ? "" : "@" + f.getModuleVersion()) + ")";
            return "a mod" + mod + " at " + c + "." + m + jarOf(c);
        }
        return NONE;
    }

    /** Lists non-rustcore mixins merged into k whose method names contain all given words, or null. */
    public static String hooks(Class<?> k, String... words) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        try {
            for (Method m : k.getDeclaredMethods()) {
                String n = m.getName();
                if (n.indexOf('$') < 0) continue;
                String low = n.toLowerCase(java.util.Locale.ROOT);
                boolean all = true;
                for (String w : words) all &= low.contains(w);
                if (!all) continue;
                String mixin = mixinOf(k.getName(), n);
                if (mixin != null) {
                    if (!mixin.startsWith("rustcore.")) out.add("mixin " + mixin + jarOf(mixin));
                    continue;
                }
                String id = modIdIn(n);
                if (id != null && !id.equals("ruby")) out.add("mod " + id + " (" + n + ")");
            }
        } catch (Throwable ignored) {
        }
        return out.isEmpty() ? null : String.join("; ", out);
    }

    /** Lists non-rustcore mixins merged into k that look like entity add/spawn hooks, or null. */
    public static String addHooks(Class<?> k, Class<?> entity) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        try {
            for (Method m : k.getDeclaredMethods()) {
                String n = m.getName();
                if (n.indexOf('$') < 0) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length < 2 || !entity.isAssignableFrom(p[0]) || !p[p.length - 1].getName().contains("CallbackInfo")) continue;
                String low = n.toLowerCase(java.util.Locale.ROOT);
                if (!low.contains("add") && !low.contains("spawn")) continue;
                String mixin = mixinOf(k.getName(), n);
                if (mixin != null) {
                    if (!mixin.startsWith("rustcore.")) out.add("mixin " + mixin + jarOf(mixin));
                    continue;
                }
                String id = modIdIn(n);
                if (id != null && !id.equals("ruby")) out.add("mod " + id + " (" + n + ")");
            }
        } catch (Throwable ignored) {
        }
        return out.isEmpty() ? null : String.join("; ", out);
    }

    static boolean skipped(String c) {
        return c.startsWith("net.minecraft.") || c.startsWith("com.mojang.") || c.startsWith("org.spongepowered.") || c.startsWith("net.minecraftforge.")
            || c.startsWith("cpw.") || c.startsWith("net.fabricmc.") || c.startsWith("it.unimi.") || c.startsWith("com.google.") || c.startsWith("org.slf4j.")
            || c.startsWith("com.llamalad7.") || c.startsWith("net.neoforged.") || c.startsWith("org.apache.");
    }

    /** Returns the mixin class from a method's MixinMerged annotation, or null. */
    static String mixinOf(String cls, String method) {
        try {
            Class<?> k = Class.forName(cls, false, ModFrames.class.getClassLoader());
            for (Method m : k.getDeclaredMethods()) {
                if (!m.getName().equals(method)) continue;
                for (java.lang.annotation.Annotation a : m.getDeclaredAnnotations()) {
                    if (!a.annotationType().getName().endsWith(".MixinMerged")) continue;
                    Object v = a.annotationType().getMethod("mixin").invoke(a);
                    if (v instanceof String s && !s.isEmpty()) return s;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Extracts the mod ID from a Fabric Mixin decorated method name, or null. */
    static String modIdIn(String m) {
        String[] p = m.split("\\$");
        if (p.length >= 4 && (p[0].equals("handler") || p[0].equals("redirect") || p[0].equals("modify") || p[0].equals("localvar")
                || p[0].equals("constant") || p[0].startsWith("wrap"))) return p[2].isEmpty() ? null : p[2];
        if (p.length >= 3 && p[0].matches("md[0-9a-f]+")) return p[1].isEmpty() ? null : p[1];
        return null;
    }

    /** Returns " [file.jar]" for the jar containing cls, or "". */
    static String jarOf(String cls) {
        try {
            URL u = ModFrames.class.getClassLoader().getResource(cls.replace('.', '/') + ".class");
            if (u == null) return "";
            String s = u.toString();
            int bang = s.indexOf("!/");
            if (bang < 0) return "";
            s = s.substring(0, bang);
            int hash = s.indexOf('#');
            if (hash < 0) hash = s.indexOf("%23");
            if (hash >= 0) s = s.substring(0, hash);
            s = s.substring(s.lastIndexOf('/') + 1);
            return s.isEmpty() ? "" : " [" + s + "]";
        } catch (Throwable ignored) {
            return "";
        }
    }
}
