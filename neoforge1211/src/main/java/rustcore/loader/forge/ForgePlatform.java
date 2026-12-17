package rustcore.loader.forge;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.PathType;
import net.neoforged.bus.IWrapperListener;
import net.neoforged.bus.ListenerList;
import net.neoforged.bus.api.EventListener;
import net.neoforged.fml.LogicalSide;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.fml.util.thread.EffectiveSide;
import net.neoforged.fml.util.thread.SidedThreadGroups;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.config.NeoForgeServerConfig;
import net.neoforged.neoforge.common.extensions.IBlockExtension;
import net.neoforged.neoforge.common.extensions.IFluidExtension;
import net.neoforged.neoforge.entity.PartEntity;
import net.neoforged.neoforge.event.level.block.CreateFluidSourceEvent;
import net.neoforged.neoforge.fluids.FluidType;
import net.neoforged.neoforge.server.timings.TimeTracker;
import net.neoforged.neoforgespi.language.IModFileInfo;
import net.neoforged.neoforgespi.language.ModFileScanData;
import org.objectweb.asm.Type;
import rustcore.Gates;
import rustcore.Platform;
import rustcore.RustCore;
import rustcore.mixin.region.forge.TimeTrackerAccess;

/**
 * NeoForge 1.21.1. Ported from the Forge 1.20.1 class of the same name (the name stays, rustcore.Platform looks for it). NeoForge runs with
 * Mojang names, so method() gives the Mojang name back and no game field has a runtime prefix.
 */
public final class ForgePlatform implements Platform {
    /** The methods that PathGates looks for by name: their runtime names are the Mojang ones on NeoForge. */
    private static final Set<String> METHODS = Set.of("getCollisionShape", "canStandOnFluid", "getMaxFallDistance", "getPathfindingMalus");
    /** The mod ids of NeoForge itself; "forge" is the Forge 1.20.1 one, which shared code (RuntimeDetect) still asks for. */
    private static final String LOADER = "neoforge";

    private Method listenerListOf;
    private ListenerList events;
    private EventListener[] lastListeners;
    private boolean lastAllowed;
    private boolean customNpcs;

    /** NeoForge, not "forge": shared code only tells "fabric" apart, and the crash reports show the loader by this name. */
    @Override
    public String name() {
        return "neoforge";
    }

    @Override
    public Path gameDir() {
        return FMLPaths.GAMEDIR.get();
    }

    @Override
    public Path modsDir() {
        return FMLPaths.MODSDIR.get();
    }

    @Override
    public boolean shouldForceTicks(net.minecraft.server.level.DistanceManager manager, long chunk) {
        return ((rustcore.mixin.free.DistanceAccess) manager).rustcore$storage()
            .shouldForceNaturalSpawning(new net.minecraft.world.level.ChunkPos(chunk));
    }

    @Override
    public boolean forcingTicket(net.minecraft.server.level.TicketType type) {
        return type == net.minecraft.server.level.TicketType.FORCED
            || forcingKey(net.minecraft.core.registries.BuiltInRegistries.TICKET_TYPE.getKey(type));
    }

    // TicketType is now a record. Distinct tickets can have identical fields.
    static boolean forcingKey(net.minecraft.resources.ResourceLocation key) {
        if (key == null || !"neoforge".equals(key.getNamespace())) return false;
        return switch (key.getPath()) {
            case "block", "block_with_natural_spawning", "entity", "entity_with_natural_spawning" -> true;
            default -> false;
        };
    }

    @Override
    public void onLoad(net.minecraft.world.level.block.entity.BlockEntity block) {
        block.onLoad();
    }

    /** NeoForge 1.21.1 has no getStepHeight: vanilla's maxUpStep reads the step height attribute, which NeoForge's old one did. */
    @Override
    public float stepHeight(Mob mob) {
        return mob.maxUpStep();
    }

    @Override
    public boolean isAddedToWorld(Entity entity) {
        return entity instanceof rustcore.region.Tracked tracked ? tracked.rustcore$tracked() : entity.isAddedToLevel();
    }

    @Override
    public boolean isMultipartEntity(Entity entity) {
        return entity.isMultipartEntity();
    }

    @Override
    public boolean dedicatedServer() {
        return FMLEnvironment.dist.isDedicatedServer();
    }

    @Override
    public Collection<String> modIds() {
        List<String> ids = new ArrayList<>();
        ModList.get().getMods().forEach(mod -> ids.add(mod.getModId()));
        return ids;
    }

