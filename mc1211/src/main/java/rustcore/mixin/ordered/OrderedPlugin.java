package rustcore.mixin.ordered;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import rustcore.ordered.Kind;
import rustcore.ordered.OrderedFlag;

/**
 * The hooks of ordered parallel exist only with -Druby.ordered=on or audit, and only for kinds that are on
 *. With the switch off no mixin of this config applies. Owner: part C.
 */
public final class OrderedPlugin implements IMixinConfigPlugin {
    @Override
    public void onLoad(String mixinPackage) {}

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String target, String mixin) {
        String name = mixin.substring(mixin.lastIndexOf('.') + 1);
        // The level's entity loop when no region mode owns it: for ordered on, and for the lockstep hash also with ordered off.
        // (Read as a property here: WorldHash itself loads game classes.)
        if (name.equals("OrderedLoopMixin")) {
            boolean hash = !System.getProperty(rustcore.RubyProperties.key("ruby.ordered.hash"), "").trim().isEmpty();
            return (OrderedFlag.ON || hash) && !rustcore.region.Hooks.INSTALLED && !rustcore.free.Free.ON;
        }
        if (!OrderedFlag.ON) return false;
        if (name.equals("RandomGuardMixin")) return OrderedFlag.AUDIT;
        if (name.equals("SlabFeetMixin")) return OrderedFlag.kind(Kind.SLAB) && none(FEET_CLASH);
        if (name.startsWith("Slab")) return OrderedFlag.kind(Kind.SLAB);
        // Part B: the accessors of kind pathspec (PathRequest.predict, PathSpec).
        if (name.startsWith("PathSpec")) return OrderedFlag.kind(Kind.PATHSPEC);
        if (name.equals("EntityCollidersMixin")) return OrderedFlag.kind(Kind.COLLIDERS) && none(COLLIDE_CLASH);
        if (name.equals("CollidableCountMixin")) return OrderedFlag.kind(Kind.COLLIDERS);
        return false;
    }

    /**
     * Mixins of other mods that inject at the very calls our redirects replace. Two @Redirects of one call, or an INVOKE_ASSIGN on
     * a call that is already redirected, fail by apply order; these configs set defaultRequire = 1, so the server would not start.
     * The scanner gate closes the kind anyway where they apply, so leaving ours out costs nothing. Present in the jar is enough (a
     * mixin switched off in the mod's own options still counts). Logs through slf4j directly: RustCore would load game classes.
     */
    private static final String[] COLLIDE_CLASH = {
        // Lithium 0.11 (Fabric) and Radium 0.12 (Forge, same package): @Redirect getEntityCollisions in collide (getEntitiesLater).
        "me/jellysquid/mods/lithium/mixin/entity/collisions/movement/EntityMixin.class",
        // Lithium 0.16+ (1.21.x, both loaders): same redirect (postponeGetEntities).
        "net/caffeinemc/mods/lithium/mixin/entity/collisions/movement/EntityMixin.class",
        // Canary 0.3 (Forge).
        "com/abdelaziz/canary/mixin/entity/collisions/movement/EntityMixin.class"};
    /** INVOKE_ASSIGN on Level.getBlockState in getFeetBlockState (onBlockCached). */
    private static final String[] FEET_CLASH = {
        "me/jellysquid/mods/lithium/mixin/entity/collisions/unpushable_cramming/EntityMixin.class",
        "net/caffeinemc/mods/lithium/mixin/entity/collisions/unpushable_cramming/EntityMixin.class",
        "com/abdelaziz/canary/mixin/entity/collisions/unpushable_cramming/EntityMixin.class",
        // Sable (Create Propulsion, 1.21.1): @Redirect of the same Level.getBlockState call in getInBlockState, priority 1100.
        "dev/ryanhcode/sable/mixin/entity/entity_sublevel_collision/EntityMixin.class"};

    private static boolean none(String[] resources) {
        for (String r : resources) {
            if (present(r)) {
                org.slf4j.LoggerFactory.getLogger("ruby").info("[ruby] ordered: {} is present, the redirect at the same call is left out", r);
                return false;
            }
        }
        return true;
    }

    private static boolean present(String resource) {
        ClassLoader[] loaders = {OrderedPlugin.class.getClassLoader(), Thread.currentThread().getContextClassLoader()};
        for (ClassLoader l : loaders) if (l != null && l.getResource(resource) != null) return true;
        try {
            // Raw bytes, no transformer (a mixin class must never be transformed or loaded).
            org.spongepowered.asm.service.MixinService.getService().getBytecodeProvider().getClassNode(resource.substring(0, resource.length() - 6).replace('/', '.'), false);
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
    public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
}
