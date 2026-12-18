package rustcore;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Set;
import java.util.TreeSet;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

/** Finds code that mods have put into original classes. What such a class does is not what the original does any more. */
final class Foreign {
    /**
     * Mods that only make the same results faster, and this one with its test mod. Also Fabric API's NoiseChunk mixin (Fabric and
     * Forgified Fabric API): it only reads the climate sampler's seed at the end of the constructor and hands it to the sampler
     * cachedClimateSampler returns; no density value changes. Without it, every pack with Fabric API would keep terrain in Java.
     */
    private static final String[] SAME = {"rustcore.", "hordelab.", "com.ishland.c2me.", "me.jellysquid.mods.lithium.", "net.caffeinemc.mods.lithium.", "com.abdelaziz.canary.", "io.github.steveplays28.noisium.", "org.embeddedt.modernfix.",
        "net.fabricmc.fabric.mixin.biome.ChunkNoiseSamplerMixin", "toni.redirected.mixin."};

    private static final ClassValue<Set<String>> FOUND = new ClassValue<>() {
        @Override
        protected Set<String> computeValue(Class<?> type) {
            Set<String> found = new TreeSet<>();
            try {
                for (Method m : type.getDeclaredMethods()) if (foreign(m)) found.add(m.getAnnotation(MixinMerged.class).mixin());
            } catch (LinkageError e) {
                found.add("unreadable " + type.getName());
            }
            if (type.getSuperclass() != null && type.getSuperclass() != Object.class) found.addAll(get(type.getSuperclass()));
            for (Class<?> part : type.getInterfaces()) if (part.getName().startsWith("net.minecraft.")) found.addAll(get(part));
            if (!found.isEmpty()) RustCore.LOG.info("[ruby] {} is changed by {}", type.getName(), found);
            return found;
        }
    };

    private Foreign() {}

    private static boolean same(String mixin) {
        for (String start : SAME) if (mixin.startsWith(start)) return true;
        return false;
    }

    /** Like {@link #in}, but only counts code that must not run on several threads at once. */
    static boolean unsafe(Class<?> type, boolean onlyStatic) {
        Set<String> mixins = onlyStatic ? new TreeSet<>() : FOUND.get(type);
        try {
            // In ChunkStatusTasks (1.21; ChunkStatus in 1.20.1) the static methods are the steps themselves.
            if (onlyStatic) for (Method m : type.getDeclaredMethods()) if (Modifier.isStatic(m.getModifiers()) && foreign(m)) mixins.add(m.getAnnotation(MixinMerged.class).mixin());
        } catch (LinkageError e) {
            return true;
        }
        boolean found = false;
        for (String mixin : mixins) found |= Scan.problem(mixin) != null;
        return found;
    }

    private static boolean foreign(Method m) {
        MixinMerged merged = m.getAnnotation(MixinMerged.class);
        return merged != null && !same(merged.mixin()) && !m.isAnnotationPresent(Accessor.class) && !m.isAnnotationPresent(Invoker.class);
    }

    static boolean in(Class<?>... types) {
        boolean found = false;
        for (Class<?> type : types) found |= !FOUND.get(type).isEmpty();
        return found;
    }
}
