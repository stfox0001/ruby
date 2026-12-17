package rustcore.region;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Knows which hooks the regions need and which ones really are in the finished classes. The mixin config lets a hook fail
 * silently, and one missing hook would mean a hidden race. Must not touch game classes: the mixin plugin uses it early.
 */
public final class Hooks {
    /** -Druby.regions=on puts the hooks in and waits for the command; shadow, split and parallel also start that mode. */
    public static final String ASKED = System.getProperty(rustcore.RubyProperties.key("ruby.regions"), "free").trim().toLowerCase(Locale.ROOT);
    /** Only the barrier modes install these hooks. */
    public static final boolean INSTALLED = List.of("on", "shadow", "split", "parallel").contains(ASKED);
    /**
     * -Druby.regions=free (mode free) with -Druby.cells=on: the busy free regions cut their entity phase into cells
     * (rustcore.region.FreeCells), on the hooks of the barrier prototype. Then those hooks are in too, except the one that replaces the entity
     * loop of the level tick, which belongs to the free regions. Without the cells this is false and nothing changes.
     */
    public static final boolean CELLS_IN_FREE = rustcore.cells.Switch.ON && rustcore.free.Free.ON && "free".equals(rustcore.free.Free.MODE);
    /** The prototype hook that only the barrier modes use. */
    private static final String PHASE_HOOK = ".mixin.region.ServerLevelPhaseMixin";

    private record Hook(String mixin, String target) {}

    /** What is wrong with each hook class in each target; empty when all of it is in place. */
    private static final Map<Hook, String> SEEN = new ConcurrentHashMap<>();

    /** The Lithium family: Lithium (Fabric, NeoForge), its Forge ports Radium and Harium (same package), and Canary (its own package). */
    private static final List<String> LITHIUM = List.of("lithium", "radium", "harium");
    private static final List<String> CANARY = List.of("canary");

