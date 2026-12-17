package rustcore.loader.forge;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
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
import net.minecraft.world.level.pathfinder.BlockPathTypes;
import net.minecraftforge.common.ForgeConfig;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.extensions.IForgeBlock;
import net.minecraftforge.common.extensions.IForgeFluid;
import net.minecraftforge.entity.PartEntity;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.fluids.FluidType;
import net.minecraftforge.eventbus.ListenerList;
import net.minecraftforge.eventbus.api.EventListenerHelper;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventListener;
import net.minecraftforge.fml.LogicalSide;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.fml.util.thread.EffectiveSide;
import net.minecraftforge.fml.util.thread.SidedThreadGroups;
import net.minecraftforge.forgespi.language.IModFileInfo;
import net.minecraftforge.forgespi.language.ModFileScanData;
import net.minecraftforge.server.timings.TimeTracker;
import org.objectweb.asm.Type;
import rustcore.Gates;
import rustcore.Platform;
import rustcore.RustCore;
import rustcore.mixin.region.forge.TimeTrackerAccess;

/** Forge 1.20.4. The bodies are the ones that were in Gates, PathGates, PathTable, Scan, Steps, Phase and RegionCheck. */
public final class ForgePlatform implements Platform {
    /** SRG names of the methods that PathGates looks for by name. */
    private static final Map<String, String> METHODS = Map.of(
        "getCollisionShape", "m_5939_",
        "canStandOnFluid", "m_203441_",
        "getMaxFallDistance", "m_6056_",
        "getPathfindingMalus", "m_21439_");

    private ListenerList events;
    private int busId;
    private IEventListener[] lastListeners;
    private boolean lastAllowed;
    private boolean customNpcs;

    @Override
    public String name() {
        return "forge";
    }

    @Override
    public Path gameDir() {
        return net.minecraftforge.fml.loading.FMLPaths.GAMEDIR.get();
    }

    @Override
    public Path modsDir() {
        return net.minecraftforge.fml.loading.FMLPaths.MODSDIR.get();
    }

    @Override
    public boolean shouldForceTicks(net.minecraft.server.level.DistanceManager manager, long chunk) {
        return manager.shouldForceTicks(chunk);
    }

    /** /forceload, and ForgeChunkManager's ticket types forge:block, forge:block_ticking, forge:entity, forge:entity_ticking. */
    @Override
    public boolean forcingTicket(net.minecraft.server.level.TicketType<?> type) {
        return type == net.minecraft.server.level.TicketType.FORCED || switch (type.toString()) {
            case "forge:block", "forge:block_ticking", "forge:entity", "forge:entity_ticking" -> true;
            default -> false;
        };
    }

    @Override
    public boolean savedDataReadOnly(Map<String, net.minecraft.world.level.saveddata.SavedData> cache, String name) {
        // Forge replaces null with DummySavedData.DUMMY on the next get; once set, reads do not mutate the map.
        return cache.get(name) != null;
    }

    @Override
    public void onLoad(net.minecraft.world.level.block.entity.BlockEntity block) {
        block.onLoad();
    }

    @Override
    public float stepHeight(Mob mob) {
        return mob.getStepHeight();
    }

