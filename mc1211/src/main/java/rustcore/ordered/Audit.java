package rustcore.ordered;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;
import rustcore.RustCore;
import rustcore.ShadowBudget;

/**
 * audit mode comparisons for slab and C2 (plan 9.3): the original result is always the one returned. Also the scanner gates of
 * kinds COLLIDERS and SLAB: a foreign mixin that touches one of the methods a kind relies on turns that kind off. Owner: part A.
 *
 * <p>Policy (plan 9.3): a slab mismatch cannot happen by construction, so one turns {@link Slab#off} for the whole run and is
 * logged loudly; a C2 mismatch turns {@link Colliders#off}. With -Druby.ordered=audit every hit is compared; with on, one hit
 * in 256 is compared when {@link ShadowBudget} allows it (the comparison runs the original and returns its result, so it can never
 * change anything either).
 */
public final class Audit {
    private static final ShadowBudget BUDGET = new ShadowBudget("ordered");
    public static final AtomicLong slabCompared = new AtomicLong(), slabWrong = new AtomicLong();
    public static final AtomicLong collidersCompared = new AtomicLong(), collidersWrong = new AtomicLong();

    private Audit() {}

    /**
     * Whether this hit is compared with the original: always in audit, 1 in 256 within the shadow budget in on. {@code count} is a
     * use count the caller keeps where only one thread writes it (a slab, a PayModel), so no shared counter is written per hit.
     */
    public static boolean compare(int count) {
        if (OrderedFlag.AUDIT) return true;
        return (count & 255) == 0 && BUDGET.allow();
    }

    /** A slab answer next to the original one; returns the original. */
    public static BlockState state(BlockState slab, BlockState real, int x, int y, int z, String where) {
        slabCompared.incrementAndGet();
        if (slab != real) slabWrong(where + " block at " + x + " " + y + " " + z + ": slab " + slab + ", chunk " + real);
        return real;
    }

    public static FluidState fluid(FluidState slab, FluidState real, int x, int y, int z, String where) {
        slabCompared.incrementAndGet();
        if (slab != real) slabWrong(where + " fluid at " + x + " " + y + " " + z + ": slab " + slab + ", chunk " + real);
        return real;
    }

    private static void slabWrong(String what) {
        if (slabWrong.incrementAndGet() <= 20) RustCore.LOG.error("[ruby] ordered slab MISMATCH, slabs are off for this run: {}", what, new Throwable("where"));
        Slab.off = true;
    }

    /** C2 said "nothing can collide" and the original found something. */
    public static void collidersWrong(String what) {
        if (collidersWrong.incrementAndGet() <= 20) RustCore.LOG.error("[ruby] ordered colliders MISMATCH, C2 is off for this run: {}", what);
        Colliders.off = true;
    }

    public static void collidersCompared() {
        collidersCompared.incrementAndGet();
    }

    public static String report() {
        return String.format("ordered audit: slab %d compared %d wrong%s, colliders %d compared %d wrong%s", slabCompared.get(), slabWrong.get(), Slab.off ? " (off)" : "",
            collidersCompared.get(), collidersWrong.get(), Colliders.off ? " (off)" : "");
    }

    // ----- scanner gates -----

    /** Mixins of these packages only make the same results faster or are rustcore itself; anything else changes what a kind assumes. */
    private static final String[] OWN = {"rustcore."};