    /**
     * The mods that own each target class of a @Pseudo mixin, by mod id. An absent target is skipped only while none of its mods is
     * loaded; with one of them loaded the class must be there (a renamed class would hide a missing hook). A @Pseudo target that is not
     * listed here is reported when it is absent.
     */
    /** Absent @Pseudo targets already logged at DEBUG (missingFree runs once per level). */
    private static final java.util.Set<String> DEBUGGED = ConcurrentHashMap.newKeySet();
    private static final Map<String, List<String>> PSEUDO_OWNERS = Map.ofEntries(
        Map.entry("alternate.current.wire.WireHandler", List.of("alternate-current", "alternate_current")),
        // 1.21.1: Radium (and Harium) keep the me.jellysquid class; Lithium 0.15.x (Fabric and NeoForge) has net.caffeinemc...PositionListenerMulti.
        Map.entry("me.jellysquid.mods.lithium.common.world.listeners.WorldBorderListenerOnceMulti", List.of("radium", "harium")),
        Map.entry("net.caffeinemc.mods.lithium.common.world.listeners.WorldBorderPositionListenerMulti", List.of("lithium")),
        Map.entry("com.abdelaziz.canary.common.world.listeners.WorldBorderListenerOnceMulti", CANARY),
        Map.entry("dev.shadowsoffire.fastbench.util.SlotUpdateManager", List.of("fastbench")),
        // In Control! (DeceasedCraft): mob counts of RuleCache, see InControlRuleCacheMixin.
        Map.entry("mcjty.incontrol.rules.support.RuleCache", List.of("incontrol")),
        Map.entry("mcjty.incontrol.rules.support.RuleCache$CachePerWorld", List.of("incontrol")),
        Map.entry("net.pinkcats.createlazytick.helper.RecipeCacheTool$1", List.of("createlazytick")),
        Map.entry("net.pinkcats.createlazytick.helper.RecipeCacheTool$2", List.of("createlazytick")),
        Map.entry("net.pinkcats.createlazytick.helper.RecipeCacheTool$3", List.of("createlazytick")),
        // The Fabric API modules whose state rustcore.free.FabricApiSync synchronizes (rustcore.mixin.free.fabric.api).
        Map.entry("net.fabricmc.fabric.impl.content.registry.FuelRegistryImpl", List.of("fabric-content-registries-v0")),
        Map.entry("net.fabricmc.fabric.impl.content.registry.FlammableBlockRegistryImpl", List.of("fabric-content-registries-v0")),
        Map.entry("net.fabricmc.fabric.impl.transfer.item.InventoryStorageImpl", List.of("fabric-transfer-api-v1")),
        Map.entry("net.fabricmc.fabric.impl.transfer.item.ComposterWrapper", List.of("fabric-transfer-api-v1")),
        Map.entry("net.fabricmc.fabric.impl.transfer.fluid.CauldronStorage", List.of("fabric-transfer-api-v1")),
        // : the optimod hooks of rustcore.mixin.free.optimod. Carpet (fabric-carpet, also under Sinytra Connector), GCA
        // (gugle-carpet-addition), and C2ME, whose Fabric modules each have an id that starts with c2me (the Forge port's too).
        Map.entry("carpet.utils.CarpetProfiler", List.of("carpet")),
        Map.entry("dev.dubhe.gugle.carpet.tools.player.FakePlayerAutoFish", List.of("gca")),
        Map.entry("com.ishland.c2me.fixes.worldgen.threading_issues.common.CheckedThreadLocalRandom", List.of("c2me*")),
        // Only the C2ME versions with their own chunk system have these (C2meChunkStepsMixin); the module has an id of its own.
        Map.entry("com.ishland.c2me.rewrites.chunksystem.common.statuses.ReadFromDisk", List.of("c2me-rewrites-chunk-system", "c2me_rewrites_chunk_system")),
        Map.entry("com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerAccessible", List.of("c2me-rewrites-chunk-system", "c2me_rewrites_chunk_system")),
        Map.entry("com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerAccessibleChunkSending", List.of("c2me-rewrites-chunk-system", "c2me_rewrites_chunk_system")),
        Map.entry("com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerBlockTicking", List.of("c2me-rewrites-chunk-system", "c2me_rewrites_chunk_system")),
        // Item 21: Create's global railway network (rustcore.mixin.free.optimod.Create*Mixin).
        Map.entry("blusunrize.immersiveengineering.api.wires.GlobalWireNetwork", List.of("immersiveengineering")),
        Map.entry("blusunrize.immersiveengineering.api.wires.LocalWireNetwork", List.of("immersiveengineering")),
        Map.entry("com.natamus.treeharvester_common_forge.events.LeafEvents", List.of("treeharvester")),
        Map.entry("com.simibubi.create.content.trains.track.TrackPropagator", List.of("create")),
        Map.entry("com.simibubi.create.content.trains.graph.TrackGraph", List.of("create")),
        Map.entry("com.simibubi.create.content.trains.GlobalRailwayManager", List.of("create")),
        Map.entry("com.simibubi.create.content.trains.graph.TrackGraphSync", List.of("create")),
        Map.entry("com.simibubi.create.content.trains.entity.Train", List.of("create")),
        Map.entry("com.simibubi.create.content.trains.graph.EdgePointManager", List.of("create")),
        Map.entry("com.simibubi.create.content.trains.signal.SignalPropagator", List.of("create")),
        Map.entry("com.simibubi.create.content.trains.track.TrackTargetingBehaviour", List.of("create")),
        Map.entry("com.simibubi.create.content.trains.signal.TrackEdgePoint", List.of("create")),
        Map.entry("com.simibubi.create.content.trains.signal.SignalBoundary", List.of("create")),
        Map.entry("com.simibubi.create.content.trains.station.GlobalStation", List.of("create")),
        Map.entry("com.simibubi.create.content.trains.graph.EdgeData", List.of("create")),
        // Thread-safe SavedData backing maps (avoid per-unit SavedData lane serialization across regions).
        Map.entry("com.portingdeadmods.cable_facades.data.helper.LevelFacadeMap", List.of("cable_facades")),
        Map.entry("com.portingdeadmods.cable_facades.data.helper.ChunkFacadeMap", List.of("cable_facades")),
        Map.entry("net.puffish.skillsmod.server.data.ServerData", List.of("puffish_skills")),
        Map.entry("earth.terrarium.adastra.common.handlers.PlanetHandler", List.of("ad_astra")));

    /**
     * The synchronized methods of rustcore.free.FabricApiSync that were not found in their target (game classes: the methods come from
     * a Fabric API module): the module and what is missing. "" means none was found, which is a problem only with the module loaded.
     */
    private static final Map<Hook, String[]> SYNC = new ConcurrentHashMap<>();

    /** Called by the mixin plugin with the result of rustcore.free.FabricApiSync.apply; null means every method was found. */
    public static void synced(String mixin, String target, String module, String missing) {
        Hook hook = new Hook(mixin, target.replace('/', '.'));
        if (missing == null) SYNC.remove(hook);
        else SYNC.put(hook, new String[] {module, missing});
    }

