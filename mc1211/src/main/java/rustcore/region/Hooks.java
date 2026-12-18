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

/** Tracks required mixin hooks and verifies they are called in finished target classes.
 * Must not touch game classes early because the mixin plugin calls it during class loading. */
public final class Hooks {
    public static final String ASKED = System.getProperty(rustcore.RubyProperties.key("ruby.regions"), "free").trim().toLowerCase(Locale.ROOT);
    public static final boolean INSTALLED = List.of("on", "shadow", "split", "parallel").contains(ASKED);
    public static final boolean CELLS_IN_FREE = rustcore.cells.Switch.ON && rustcore.free.Free.ON && "free".equals(rustcore.free.Free.MODE);
    private static final String PHASE_HOOK = ".mixin.region.ServerLevelPhaseMixin";

    private record Hook(String mixin, String target) {}

    private static final Map<Hook, String> SEEN = new ConcurrentHashMap<>();

    private static final List<String> LITHIUM = List.of("lithium", "radium", "harium");
    private static final List<String> CANARY = List.of("canary");

    private static final java.util.Set<String> DEBUGGED = ConcurrentHashMap.newKeySet();
    /** Owning mod IDs per @Pseudo mixin target; absent targets are skipped only when none of their owning mods is loaded. */
    private static final Map<String, List<String>> PSEUDO_OWNERS = Map.ofEntries(
        Map.entry("alternate.current.wire.WireHandler", List.of("alternate-current", "alternate_current")),
        Map.entry("me.jellysquid.mods.lithium.common.world.listeners.WorldBorderListenerOnceMulti", List.of("radium", "harium")),
        Map.entry("net.caffeinemc.mods.lithium.common.world.listeners.WorldBorderPositionListenerMulti", List.of("lithium")),
        Map.entry("com.abdelaziz.canary.common.world.listeners.WorldBorderListenerOnceMulti", CANARY),
        Map.entry("dev.shadowsoffire.fastbench.util.SlotUpdateManager", List.of("fastbench")),
        Map.entry("mcjty.incontrol.rules.support.RuleCache", List.of("incontrol")),
        Map.entry("mcjty.incontrol.rules.support.RuleCache$CachePerWorld", List.of("incontrol")),
        Map.entry("net.pinkcats.createlazytick.helper.RecipeCacheTool$1", List.of("createlazytick")),
        Map.entry("net.pinkcats.createlazytick.helper.RecipeCacheTool$2", List.of("createlazytick")),
        Map.entry("net.pinkcats.createlazytick.helper.RecipeCacheTool$3", List.of("createlazytick")),
        Map.entry("net.fabricmc.fabric.impl.content.registry.FuelRegistryImpl", List.of("fabric-content-registries-v0")),
        Map.entry("net.fabricmc.fabric.impl.content.registry.FlammableBlockRegistryImpl", List.of("fabric-content-registries-v0")),
        Map.entry("net.fabricmc.fabric.impl.transfer.item.InventoryStorageImpl", List.of("fabric-transfer-api-v1")),
        Map.entry("net.fabricmc.fabric.impl.transfer.item.ComposterWrapper", List.of("fabric-transfer-api-v1")),
        Map.entry("net.fabricmc.fabric.impl.transfer.fluid.CauldronStorage", List.of("fabric-transfer-api-v1")),
        Map.entry("carpet.utils.CarpetProfiler", List.of("carpet")),
        Map.entry("dev.dubhe.gugle.carpet.tools.player.FakePlayerAutoFish", List.of("gca")),
        Map.entry("com.ishland.c2me.fixes.worldgen.threading_issues.common.CheckedThreadLocalRandom", List.of("c2me*")),
        Map.entry("com.ishland.c2me.rewrites.chunksystem.common.statuses.ReadFromDisk", List.of("c2me-rewrites-chunk-system", "c2me_rewrites_chunk_system")),
        Map.entry("com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerAccessible", List.of("c2me-rewrites-chunk-system", "c2me_rewrites_chunk_system")),
        Map.entry("com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerAccessibleChunkSending", List.of("c2me-rewrites-chunk-system", "c2me_rewrites_chunk_system")),
        Map.entry("com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerBlockTicking", List.of("c2me-rewrites-chunk-system", "c2me_rewrites_chunk_system")),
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
        Map.entry("com.portingdeadmods.cable_facades.data.helper.LevelFacadeMap", List.of("cable_facades")),
        Map.entry("com.portingdeadmods.cable_facades.data.helper.ChunkFacadeMap", List.of("cable_facades")),
        Map.entry("net.puffish.skillsmod.server.data.ServerData", List.of("puffish_skills")),
        Map.entry("earth.terrarium.adastra.common.handlers.PlanetHandler", List.of("ad_astra")));

    /** FabricApiSync targets with missing synchronized methods (empty string means none found). */
    private static final Map<Hook, String[]> SYNC = new ConcurrentHashMap<>();

    public static void synced(String mixin, String target, String module, String missing) {
        Hook hook = new Hook(mixin, target.replace('/', '.'));
        if (missing == null) SYNC.remove(hook);
        else SYNC.put(hook, new String[] {module, missing});
    }

