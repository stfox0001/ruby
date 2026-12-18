package rustcore.loader.fabric;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.LevelWriter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkSource;
import org.objectweb.asm.ClassReader;
import rustcore.Platform;
import rustcore.RustCore;

/** Fabric Loader platform implementation (no Fabric API dependency). */
public final class FabricPlatform implements Platform {
    /** 1.20.1 Intermediary names for PathGates reflection; dev runs return Mojang names. */
    private static final Map<String, String> METHODS = Map.of(
        "getCollisionShape", "method_9549",
        "canStandOnFluid", "method_26319",
        "getMaxFallDistance", "method_5850",
        "getPathfindingMalus", "method_5944");

    private static final Class<?>[] WORLD = {
        Level.class, LevelAccessor.class, LevelReader.class, BlockGetter.class, LevelWriter.class, WorldGenRegion.class, ChunkSource.class, ServerChunkCache.class, MinecraftServer.class,
    };
    private static final Set<String> BUILTIN = Set.of("minecraft", "java", "fabricloader", "mixinextras");

    @Override
    public String name() {
        return "fabric";
    }

    @Override
    public Path gameDir() {
        return FabricLoader.getInstance().getGameDir();
    }

    @Override
    public Path modsDir() {
        return FabricLoader.getInstance().getGameDir().resolve("mods");
    }

    @Override
    public boolean shouldForceTicks(net.minecraft.server.level.DistanceManager manager, long chunk) {
        return false;
    }

    @Override
    public boolean forcingTicket(net.minecraft.server.level.TicketType type) {
        return type == net.minecraft.server.level.TicketType.FORCED;
    }

    @Override
    public void onLoad(net.minecraft.world.level.block.entity.BlockEntity block) {}

    @Override
    public float stepHeight(net.minecraft.world.entity.Mob mob) {
        return mob.maxUpStep();
    }

    @Override
    public boolean isAddedToWorld(Entity entity) {
        return !(entity instanceof rustcore.region.Tracked tracked) || tracked.rustcore$tracked();
    }

    /** Fabric has no PartEntity API; conservatively flags mod entities that may hold part fields. */
    @Override
    public boolean isMultipartEntity(Entity entity) {
        return entity instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon || MAY_HAVE_PARTS.get(entity.getClass());
    }

    /** Level.getEntities consults the dragon-parts map separately, even for a distant parent. */
    @Override
    public boolean partsInEntitySearch(Entity entity) {
        return entity instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon;
    }