    /**
     * the sync hooks that were applied with a method missing, or found no method although their module is loaded. The
     * scan counts the roots of SYNCED_IN_FREE as Free only on the strength of these hooks, so free regions do not start while one is
     * known (Global.verdictNow). A target class not loaded yet is not known here; FreeCheck's first audit reports it later.
     */
    public static List<String> syncProblems() {
        List<String> out = new ArrayList<>();
        for (Map.Entry<Hook, String[]> e : SYNC.entrySet()) {
            String[] sync = e.getValue();
            if (!sync[1].isEmpty() || anyLoaded(List.of(sync[0])))
                out.add(simple(e.getKey().mixin) + " in " + e.getKey().target + ": " + (sync[1].isEmpty() ? "no method to synchronize although " + sync[0] + " is loaded" : sync[1]));
        }
        return out;
    }

    /**
     * Mixins (by simple name) on game classes whose remap = false handlers name methods that other mods add to that class: the mods, by
     * mod id. PoiColumnsMixin: getWithinChunkColumn and getInChunkColumn, added to SectionStorage by the ai.poi mixins of the Lithium
     * family. A handler whose methods are all absent counts only while one of the mods is loaded; one method present always counts.
     */
    private static final Map<String, List<String>> ADDED_BY = Map.of(
        "PoiColumnsMixin", List.of("lithium", "radium", "harium", "canary"),
        // Level.getLoadedExistingBlockEntity, added by Lithium's world.block_entity_retrieval mixins.
        "LithiumBlockEntityMixin", List.of("lithium", "radium", "harium", "canary"));

    /** Problems of the hooks of ADDED_BY whose methods are all absent; see {@link #ownedProblem}. */
    private static final Map<Hook, String> OWNED = new ConcurrentHashMap<>();

    private Hooks() {}

    /**
     * Whether one of the mods is loaded. Only at run time, once the loader knows its mods (Platform touches game classes); true when the
     * mod list cannot be read, so the hook is reported rather than skipped. An id that ends with * stands for every id with that start.
     */
    static boolean anyLoaded(List<String> mods) {
        try {
            return anyLoaded(mods, rustcore.Platform.get().modIds());
        } catch (RuntimeException | LinkageError e) {
            return true;
        }
    }

    static boolean anyLoaded(List<String> mods, java.util.Collection<String> ids) {
        for (String id : mods) {
            if (id.endsWith("*")) {
                String start = id.substring(0, id.length() - 1);
                for (String loaded : ids) if (loaded.startsWith(start)) return true;
            } else if (ids.contains(id)) return true;
        }
        return false;
    }

    /** Called for every mixin and target before any class is changed. Returns whether the mixin may be used. */
    public static boolean use(String mixin, String target) {
        boolean region = mixin.contains(".mixin.region.");
        // This one exists without regions too, but the workers depend on it: it lets them walk a copy.
        if (INSTALLED && (region || mixin.endsWith(".mixin.EntitySectionMixin"))) SEEN.put(new Hook(mixin, target.replace('/', '.')), "not applied");
        if (!INSTALLED && CELLS_IN_FREE && region) {
            // The parts hooks only act on prototype workers (Phase.worker()); the free regions copy the parts themselves (SafeMaps).
            if (mixin.endsWith(PHASE_HOOK) || mixin.endsWith(".region.forge.PartsMixin") || mixin.endsWith(".region.fabric.PartsMixin")) return false;
            SEEN.put(new Hook(mixin, target.replace('/', '.')), "not applied");
            return true;
        }
        return INSTALLED || !region;
    }

    /** For the free regions (rustcore.mixin.free), which the mixin plugin lets in only with -Druby.regions=free. */
    public static void expect(String mixin, String target) {
        SEEN.put(new Hook(mixin, target.replace('/', '.')), "not applied");
    }