    public static List<String> syncProblems() {
        List<String> out = new ArrayList<>();
        for (Map.Entry<Hook, String[]> e : SYNC.entrySet()) {
            String[] sync = e.getValue();
            if (!sync[1].isEmpty() || anyLoaded(List.of(sync[0])))
                out.add(simple(e.getKey().mixin) + " in " + e.getKey().target + ": " + (sync[1].isEmpty() ? "no method to synchronize although " + sync[0] + " is loaded" : sync[1]));
        }
        return out;
    }

    /** Mixins targeting methods added by other mods; absent methods are reported only when an owning mod is loaded. */
    private static final Map<String, List<String>> ADDED_BY = Map.of(
        "PoiColumnsMixin", List.of("lithium", "radium", "harium", "canary"),
        "LithiumBlockEntityMixin", List.of("lithium", "radium", "harium", "canary"));

    private static final Map<Hook, String> OWNED = new ConcurrentHashMap<>();

    private Hooks() {}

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

    /** Mixin plugin gate: records expected hooks and returns whether the mixin may apply. */
    public static boolean use(String mixin, String target) {
        boolean region = mixin.contains(".mixin.region.");
        if (INSTALLED && (region || mixin.endsWith(".mixin.EntitySectionMixin"))) SEEN.put(new Hook(mixin, target.replace('/', '.')), "not applied");
        if (!INSTALLED && CELLS_IN_FREE && region) {
            if (mixin.endsWith(PHASE_HOOK) || mixin.endsWith(".region.forge.PartsMixin") || mixin.endsWith(".region.fabric.PartsMixin")) return false;
            SEEN.put(new Hook(mixin, target.replace('/', '.')), "not applied");
            return true;
        }
        return INSTALLED || !region;
    }

    public static void expect(String mixin, String target) {
        SEEN.put(new Hook(mixin, target.replace('/', '.')), "not applied");
    }

    /** Returns problems for free-region hooks that are missing or not invoked by their targets. */
    public static List<String> missingFree() {
        List<String> out = new ArrayList<>();
        boolean any = false;
        for (Hook hook : SEEN.keySet()) {
            boolean cellsHook = CELLS_IN_FREE && (hook.mixin.contains(".mixin.region.") || hook.mixin.contains(".mixin.cells.")) && !hook.target.startsWith("hordelab.");
            if (!hook.mixin.contains(".mixin.free.") && !cellsHook) continue;
            if (hook.mixin.contains(".mixin.free.")) any = true;
            try {
                Class.forName(hook.target, false, Hooks.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
                if (e instanceof ClassNotFoundException && pseudo(hook.mixin)) {
                    // Current Fabric builds fuels via events, without the old mutable times cache.
                    if (hook.target.equals("net.fabricmc.fabric.impl.content.registry.FuelRegistryImpl")
                            && Hooks.class.getClassLoader().getResource("net/fabricmc/fabric/api/registry/FuelRegistryEvents.class") != null) continue;
                    List<String> owners = PSEUDO_OWNERS.get(hook.target);
                    if (owners != null && !anyLoaded(owners)) {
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

    public static boolean watch(String mixin, String target) {
        SEEN.put(new Hook(mixin, target.replace('/', '.')), "not applied");
        return true;
    }

    /** Verifies after mixin application that each handler is actually called in the target class. */
    public static void applied(String mixin, String target, ClassNode node, IMixinInfo info) {
        Hook hook = new Hook(mixin, target.replace('/', '.'));
        if (!SEEN.containsKey(hook)) return;
        StringBuilder problem = new StringBuilder();
        // Match calls by MixinMerged source so handlers sharing a name across mixins do not cross-count.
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

    private static String simple(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static String ownedProblem(Hook hook) {
        String p = OWNED.get(hook);
        if (p == null || p.isEmpty()) return null;
        List<String> mods = ADDED_BY.get(simple(hook.mixin));
        if (mods != null && !anyLoaded(mods)) return null;
        return p + "(the methods are absent although one of " + mods + " is loaded)";
    }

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

    private record Want(int count, boolean none) {}

    /** Counts required calls; for remap=false naming groups, only present names count unless none exist. */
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
            // Group renamed forms (e.g. mod$method) by base name; require each present form, or one if none exist.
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

    private static boolean has(ClassNode target, String selector) {
        int p = selector.indexOf('(');
        String name = p < 0 ? selector : selector.substring(0, p);
        String desc = p < 0 ? null : selector.substring(p);
        for (MethodNode m : target.methods) if (m.name.equals(name) && (desc == null || m.desc.equals(desc))) return true;
        return false;
    }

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

    /** Reads @Pseudo from the mixin class file without loading the mixin class. */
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

    static List<String> missing() {
        List<String> missing = new ArrayList<>();
        if (SEEN.isEmpty()) missing.add("the mixin plugin reported no hook at all");
        for (Hook hook : SEEN.keySet()) {
            try {
                Class.forName(hook.target, false, Hooks.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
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
