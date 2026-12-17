package rustcore.mixin;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import rustcore.Mode;
import rustcore.region.Hooks;

/** The shadow counters sit on busy methods, so only shadow mode gets them. The hooks of the regions have a switch of their own. */
public final class Plugin implements IMixinConfigPlugin {
    @Override
    public void onLoad(String mixinPackage) {}

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    private static boolean sharedManager(String mixin) {
        return mixin.endsWith(".free.WaypointManagerMixin") || mixin.endsWith(".free.DebugSynchronizersMixin")
            || mixin.endsWith(".free.DebugSubscribersMixin") || mixin.endsWith(".free.AttributeTrackSamplerMixin")
            || mixin.endsWith(".free.EnvironmentValueMixin");
    }

    @Override
    public boolean shouldApplyMixin(String target, String mixin) {
        // Hooks of the free regions exist in free mode (the default), and then the barrier hooks do not (Hooks.INSTALLED is false).
        // The adapters for optimisation mods (free.optimod, @Pseudo) target classes of other mods: they are expected like the other free
        // hooks, and an absent target is skipped only while the mod that owns it is not loaded (Hooks.PSEUDO_OWNERS).
        if (mixin.contains(".mixin.free.")) {
            if (!rustcore.free.Free.ON && !(Hooks.INSTALLED && sharedManager(mixin))) return false;
            if (mixin.contains(".optimod.") && !rustcore.mods.IndexTargets.allow(mixin)) return false;
            Hooks.expect(mixin, target);
            return true;
        }
        // The getNearestEntity override would hide other mods' changes to the EntityGetter default in every mode, and since N8 it only counted
        // tests before calling the plain search, so no mode applies it (N18).
        if (mixin.endsWith(".mixin.ServerLevelMixin")) return false;
        // ChunkStatusMixin only moves SURFACE and CARVERS off the chunk worker (Steps.java). C2ME's MixinChunkStatus @Overwrites
        // ChunkStatus.generate at priority 1100 and Steps already leaves those steps to C2ME, so skip the mixin when C2ME is present.
        if (mixin.endsWith(".mixin.ChunkStatusMixin") && hasResource("com/ishland/c2me/threading/worldgen/mixin/MixinChunkStatus.class")) return false;
        // Lithium redirects the same iterator call with require = 1; which of two equal priorities wins depends on apply order.
        if (mixin.endsWith(".mixin.EntitySectionAllMixin") && (hasResource("net/caffeinemc/mods/lithium/mixin/alloc/entity_iteration/EntitySectionMixin.class")
            || hasResource("me/jellysquid/mods/lithium/mixin/alloc/entity_iteration/EntitySectionMixin.class"))) return false;
        return Hooks.use(mixin, target) && (Mode.CURRENT == Mode.SHADOW || !mixin.contains(".Shadow"));
    }

    private static boolean hasResource(String resource) {
        ClassLoader[] loaders = {Plugin.class.getClassLoader(), Thread.currentThread().getContextClassLoader()};
        for (ClassLoader l : loaders) if (l != null && l.getResource(resource) != null) return true;
        try {
            org.spongepowered.asm.service.MixinService.getService().getBytecodeProvider()
                .getClassNode(resource.substring(0, resource.length() - 6).replace('/', '.'), false);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    @Override
    public void acceptTargets(Set<String> mine, Set<String> others) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}

    @Override
    public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {
        // Synchronize every public entry point, including intermediary names and bridge methods.
        if (sharedManager(mixin)) {
            // Lock cache reads and invalidation, never biome or chunk queries.
            boolean valueCache = mixin.endsWith(".free.EnvironmentValueMixin");
            if (valueCache) {
                // Positional samplers read the generation outside the cache lock.
                for (var f : node.fields) {
                    int skip = org.objectweb.asm.Opcodes.ACC_FINAL | org.objectweb.asm.Opcodes.ACC_STATIC;
                    if (f.desc.equals("I") && (f.access & skip) == 0) f.access |= org.objectweb.asm.Opcodes.ACC_VOLATILE;
                }
            }
            for (var m : node.methods) {
                if (valueCache && !m.desc.startsWith("()")) continue;
                int skip = org.objectweb.asm.Opcodes.ACC_STATIC | org.objectweb.asm.Opcodes.ACC_ABSTRACT;
                if ((m.access & (skip | org.objectweb.asm.Opcodes.ACC_PUBLIC)) == org.objectweb.asm.Opcodes.ACC_PUBLIC
                        && !m.name.startsWith("<")) m.access |= org.objectweb.asm.Opcodes.ACC_SYNCHRONIZED;
            }
        }
        Hooks.applied(mixin, target, node, info);
        // Free mode with Fabric API: the methods that touch Fabric API state shared by the regions get synchronized (FabricApiSync).
        String module = rustcore.free.FabricApiSync.module(mixin);
        if (module != null) Hooks.synced(mixin, target, module, rustcore.free.FabricApiSync.apply(mixin, node));
        if (mixin.endsWith(".mixin.free.optimod.C2meChunkStepsMixin")) rustcore.free.C2meSteps.report(target, rustcore.free.C2meSteps.rewrite(node));
        // S2: NavigationsMixin (priority 2000, free mode only) is applied after ServerCore's ServerLevelMixin: its counter goes per region.
        if (mixin.endsWith(".mixin.free.NavigationsMixin")) {
            int n = rustcore.free.IceAndSnowRewrite.rewrite(node);
            if (n > 0) org.slf4j.LoggerFactory.getLogger("ruby").info("[free] S2: ServerCore's ice-and-snow counter made per region ({} accesses in {})", n, target);
        }
        // HolderSet.Direct caches only an immutable set. Match the erased type on both loaders.
        if (mixin.endsWith(".IngredientMixin")) for (var field : node.fields)
            if (field.desc.equals("Ljava/util/Set;") && (field.access & (org.objectweb.asm.Opcodes.ACC_STATIC
                    | org.objectweb.asm.Opcodes.ACC_FINAL)) == 0) field.access |= org.objectweb.asm.Opcodes.ACC_VOLATILE;
        // A3: the finished classes of the spawn checks, for the pre-filter of FreeLevel.eligible.
        if (mixin.contains(".mixin.free.")) rustcore.free.SpawnAudit.applied(mixin, node);
    }
}