    /** The hooks of rustcore.mixin.free that are missing or not called by their target. */
    public static List<String> missingFree() {
        List<String> out = new ArrayList<>();
        boolean any = false;
        for (Hook hook : SEEN.keySet()) {
            // With the cells the prototype hooks are needed too (CELLS_IN_FREE); the test mod may be absent.
            boolean cellsHook = CELLS_IN_FREE && (hook.mixin.contains(".mixin.region.") || hook.mixin.contains(".mixin.cells.")) && !hook.target.startsWith("hordelab.");
            if (!hook.mixin.contains(".mixin.free.") && !cellsHook) continue;
            if (hook.mixin.contains(".mixin.free.")) any = true;
            try {
                Class.forName(hook.target, false, Hooks.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
                // A @Pseudo mixin names classes of other mods that may be absent (BorderListenersMixin names the Lithium and the Canary
                // class); an absent one has no code to hook, but only while the mods that own it are not loaded (PSEUDO_OWNERS). With
                // one of them loaded the class was renamed or moved, and the hook is missing. A class that is there but fails to load is
                // always reported.
                if (e instanceof ClassNotFoundException && pseudo(hook.mixin)) {
                    // Current Fabric builds fuels via events, without the old mutable times cache.
                    if (hook.target.equals("net.fabricmc.fabric.impl.content.registry.FuelRegistryImpl")
                            && Hooks.class.getClassLoader().getResource("net/fabricmc/fabric/api/registry/FuelRegistryEvents.class") != null) continue;
                    List<String> owners = PSEUDO_OWNERS.get(hook.target);
                    if (owners != null && !anyLoaded(owners)) {
                        // A fork of the mod under another mod id with the class moved too would also land here: DEBUG, once per target.
                        if (DEBUGGED.add(hook.target)) org.slf4j.LoggerFactory.getLogger("ruby").debug("[ruby] hook target {} (of the @Pseudo {}) is absent and none of {} is loaded: "
                                + "no hook needed; a fork of one of them under another mod id would also show here", hook.target, simple(hook.mixin), owners);
                        continue;
                    }
                    out.add(hook.target + " (target of the @Pseudo " + hook.mixin.substring(hook.mixin.lastIndexOf('.') + 1) + ") is absent although "
                        + (owners == null ? "no owning mod is known for it" : "one of " + owners + " is loaded") + ": " + e);
                    continue;
                }
                out.add(hook.target + " cannot be loaded: " + e);
                continue;
            }
            String problem = SEEN.get(hook);
            if (!problem.isEmpty()) out.add(hook.mixin.substring(hook.mixin.lastIndexOf('.') + 1) + " in " + hook.target + ": " + problem);
            String owned = ownedProblem(hook);
            if (owned != null) out.add(simple(hook.mixin) + " in " + hook.target + ": " + owned);
            String[] sync = SYNC.get(hook);
            if (sync != null && (!sync[1].isEmpty() || anyLoaded(List.of(sync[0]))))
                out.add(simple(hook.mixin) + " in " + hook.target + ": " + (sync[1].isEmpty() ? "no method to synchronize although " + sync[0] + " is loaded" : sync[1]));
        }
        if (!any) out.add("the mixin plugin reported no free hook at all");
        return out;
    }

    /** For the hooks of the cells (rustcore.mixin.cells), which have a plugin of their own: they are checked like the region hooks. */
    public static boolean watch(String mixin, String target) {
        SEEN.put(new Hook(mixin, target.replace('/', '.')), "not applied");
        return true;
    }

    /** Called when all mixins of a class are in. The handler alone proves nothing, the original method has to call it. */
    public static void applied(String mixin, String target, ClassNode node, IMixinInfo info) {
        Hook hook = new Hook(mixin, target.replace('/', '.'));
        if (!SEEN.containsKey(hook)) return;
        StringBuilder problem = new StringBuilder();
        // C9: the free and the prototype hooks have handlers of the same name on the same target (rustcore$move, rustcore$read, ...), so
        // a call counts only when the called method was merged from this mixin (Mixin marks each with MixinMerged); one without the mark
        // counts as before.
        Map<String, String> mergedFrom = new java.util.HashMap<>();
        for (MethodNode method : node.methods) {
            String from = mergedFrom(method);
            if (from != null) mergedFrom.put(method.name, from.replace('/', '.'));
        }
        String self = mixin.replace('/', '.');
        ClassNode mixinNode = info.getClassNode(ClassReader.SKIP_CODE);
        boolean remapOff = remapOff(mixinNode);
        StringBuilder owned = new StringBuilder();
        boolean ownedByMods = ADDED_BY.containsKey(simple(self));
        boolean anyHooked = false;
        java.util.List<String> absent = new java.util.ArrayList<>();
        for (MethodNode handler : mixinNode.methods) {
            Want want = wanted(handler, node, remapOff);
            if (want.count == 0) continue;
            int calls = 0;
            for (MethodNode method : node.methods) {
                for (AbstractInsnNode i = method.instructions.getFirst(); i != null; i = i.getNext()) {
                    if (i instanceof MethodInsnNode call && call.owner.equals(node.name) && call.name.endsWith("$" + handler.name)
                        && self.equals(mergedFrom.getOrDefault(call.name, self))) calls++;
                }
            }
            if (calls > 0) anyHooked = true;
            if (calls >= want.count) continue;
            String line = handler.name + " is called " + calls + " times instead of " + want.count + "; ";
            // None of the methods is in the target, and other mods add them (ADDED_BY): reported only once one of those mods is loaded,
            // and not when another handler of this mixin hooked the mod's current methods (the absent ones belong to another version).
            if (want.none && ownedByMods) absent.add(line);
            else problem.append(line);
        }
        if (!anyHooked) for (String line : absent) owned.append(line);
        SEEN.put(hook, problem.toString());
        if (owned.isEmpty()) OWNED.remove(hook);
        else OWNED.put(hook, owned.toString());
    }

    /** The class name without its package. */
    private static String simple(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    /**
     * The problems of the hooks whose literal method names (remap = false) are all absent from a game class to which other mods add
     * those methods, so with none of the mods loaded there is nothing to hook. Reported only when one of the mods (ADDED_BY) is loaded.
     */
    private static String ownedProblem(Hook hook) {
        String p = OWNED.get(hook);
        if (p == null || p.isEmpty()) return null;
        List<String> mods = ADDED_BY.get(simple(hook.mixin));
        if (mods != null && !anyLoaded(mods)) return null;
        return p + "(the methods are absent although one of " + mods + " is loaded)";
    }

    /** The mixin named by the MixinMerged mark of a method in the finished class, or null without the mark. */
    public static String mergedFrom(MethodNode method) {
        if (method.visibleAnnotations == null) return null;
        for (AnnotationNode a : method.visibleAnnotations) {
            if (!a.desc.endsWith("/MixinMerged;") || a.values == null) continue;
            for (int i = 0; i + 1 < a.values.size(); i += 2) {
                if (a.values.get(i).equals("mixin") && a.values.get(i + 1) instanceof String name) return name;
            }
        }
        return null;
    }

    /**
     * What a handler needs: count, the calls the target must have; none, true when its method names are literal (remap = false) and none
     * of them is in the target.
     */
    private record Want(int count, boolean none) {}

    /**
     * How many calls of the handler the target must have: one per name in its method list. A handler of a mixin with remap = false (at
     * the mixin or the handler) whose list is one naming group, one method in several namings (a Mojang name and its SRG m_NNN_ and
     * intermediary method_NNN forms, as BorderListenersMixin lists them for a mod's own class), can only hook the namings the target
     * really has: there the literal names are the names in the class, so only those count. If none of them is in the target, all of
     * them count, so a renamed or missing method is still reported. A list of different methods (PoiColumnsMixin, PathLabMixin) counts
     * every name.
     */
    private static Want wanted(MethodNode handler, ClassNode target, boolean mixinRemapOff) {
        if (handler.visibleAnnotations == null) return new Want(0, false);
        for (AnnotationNode a : handler.visibleAnnotations) {
            if (!a.desc.endsWith("/injection/Inject;") && !a.desc.endsWith("/injection/Redirect;")) continue;
            List<?> methods = null;
            boolean remapOff = mixinRemapOff;
            int require = -1;
            for (int i = 0; i + 1 < a.values.size(); i += 2) {
                if (a.values.get(i).equals("method") && a.values.get(i + 1) instanceof List<?> l) methods = l;
                if (a.values.get(i).equals("remap") && Boolean.FALSE.equals(a.values.get(i + 1))) remapOff = true;
                if (a.values.get(i).equals("require") && a.values.get(i + 1) instanceof Integer r) require = r;
            }
            if (methods == null) return new Want(1, false);
            // A lower require lists methods of which only some exist in a given version (ServerLoopMixin on 1.21.9).
            if (!remapOff) return new Want(require > 0 ? Math.min(require, methods.size()) : methods.size(), false);
            int present = 0;
            for (Object m : methods) if (m instanceof String s && has(target, s)) present++;
            if (namingGroup(methods) && present > 0) return new Want(present, false);
            // A mod's renamed method (lithium$getInChunkColumn for getInChunkColumn): the old and the new name are one method, of which a
            // mod has one form; each such method needs its forms that are present, or one call if none is (still reported).
            Map<String, Integer> forms = new java.util.LinkedHashMap<>();
            for (Object m : methods) {
                if (!(m instanceof String s)) continue;
                int p = s.indexOf('(');
                String name = p < 0 ? s : s.substring(0, p);
                String base = name.substring(name.lastIndexOf('$') + 1);
                forms.merge(base, has(target, s) ? 1 : 0, Integer::sum);
            }
            int want = 0;
            // A method of another generation of the mod (present elsewhere in the list) is not required.
            for (int n : forms.values()) want += n > 0 || present == 0 ? Math.max(1, n) : 0;
            return new Want(want, present == 0);
        }
        return new Want(0, false);
    }

    /**
     * Whether the names are one method in several namings: exactly one plain (Mojang) name, and besides it at most one SRG name (m_NNN_,
     * f_NNN_) and at most one intermediary name (method_NNN, field_NNN), at least one of the two.
     */
    private static boolean namingGroup(List<?> methods) {
        if (methods.size() < 2) return false;
        int plain = 0, srg = 0, intermediary = 0;
        for (Object m : methods) {
            if (!(m instanceof String s)) return false;
            int p = s.indexOf('(');
            String name = p < 0 ? s : s.substring(0, p);
            if (name.matches("[mf]_[0-9]+_")) srg++;
            else if (name.matches("(method|field)_[0-9]+")) intermediary++;
            else plain++;
        }
        return plain == 1 && srg <= 1 && intermediary <= 1;
    }

    /** Whether the class has a method of this selector: a name, or a name with its descriptor. */
    private static boolean has(ClassNode target, String selector) {
        int p = selector.indexOf('(');
        String name = p < 0 ? selector : selector.substring(0, p);
        String desc = p < 0 ? null : selector.substring(p);
        for (MethodNode m : target.methods) if (m.name.equals(name) && (desc == null || m.desc.equals(desc))) return true;
        return false;
    }

    /** remap = false on the @Mixin annotation (it is kept in the class file, not visible at run time). */
    private static boolean remapOff(ClassNode mixin) {
        for (List<AnnotationNode> list : java.util.Arrays.asList(mixin.visibleAnnotations, mixin.invisibleAnnotations)) {
            if (list == null) continue;
            for (AnnotationNode a : list) {
                if (!a.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;") || a.values == null) continue;
                for (int i = 0; i + 1 < a.values.size(); i += 2) if (a.values.get(i).equals("remap") && Boolean.FALSE.equals(a.values.get(i + 1))) return true;
            }
        }
        return false;
    }

    /**
     * Whether the mixin class is @Pseudo: its targets are classes of other mods that may be absent. Read from the class file, so the
     * mixin class is not loaded. False when it cannot be read.
     */
    private static boolean pseudo(String mixin) {
        try (java.io.InputStream in = Hooks.class.getClassLoader().getResourceAsStream(mixin.replace('.', '/') + ".class")) {
            if (in == null) return false;
            ClassNode n = new ClassNode();
            new ClassReader(in).accept(n, ClassReader.SKIP_CODE);
            for (List<AnnotationNode> list : java.util.Arrays.asList(n.visibleAnnotations, n.invisibleAnnotations)) {
                if (list == null) continue;
                for (AnnotationNode a : list) if (a.desc.equals("Lorg/spongepowered/asm/mixin/Pseudo;")) return true;
            }
        } catch (java.io.IOException | RuntimeException e) {
            return false;
        }
        return false;
    }

    /** Loads every class with a hook and names the hooks which are not there. */
    static List<String> missing() {
        List<String> missing = new ArrayList<>();
        if (SEEN.isEmpty()) missing.add("the mixin plugin reported no hook at all");
        for (Hook hook : SEEN.keySet()) {
            try {
                Class.forName(hook.target, false, Hooks.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
                // The test mod may be absent.
                if (!hook.target.startsWith("hordelab.")) missing.add(hook.target + " cannot be loaded: " + e);
                continue;
            }
            String problem = SEEN.get(hook);
            if (!problem.isEmpty()) missing.add(hook.mixin.substring(hook.mixin.lastIndexOf('.') + 1) + " in " + hook.target + ": " + problem);
            String owned = ownedProblem(hook);
            if (owned != null) missing.add(simple(hook.mixin) + " in " + hook.target + ": " + owned);
        }
        return missing;
    }

    static int count() {
        return SEEN.size();
    }
}