    /**
     * The foreign mixins merged into these classes (and their game superclasses) that name any of the given methods (Mojang, SRG or
     * intermediary names) in their annotations or overwrite one of them. Mixins whose class cannot be read count as touching.
     */
    public static Set<String> foreign(Class<?>[] types, String... names) {
        Set<String> found = new TreeSet<>();
        Set<String> wanted = Set.of(names);
        for (Class<?> type : types) {
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                Method[] methods;
                try {
                    methods = c.getDeclaredMethods();
                } catch (LinkageError e) {
                    found.add("unreadable " + c.getName());
                    continue;
                }
                for (Method m : methods) {
                    MixinMerged merged = m.getAnnotation(MixinMerged.class);
                    if (merged == null || own(merged.mixin()) || reviewed(c.getClassLoader(), merged.mixin()) || m.isAnnotationPresent(Accessor.class) || m.isAnnotationPresent(Invoker.class)) continue;
                    if (wanted.contains(m.getName()) || touches(c.getClassLoader(), merged.mixin(), wanted)) found.add(merged.mixin());
                }
                if (!c.getName().startsWith("net.minecraft.")) break;
            }
        }
        return found;
    }

    /**
     * Foreign mixin classes that were read and found to give the same results as the methods they change, for every use a kind
     * makes of them, by exact class: the SHA-256 of the class file as the jar holds it. Any other version of the class is foreign
     * again. Reviewed (javap of the jar classes):
     * <ul>
     * <li>world.inline_block_access (Lithium 0.11.4 to 0.27.0, Radium 0.12.4 Forge, Canary 0.3.3 Forge): @Overwrite of
     * LevelChunk.getBlockState(BlockPos) and getFluidState(int, int, int), and of Level.getBlockState. Same section index, same
     * hasOnlyAir test, same AIR / EMPTY / VOID_AIR answers; the debug-level branch is gone, and slabs are never used in a debug
     * level. Level.getBlockState gets the chunk with Level.getChunk(int, int) as vanilla does (before the height test, which slab
     * reads never pass). The getFluidState change of the Level mixin is a redirect that calls the same isOutsideBuildHeight.
     * <li>Lithium 0.11.4 entity.collisions.fluid.EntityMixin: a cancellable inject at the head of updateMovementInFluid that skips
     * the cell loop when no section of the box can hold a fluid. When the loop runs it is vanilla, with the slab read in it; the
     * slab read stays equal to Level.getFluidState either way.
     * </ul>
     */
    private static final java.util.Map<String, String> REVIEWED = java.util.Map.of(
        "me.jellysquid.mods.lithium.mixin.world.inline_block_access.WorldChunkMixin",
        "778be7cf82d1d1b05457a5b7084e26fd1dcbf88a19a71ef2c6d0e4ffcb7f8e31 69661db89a896140cb06fbc6cb9378cc0238aba840b74f17f1829c571ba9a295 6a9bf171cb463371b1c6f7772cf94fc4ac27eb8baee53792ad5888db0fab2252",
        "me.jellysquid.mods.lithium.mixin.world.inline_block_access.WorldMixin",
        "d663bde1b2a2358783d8554fed4556ca23db192844d6e02801087a37f15ed806 b96644487e50d1a4df507c16419de7f353fbf334d61be19162cbc961da5b154e 6b1d1e54f39604e331fe137a352aa24b91747b91788a3ebe851fb58581151a04",
        // The same two under the name Lithium has since 0.14 (1.21.1 Fabric, 1.21.1 NeoForge, 26.4 both loaders).
        "net.caffeinemc.mods.lithium.mixin.world.inline_block_access.LevelChunkMixin",
        "3210e074a4421395355ae4b1b0101a0520f5b000ccda0d3812e8ca6b5ee54a7c c9fab91892a7c1b2674d86257af20b12abc427aa02bf9b98586efa2fe2470711 067b87c94c534fc72241d652c41412b09e62fbe9e3bae2216ff9a629e9127425",
        "net.caffeinemc.mods.lithium.mixin.world.inline_block_access.LevelMixin",
        "0896e343dc49f0eca5b305ba1b374129730cb140da2190d3cfff8b8f71fbc5a0 6336fc45c88da467bb88750b56fce726beac2b01ca4e144c8b8c05e754c54104 c5ed862ec6145e130ee1d09595c5f80a7143599727ef7591eb31e36554df463c c9a597cfdf5c4c9fcf0f1c9b6d35c47a5c36d0878d09246f9900d6c0185b47e2",
        "me.jellysquid.mods.lithium.mixin.entity.collisions.fluid.EntityMixin",
        "37a1a28f4c0ff89f420745f19bdb78766a23183d7fe4ef7079287049bc597970",
        "com.abdelaziz.canary.mixin.world.inline_block_access.LevelChunkMixin",
        "72e753a8914e82195afe1e2764f7961285a2a1db21b724e89981d8ee21148d9c",
        "com.abdelaziz.canary.mixin.world.inline_block_access.LevelMixin",
        "c8e26ccd6a390907c7cfbd6599b92804782b18cbff55ecfcfeaa4d65593f4bc9");
    private static final java.util.Map<String, Boolean> REVIEWED_SEEN = new java.util.concurrent.ConcurrentHashMap<>();

    /** Whether the mixin class is one of {@link #REVIEWED}, byte for byte. */
    static boolean reviewed(ClassLoader loader, String mixin) {
        String hashes = REVIEWED.get(mixin);
        if (hashes == null) return false;
        return REVIEWED_SEEN.computeIfAbsent(mixin, k -> {
            String file = mixin.replace('.', '/') + ".class";
            try (InputStream in = loader != null ? loader.getResourceAsStream(file) : ClassLoader.getSystemResourceAsStream(file)) {
                if (in == null) return false;
                byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(in.readAllBytes());
                StringBuilder hex = new StringBuilder();
                for (byte b : digest) hex.append(String.format("%02x", b));
                boolean ok = hashes.contains(hex);
                RustCore.LOG.info("[ruby] ordered: {} {}", mixin, ok ? "is a reviewed version, it does not close a gate" : "is not a reviewed version (sha256 " + hex + ")");
                return ok;
            } catch (Exception | LinkageError e) {
                return false;
            }
        });
    }

    private static boolean own(String mixin) {
        for (String p : OWN) if (mixin.startsWith(p)) return true;
        return false;
    }

    private static final java.util.Map<String, Boolean> TOUCHES = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Whether any annotation string of the mixin class names one of the methods, or a method it merges has that name (an overwrite,
     * with or without @Overwrite). A @Shadow or @Unique method of that name only calls or sits next to
     * the method, and an injector handler's own name is free (its annotation strings name its target): neither counts.
     */
    private static boolean touches(ClassLoader loader, String mixin, Set<String> wanted) {
        String key = mixin + "|" + String.join(",", new TreeSet<>(wanted));
        return TOUCHES.computeIfAbsent(key, k -> {
            List<String> strings = new ArrayList<>();
            String file = mixin.replace('.', '/') + ".class";
            try (InputStream in = loader != null ? loader.getResourceAsStream(file) : ClassLoader.getSystemResourceAsStream(file)) {
                if (in == null) return true;
                new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        return new Strings(strings);
                    }

                    @Override
                    public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            private boolean declared;

                            @Override
                            public AnnotationVisitor visitAnnotation(String d, boolean v) {
                                if (d.equals("Lorg/spongepowered/asm/mixin/Shadow;") || d.equals("Lorg/spongepowered/asm/mixin/Unique;")) {
                                    declared = true;
                                    return null;
                                }
                                // An injector handler: its target strings count, its own (free) name does not.
                                if (d.startsWith("Lorg/spongepowered/asm/mixin/injection/") || d.startsWith("Lcom/llamalad7/mixinextras/")) declared = true;
                                return new Strings(strings);
                            }

                            @Override
                            public void visitEnd() {
                                if (!declared) strings.add(name);
                            }
                        };
                    }

                    @Override
                    public FieldVisitor visitField(int access, String name, String desc, String signature, Object value) {
                        return null;
                    }
                }, ClassReader.SKIP_CODE);
            } catch (Exception | LinkageError e) {
                return true;
            }
            for (String s : strings) {
                for (String w : wanted) if (names(s, w)) return true;
            }
            return false;
        });
    }

    /**
     * "collide", "Lnet/...;collide(...)", "collide(Lnet/...)", "lambda$collide$3": the name stands alone, not inside a longer name.
     * '$' is a boundary, so a mixin on a lambda of a method counts as one on the method.
     */
    private static boolean names(String s, String w) {
        for (int at = s.indexOf(w); at >= 0; at = s.indexOf(w, at + 1)) {
            boolean before = at == 0 || !namePart(s.charAt(at - 1));
            int end = at + w.length();
            boolean after = end == s.length() || !namePart(s.charAt(end));
            if (before && after) return true;
        }
        return false;
    }

    private static boolean namePart(char c) {
        return c != '$' && Character.isJavaIdentifierPart(c);
    }

    private static final class Strings extends AnnotationVisitor {
        private final List<String> out;

        Strings(List<String> out) {
            super(Opcodes.ASM9);
            this.out = out;
        }

        @Override
        public void visit(String name, Object value) {
            if (value instanceof String s) out.add(s);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String name, String desc) {
            return this;
        }

        @Override
        public AnnotationVisitor visitArray(String name) {
            return this;
        }
    }
}
