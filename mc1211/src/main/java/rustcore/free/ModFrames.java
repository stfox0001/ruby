package rustcore.free;

import java.lang.reflect.Method;
import java.net.URL;

/**
 * Names the mod behind a call from a stack, for log lines that tell the user which mod did something (start-up check 4, a server task
 * that queues itself again). A mod's own class is the first frame outside Java, Minecraft, the loaders, Mixin and rustcore. A mixin's code
 * is merged into the Minecraft class it targets, so its frames carry that class's name: they are told by the merged method, through the
 * annotation Mixin puts on it (MixinMerged, the mixin class), or else by its name, which Fabric's Mixin decorates with the mod id
 * (handler$zbl000$modid$name, md1a2b3c$modid$lambda$...).
 */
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

    /**
     * check4-c2me: the mixins (not rustcore's) merged into a class whose merged method's name holds every one of words (lower case), as
     * "mixin X [jar]" joined by "; ", or null when none. Used when an add was taken away and nothing named the mod at that moment: the
     * mods whose code sits in the add are the candidates.
     */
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
            // a class that cannot be looked at names nobody
        }
        return out.isEmpty() ? null : String.join("; ", out);
    }

    /**
     * check4-c2me: the mods with code merged into k that looks like a hook on an entity add: a merged method whose first parameter is
     * an entity (or a subclass), whose last is a mixin callback info, and whose name has "add" or "spawn" in it. Candidates, as
     * hooks(...) gives them; null when none.
     */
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
            // a class that cannot be looked at names nobody
        }
        return out.isEmpty() ? null : String.join("; ", out);
    }

    static boolean skipped(String c) {
        return c.startsWith("net.minecraft.") || c.startsWith("com.mojang.") || c.startsWith("org.spongepowered.") || c.startsWith("net.minecraftforge.")
            || c.startsWith("cpw.") || c.startsWith("net.fabricmc.") || c.startsWith("it.unimi.") || c.startsWith("com.google.") || c.startsWith("org.slf4j.")
            || c.startsWith("com.llamalad7.") || c.startsWith("net.neoforged.") || c.startsWith("org.apache.");
    }

    /** The mixin class named by MixinMerged on the method, or null (no such method, not merged, or the class cannot be looked at). */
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
            // a class that cannot be loaded here says nothing
        }
        return null;
    }

    /** The mod id in a name Fabric's Mixin gave a merged method, or null. */
    static String modIdIn(String m) {
        String[] p = m.split("\\$");
        if (p.length >= 4 && (p[0].equals("handler") || p[0].equals("redirect") || p[0].equals("modify") || p[0].equals("localvar")
                || p[0].equals("constant") || p[0].startsWith("wrap"))) return p[2].isEmpty() ? null : p[2];
        if (p.length >= 3 && p[0].matches("md[0-9a-f]+")) return p[1].isEmpty() ? null : p[1];
        return null;
    }

    /** " [file.jar]" for the jar a class comes from, or "" if that cannot be told. */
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