    @Override
    public List<Path> loadedModFiles() {
        List<Path> out = new ArrayList<>();
        try {
            for (var info : ModList.get().getModFiles()) {
                Path p = info.getFile().getFilePath();
                if (p == null) return null;
                if (p.getFileSystem() == java.nio.file.FileSystems.getDefault()) out.add(p); // else inside a jar that is listed itself
            }
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
        return out;
    }

    /** The files whose mods are only minecraft and neoforge. */
    @Override
    public Set<Path> builtinModFiles() {
        Set<Path> out = new java.util.HashSet<>();
        try {
            for (var info : ModList.get().getModFiles()) {
                Path p = info.getFile().getFilePath();
                if (p == null) return null;
                if (info.getMods().isEmpty()) continue;
                boolean builtin = true;
                for (var m : info.getMods()) if (!m.getModId().equals("minecraft") && !m.getModId().equals(LOADER)) builtin = false;
                if (builtin) out.add(p);
            }
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
        return out;
    }

    /** "forge" answers with NeoForge's version: RuntimeDetect (shared) asks for the loader version under the Forge 1.20.1 id. */
    @Override
    public String modVersion(String id) {
        String version = ModList.get().getModContainerById(id).map(c -> c.getModInfo().getVersion().toString()).orElse(null);
        if (version == null && "forge".equals(id)) return modVersion(LOADER);
        return version;
    }

    @Override
    public String modIdOf(String className, String jarName) {
        try {
            if (jarName != null && !jarName.isEmpty() && !"unknown".equals(jarName)) {
                for (IModFileInfo info : ModList.get().getModFiles()) {
                    Path p = info.getFile().getFilePath();
                    if (p != null && p.getFileName() != null && jarName.equals(p.getFileName().toString())) {
                        for (var m : info.getMods()) {
                            String id = m.getModId();
                            if (!"minecraft".equals(id) && !LOADER.equals(id) && !"ruby".equals(id)) return id;
                        }
                    }
                }
            }
            if (className != null && !className.isEmpty()) {
                for (ModFileScanData data : ModList.get().getAllScanData()) {
                    for (ModFileScanData.ClassData c : data.getClasses()) {
                        if (className.equals(c.clazz().getClassName())) {
                            for (IModFileInfo info : data.getIModInfoData()) {
                                for (var m : info.getMods()) {
                                    String id = m.getModId();
                                    if (!"minecraft".equals(id) && !LOADER.equals(id) && !"ruby".equals(id)) return id;
                                }
                            }
                        }
                    }
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Cold path: fall back to package heuristic.
        }
        return null;
    }

    /** rustcore.region.Phase.KNOWN names minecraft and forge; NeoForge's own id is neoforge. */
    @Override
    public Set<String> builtinModIds() {
        return Set.of(LOADER);
    }

    @Override
    public boolean isPartEntity(Entity entity) {
        return entity instanceof PartEntity<?>;
    }

    /** NeoForge's bus keeps one ListenerList per event class, reached through the private EventBus.getListenerList. */
    private ListenerList listenerList(Class<?> event) throws ReflectiveOperationException {
        if (listenerListOf == null) {
            Method m = NeoForge.EVENT_BUS.getClass().getDeclaredMethod("getListenerList", Class.class);
            m.setAccessible(true);
            listenerListOf = m;
        }
        return (ListenerList) listenerListOf.invoke(NeoForge.EVENT_BUS, event);
    }

    /** A listener added with a filter (addListener with receiveCanceled false, or a generic filter) is wrapped; this is the inner one. */
    private static EventListener unwrap(EventListener listener) {
        return listener instanceof IWrapperListener wrapper ? wrapper.getWithoutCheck() : listener;
    }

    /** A skipped tick does not send CreateFluidSourceEvent, so nobody may be waiting for it. Was Gates.nobodyListens. */
    @Override
    public boolean nobodyListensToNewFluidSources() {
        try {
            if (events == null) events = listenerList(CreateFluidSourceEvent.class);
            // Built again (a new array) only when listeners were added or removed, like Forge's getListeners(busId).
            EventListener[] now = events.getListeners();
            if (now != lastListeners) {
                lastListeners = now;
                lastAllowed = true;
                customNpcs = false;
                for (EventListener listener : now) {
                    if (Gates.isCustomNpcs(listener) || Gates.isCustomNpcs(unwrap(listener))) {
                        customNpcs = true;
                        continue;
                    }
                    lastAllowed = false;
                    RustCore.LOG.warn("[ruby] listener for new fluid sources: {} ({})", listener, unwrap(listener).getClass().getName());
                }
            }
            return lastAllowed && !(customNpcs && Gates.customNpcsScriptsOn());
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (lastListeners == null) RustCore.LOG.warn("[ruby] cannot read the event listeners", e);
            lastListeners = new EventListener[0];
            return lastAllowed = false;
        }
    }

    /** ExpandAbility lets mods make fluids solid for a creature. Was PathGates.fluidListeners. */
    @Override
    public boolean solidFluidListeners(List<String> problems, String[] reviewedListeners) {
        boolean customNpcs = false;
        try {
            // ExpandAbility's NeoForge event; the Forge 1.20.1 one was be.florens.expandability.api.forge.LivingFluidCollisionEvent.
            Class<?> event = null;
            for (String name : new String[] {"be.florens.expandability.api.neoforge.LivingFluidCollisionEvent", "be.florens.expandability.api.forge.LivingFluidCollisionEvent"}) {
                try {
                    event = Class.forName(name);
                    break;
                } catch (ClassNotFoundException e) {
                    // Next name.
                }
            }
            if (event == null) return false; // Not installed.
            for (EventListener listener : listenerList(event).getListeners()) {
                EventListener inner = unwrap(listener);
                String name = listener.toString();
                if (inner != listener) name += " " + inner;
                if (name.contains("$$Lambda") || inner.getClass().getName().contains("$$Lambda")) {
                    // Added without a method: what it calls is in its fields (ConsumerEventHandler keeps the consumer in "consumer").
                    for (Object part : new Object[] {listener, inner}) {
                        for (Class<?> type = part.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                            for (Field field : type.getDeclaredFields()) {
                                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                                field.setAccessible(true);
                                name += " " + field.get(part);
                            }
                        }
                    }
                }
                boolean known = Gates.isCustomNpcs(listener) || Gates.isCustomNpcs(inner);
                customNpcs |= known;
                for (String reviewed : reviewedListeners) known |= name.contains(reviewed);
                if (!known) problems.add("listener for solid fluids: " + name);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            problems.add("cannot read the listeners for solid fluids: " + e);
        }
        return customNpcs;
    }

    /** Was in PathTable.adjacent. NeoForge: IBlockExtension / IFluidExtension / FluidType, with PathType (1.21: BlockPathTypes renamed). */
    @Override
    public boolean plainAdjacentPathType(BlockState state) throws ReflectiveOperationException {
        var own = state.getBlock().getClass().getMethod("getAdjacentBlockPathType", BlockState.class, BlockGetter.class, BlockPos.class, Mob.class, PathType.class);
        if (own.getDeclaringClass() != IBlockExtension.class) return false;
        // Then the fluid answers with FluidType.adjacentPathType, a field.
        Fluid fluid = state.getFluidState().getType();
        var ofFluid = fluid.getClass().getMethod("getAdjacentBlockPathType", FluidState.class, BlockGetter.class, BlockPos.class, Mob.class, PathType.class);
        var ofType = fluid.getFluidType().getClass().getMethod("getAdjacentBlockPathType", FluidState.class, BlockGetter.class, BlockPos.class, Mob.class, PathType.class);
        return ofFluid.getDeclaringClass() == IFluidExtension.class && ofType.getDeclaringClass() == FluidType.class;
    }

    @Override
    public String method(String mojang) {
        if (!METHODS.contains(mojang)) throw new IllegalArgumentException("ruby: no runtime name for " + mojang);
        return mojang;
    }

    /**
     * Mojang names at runtime: no prefix tells the game's fields apart. A character no Java field name holds, so no field is skipped by
     * the prefix; PathGates then also counts the evaluator's own boolean and enum fields among the switches (more fields in the key, same
     * answers). An empty prefix would skip every field, the ones of mods included.
     */
    @Override
    public String gameFieldPrefix() {
        return "\0";
    }

    @Override
    public ThreadGroup serverThreadGroup() {
        return SidedThreadGroups.SERVER;
    }

    @Override
    public Object effectiveSide() {
        return EffectiveSide.get();
    }

    @Override
    public Object serverSide() {
        return LogicalSide.SERVER;
    }

    /** The profiler and NeoForge's timings follow one entity at a time. Was in Phase.watched. */
    @Override
    public boolean entityTimingsOn() {
        return ((TimeTrackerAccess) TimeTracker.ENTITY_UPDATE).rustcore$enabled();
    }

    @Override
    public boolean removesErroringEntities() {
        return NeoForgeServerConfig.INSTANCE.removeErroringEntities.get();
    }

    /** Was in Scan.open, after the class loader. */
    @Override
    public InputStream openModFile(String file) throws IOException {
        for (IModFileInfo mod : ModList.get().getModFiles()) {
            Path path = mod.getFile().findResource(file.split("/"));
            if (Files.exists(path)) return Files.newInputStream(path);
        }
        throw new FileNotFoundException(file);
    }

    /** The classes directly below each class and interface, as NeoForge found them when it started. Was Scan.index. */
    @Override
    public Map<String, List<String>> subclassIndex() {
        Map<String, List<String>> below = new HashMap<>();
        for (ModFileScanData data : ModList.get().getAllScanData()) {
            for (ModFileScanData.ClassData c : data.getClasses()) {
                String type = c.clazz().getInternalName();
                if (Platform.otherCopy(type)) continue;
                if (c.parent() != null) below.computeIfAbsent(c.parent().getInternalName(), n -> new ArrayList<>()).add(type);
                for (Type part : c.interfaces()) below.computeIfAbsent(part.getInternalName(), n -> new ArrayList<>()).add(type);
            }
        }
        return below;
    }

    /** Mojang class names at runtime, so the names tell. Was in Scan.body. */
    @Override
    public boolean worldClass(String owner) {
        return owner.endsWith("Level") || owner.endsWith("LevelAccessor") || owner.endsWith("LevelReader") || owner.endsWith("BlockGetter") || owner.endsWith("LevelWriter")
            || owner.endsWith("WorldGenRegion") || owner.endsWith("ChunkSource") || owner.endsWith("ServerChunkCache") || owner.endsWith("MinecraftServer");
    }
}