    /** Inspects mod entity classes for instance fields that may hold child parts (arrays, entity generics,
     * or final mod-entity fields). False positives only force serial ticking. */
    private static final ClassValue<Boolean> MAY_HAVE_PARTS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            String why = partsField(type);
            if (why != null) RustCore.LOG.info("[ruby] {} may have parts ({}): kept on the Server thread", type.getName(), why);
            return why != null;
        }
    };

    private static String partsField(Class<?> type) {
        try {
            for (Class<?> c = type; c != null && c != Entity.class; c = c.getSuperclass()) {
                if (c.getName().startsWith("net.minecraft.")) continue;
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> t = f.getType();
                    Class<?> leaf = t;
                    while (leaf.isArray()) leaf = leaf.getComponentType();
                    if (t.isArray() && Entity.class.isAssignableFrom(leaf)) return "field " + f.getName();
                    if (namesEntity(f.getGenericType(), 0)) return "field " + f.getName();
                    if (!t.isArray() && !Entity.class.isAssignableFrom(t)) {
                        if (namesEntity(t.getGenericSuperclass(), 0)) return "field " + f.getName();
                        for (java.lang.reflect.Type i : t.getGenericInterfaces()) if (namesEntity(i, 0)) return "field " + f.getName();
                    }
                    if (java.lang.reflect.Modifier.isFinal(f.getModifiers()) && Entity.class.isAssignableFrom(t) && !t.getName().startsWith("net.minecraft.")) {
                        return "final field " + f.getName();
                    }
                }
            }
            return null;
        } catch (LinkageError | RuntimeException e) {
            // Unloadable field type (e.g. client-only): conservatively treat as multipart.
            return "fields not readable: " + e;
        }
    }

    private static boolean namesEntity(java.lang.reflect.Type type, int depth) {
        if (type == null || depth > 4) return false;
        if (type instanceof java.lang.reflect.ParameterizedType p) {
            for (java.lang.reflect.Type a : p.getActualTypeArguments()) if (isEntity(a, depth + 1)) return true;
            return false;
        }
        if (type instanceof java.lang.reflect.GenericArrayType g) return isEntity(g.getGenericComponentType(), depth + 1);
        return false;
    }

    private static boolean isEntity(java.lang.reflect.Type type, int depth) {
        if (type == null || depth > 4) return false;
        if (type instanceof Class<?> c) {
            while (c.isArray()) c = c.getComponentType();
            return Entity.class.isAssignableFrom(c);
        }
        if (type instanceof java.lang.reflect.WildcardType w) {
            for (java.lang.reflect.Type b : w.getUpperBounds()) if (isEntity(b, depth + 1)) return true;
            return false;
        }
        if (type instanceof java.lang.reflect.TypeVariable<?> v) {
            for (java.lang.reflect.Type b : v.getBounds()) if (isEntity(b, depth + 1)) return true;
            return false;
        }
        return namesEntity(type, depth);
    }

    @Override
    public boolean dedicatedServer() {
        return FabricLoader.getInstance().getEnvironmentType() == EnvType.SERVER;
    }

    @Override
    public Collection<String> modIds() {
        List<String> ids = new ArrayList<>();
        for (ModContainer mod : FabricLoader.getInstance().getAllMods()) ids.add(mod.getMetadata().getId());
        return ids;
    }

    @Override
    public Collection<String> modsDependingOn(String id) {
        List<String> out = new ArrayList<>();
        for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
            for (net.fabricmc.loader.api.metadata.ModDependency dep : mod.getMetadata().getDependencies()) {
                if (dep.getKind() == net.fabricmc.loader.api.metadata.ModDependency.Kind.DEPENDS && id.equals(dep.getModId())) {
                    out.add(mod.getMetadata().getId());
                    break;
                }
            }
        }
        return out;
    }

    @Override
    public List<Path> loadedModFiles() {
        List<Path> out = new ArrayList<>();
        try {
            for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
                net.fabricmc.loader.api.metadata.ModOrigin o = mod.getOrigin();
                if (o.getKind() == net.fabricmc.loader.api.metadata.ModOrigin.Kind.NESTED) continue;
                // Skip Fabric's builtin 'java' mod (java.home directory); the cache key already records the JVM.
                if ("java".equals(mod.getMetadata().getId()) && "builtin".equals(mod.getMetadata().getType())) continue;
                if (o.getKind() != net.fabricmc.loader.api.metadata.ModOrigin.Kind.PATH) return null;
                for (Path p : o.getPaths()) {
                    if (p.getFileSystem() != java.nio.file.FileSystems.getDefault()) return null;
                    out.add(p);
                }
            }
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
        return out;
    }

    @Override
    public Set<Path> builtinModFiles() {
        Set<Path> out = new java.util.HashSet<>();
        try {
            for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
                if (!BUILTIN.contains(mod.getMetadata().getId())) continue;
                net.fabricmc.loader.api.metadata.ModOrigin o = mod.getOrigin();
                if (o.getKind() == net.fabricmc.loader.api.metadata.ModOrigin.Kind.PATH) out.addAll(o.getPaths());
            }
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
        return out;
    }

    @Override
    public String modVersion(String id) {
        return FabricLoader.getInstance().getModContainer(id).map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse(null);
    }

    @Override
    public String modIdOf(String className, String jarName) {
        try {
            String res = className != null && !className.isEmpty() ? className.replace('.', '/') + ".class" : null;
            if (res != null) {
                for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
                    String id = mod.getMetadata().getId();
                    if (BUILTIN.contains(id) || "ruby".equals(id)) continue;
                    if (mod.findPath(res).isPresent()) return id;
                }
            }
            if (jarName != null && !jarName.isEmpty() && !"unknown".equals(jarName)) {
                for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
                    String id = mod.getMetadata().getId();
                    if (BUILTIN.contains(id) || "ruby".equals(id)) continue;
                    net.fabricmc.loader.api.metadata.ModOrigin o = mod.getOrigin();
                    if (o.getKind() == net.fabricmc.loader.api.metadata.ModOrigin.Kind.PATH) {
                        for (Path p : o.getPaths()) {
                            if (p.getFileName() != null && jarName.equals(p.getFileName().toString())) return id;
                        }
                    }
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return null;
    }

    @Override
    public Set<String> builtinModIds() {
        return BUILTIN;
    }

    @Override
    public boolean isPartEntity(Entity entity) {
        return entity instanceof EnderDragonPart;
    }

    /** Fabric has no fluid-source creation event; mixins are still checked by Gates.unknownMixins. */
    @Override
    public boolean nobodyListensToNewFluidSources() {
        return true;
    }

    @Override
    public boolean solidFluidListeners(List<String> problems, String[] reviewedListeners) {
        if (FabricLoader.getInstance().isModLoaded("expandability")) problems.add("ExpandAbility on Fabric: its listeners for solid fluids are not read");
        return false;
    }

    @Override
    public boolean plainAdjacentPathType(BlockState state) {
        return true;
    }

    @Override
    public String method(String mojang) {
        String name = METHODS.get(mojang);
        if (name == null) throw new IllegalArgumentException("ruby: no intermediary name for " + mojang);
        return FabricLoader.getInstance().isDevelopmentEnvironment() ? mojang : name;
    }

    @Override
    public String gameFieldPrefix() {
        return "field_";
    }

    @Override
    public ThreadGroup serverThreadGroup() {
        return Thread.currentThread().getThreadGroup();
    }

    @Override
    public Object effectiveSide() {
        return "server";
    }

    @Override
    public Object serverSide() {
        return "server";
    }

    @Override
    public boolean entityTimingsOn() {
        return false;
    }

    @Override
    public boolean removesErroringEntities() {
        return false;
    }

    @Override
    public InputStream openModFile(String file) throws IOException {
        for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
            Optional<Path> path = mod.findPath(file);
            if (path.isPresent() && Files.exists(path.get())) return Files.newInputStream(path.get());
        }
        throw new FileNotFoundException(file);
    }

    /** Scans all non-builtin mod class files once to build a supertype-to-subtype index. */
    @Override
    public Map<String, List<String>> subclassIndex() {
        Map<String, List<String>> below = new HashMap<>();
        for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
            String id = mod.getMetadata().getId();
            if (id.equals("minecraft") || id.equals("java")) continue;
            for (Path root : mod.getRootPaths()) {
                try (Stream<Path> files = Files.walk(root)) {
                    files.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                        try (InputStream in = Files.newInputStream(p)) {
                            ClassReader reader = new ClassReader(in);
                            String type = reader.getClassName();
                            if (Platform.otherCopy(type)) return;
                            if (reader.getSuperName() != null) below.computeIfAbsent(reader.getSuperName(), n -> new ArrayList<>()).add(type);
                            for (String part : reader.getInterfaces()) below.computeIfAbsent(part, n -> new ArrayList<>()).add(type);
                        } catch (IOException | RuntimeException e) {
                        }
                    });
                } catch (IOException | RuntimeException e) {
                    RustCore.LOG.warn("[ruby] cannot read the classes of {}: {}", id, e.toString());
                }
            }
        }
        return below;
    }

    /** Resolves intermediary class names reflectively to check assignability to world types. */
    @Override
    public boolean worldClass(String owner) {
        try {
            Class<?> type = Class.forName(owner.replace('/', '.'), false, FabricPlatform.class.getClassLoader());
            for (Class<?> world : WORLD) if (world.isAssignableFrom(type)) return true;
            return false;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}