    @Override
    public boolean isAddedToWorld(Entity entity) {
        return entity instanceof rustcore.region.Tracked tracked ? tracked.rustcore$tracked() : entity.isAddedToWorld();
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

    /** The files whose mods are only minecraft and forge. */
    @Override
    public Set<Path> builtinModFiles() {
        Set<Path> out = new java.util.HashSet<>();
        try {
            for (var info : ModList.get().getModFiles()) {
                Path p = info.getFile().getFilePath();
                if (p == null) return null;
                if (info.getMods().isEmpty()) continue;
                boolean builtin = true;
                for (var m : info.getMods()) if (!m.getModId().equals("minecraft") && !m.getModId().equals("forge")) builtin = false;
                if (builtin) out.add(p);
            }
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
        return out;
    }

    @Override
    public String modVersion(String id) {
        return ModList.get().getModContainerById(id).map(c -> c.getModInfo().getVersion().toString()).orElse(null);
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
                            if (!"minecraft".equals(id) && !"forge".equals(id) && !"ruby".equals(id)) return id;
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
                                    if (!"minecraft".equals(id) && !"forge".equals(id) && !"ruby".equals(id)) return id;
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

    /** Empty: rustcore.region.Phase.KNOWN already names minecraft and forge, as before. */
    @Override
    public Set<String> builtinModIds() {
        return Set.of();
    }

    @Override
    public boolean isPartEntity(Entity entity) {
        return entity instanceof PartEntity<?>;
    }

    /** A skipped tick does not send CreateFluidSourceEvent, so nobody may be waiting for it. Was Gates.nobodyListens. */
    @Override
    public boolean nobodyListensToNewFluidSources() {
        try {
            if (events == null) {
                Field id = MinecraftForge.EVENT_BUS.getClass().getDeclaredField("busID");
                id.setAccessible(true);
                busId = id.getInt(MinecraftForge.EVENT_BUS);
                events = new BlockEvent.CreateFluidSourceEvent(null, null, null).getListenerList();
            }
            IEventListener[] now = events.getListeners(busId);
            if (now != lastListeners) {
                lastListeners = now;
                lastAllowed = true;
                customNpcs = false;
                for (IEventListener listener : now) {
                    if (listener instanceof EventPriority) continue;
                    if (Gates.isCustomNpcs(listener)) {
                        customNpcs = true;
                        continue;
                    }
                    lastAllowed = false;
                    RustCore.LOG.warn("[ruby] listener for new fluid sources: {} ({})", listener, listener.getClass().getName());
                }
            }
            return lastAllowed && !(customNpcs && Gates.customNpcsScriptsOn());
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (lastListeners == null) RustCore.LOG.warn("[ruby] cannot read the event listeners", e);
            lastListeners = new IEventListener[0];
            return lastAllowed = false;
        }
    }

    /** ExpandAbility lets mods make fluids solid for a creature. Was PathGates.fluidListeners. */
    @Override
    public boolean solidFluidListeners(List<String> problems, String[] reviewedListeners) {
        boolean customNpcs = false;
        try {
            Class<?> event = Class.forName("be.florens.expandability.api.forge.LivingFluidCollisionEvent");
            Field id = MinecraftForge.EVENT_BUS.getClass().getDeclaredField("busID");
            id.setAccessible(true);
            for (IEventListener listener : EventListenerHelper.getListenerList(event).getListeners(id.getInt(MinecraftForge.EVENT_BUS))) {
                if (listener instanceof EventPriority) continue;
                String name = listener.toString();
                if (name.contains("$$Lambda")) {
                    // Added without a method: what it calls is in its fields.
                    for (Field field : listener.getClass().getDeclaredFields()) {
                        field.setAccessible(true);
                        name += " " + field.get(listener);
                    }
                }
                boolean known = Gates.isCustomNpcs(listener);
                customNpcs |= known;
                for (String reviewed : reviewedListeners) known |= name.contains(reviewed);
                if (!known) problems.add("listener for solid fluids: " + name);
            }
        } catch (ClassNotFoundException e) {
            // Not installed.
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            problems.add("cannot read the listeners for solid fluids: " + e);
        }
        return customNpcs;
    }

    /** Was in PathTable.adjacent. */
    @Override
    public boolean plainAdjacentPathType(BlockState state) throws ReflectiveOperationException {
        var own = state.getBlock().getClass().getMethod("getAdjacentBlockPathType", BlockState.class, BlockGetter.class, BlockPos.class, Mob.class, BlockPathTypes.class);
        if (own.getDeclaringClass() != IForgeBlock.class) return false;
        // Then the fluid answers with FluidType.adjacentPathType, a field.
        Fluid fluid = state.getFluidState().getType();
        var ofFluid = fluid.getClass().getMethod("getAdjacentBlockPathType", FluidState.class, BlockGetter.class, BlockPos.class, Mob.class, BlockPathTypes.class);
        var ofType = fluid.getFluidType().getClass().getMethod("getAdjacentBlockPathType", FluidState.class, BlockGetter.class, BlockPos.class, Mob.class, BlockPathTypes.class);
        return ofFluid.getDeclaringClass() == IForgeFluid.class && ofType.getDeclaringClass() == FluidType.class;
    }

    @Override
    public String method(String mojang) {
        String name = METHODS.get(mojang);
        if (name == null) throw new IllegalArgumentException("ruby: no SRG name for " + mojang);
        return name;
    }

    @Override
    public String gameFieldPrefix() {
        return "f_";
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

    /** The profiler and Forge's timings follow one entity at a time. Was in Phase.watched. */
    @Override
    public boolean entityTimingsOn() {
        return ((TimeTrackerAccess) TimeTracker.ENTITY_UPDATE).rustcore$enabled();
    }

    @Override
    public boolean removesErroringEntities() {
        return ForgeConfig.SERVER.removeErroringEntities.get();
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

    /** The classes directly below each class and interface, as Forge found them when it started. Was Scan.index. */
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

    /** SRG keeps the Mojang class names, so the names tell. Was in Scan.body. */
    @Override
    public boolean worldClass(String owner) {
        return owner.endsWith("Level") || owner.endsWith("LevelAccessor") || owner.endsWith("LevelReader") || owner.endsWith("BlockGetter") || owner.endsWith("LevelWriter")
            || owner.endsWith("WorldGenRegion") || owner.endsWith("ChunkSource") || owner.endsWith("ServerChunkCache") || owner.endsWith("MinecraftServer");
    }
}
