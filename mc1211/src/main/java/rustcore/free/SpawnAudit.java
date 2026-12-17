package rustcore.free;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * A3 hook audit for the pre-filter of FreeLevel.eligible: it skips isNaturalSpawningAllowed(ChunkPos) and
 * ChunkMap.anyPlayerCloseEnoughForSpawning for a chunk when DistanceManager.hasPlayersNearby says no. That is the same result only while
 * all three are the original methods: anyPlayerCloseEnoughForSpawning must begin with "if (!distanceManager.hasPlayersNearby(pos.toLong()))
 * return false", and none of them may carry code of another mod (an overwrite, or a call into a mixin handler, whose names hold a '$').
 *
 * <p>The mixin plugin (rustcore.mixin.Plugin.postApply) hands over the finished class (all mixins of all mods in) of each target that one of
 * our invokers is on; the invoker's body names the target method as the running game names it (intermediary, SRG or official). Must not
 * touch game classes: it runs while classes are being made.
 *
 * <p>Only what mixins leave is audited: ASM changes made after our postApply (Forge coremods or ITransformers, another config plugin's
 * postApply) are not seen. Overrides in ServerLevel subclasses are not audited either; FreeLevel.eligible keeps the old path for them.
 */
public final class SpawnAudit {
    private SpawnAudit() {}

    /** Problems found; empty when the audited methods are the originals. Written by the class loading thread, read later. */
    private static final StringBuilder PROBLEMS = new StringBuilder();
    /** Runtime names: DistanceManager.hasPlayersNearby, and the one anyPlayerCloseEnoughForSpawning tests first. */
    private static volatile String nearbyName, firstCallName;
    /** Internal names: the owner of that first call, ChunkMap and DistanceManager as the running game names them. */
    private static volatile String firstCallOwner, chunkMapName, distanceName;
    private static volatile boolean chunkMapSeen, distanceSeen, levelSeen;

    /** From the mixin plugin, for every mixin of ours once all mixins of the target are in. */
    public static void applied(String mixin, ClassNode node) {
        try {
            if (mixin.endsWith(".mixin.free.ChunkMapAccess")) {
                MethodInsnNode t = invoked(node, "rustcore$playerCloseForSpawning");
                if (t == null) problem("no invoker rustcore$playerCloseForSpawning");
                else {
                    MethodNode m = method(node, t.name, t.desc);
                    if (m == null) problem("anyPlayerCloseEnoughForSpawning not found as " + t.name + t.desc);
                    else if (original(m, "anyPlayerCloseEnoughForSpawning")) firstCallName = startsWithNearbyTest(m, t.desc);
                }
                chunkMapName = node.name;
                chunkMapSeen = true;
            } else if (mixin.endsWith(".mixin.free.DistanceAccess")) {
                MethodInsnNode t = invoked(node, "rustcore$hasPlayersNearby");
                if (t == null) problem("no invoker rustcore$hasPlayersNearby");
                else {
                    MethodNode m = method(node, t.name, t.desc);
                    if (m == null) problem("hasPlayersNearby not found as " + t.name + t.desc);
                    else if (original(m, "hasPlayersNearby")) nearbyName = t.name;
                }
                distanceName = node.name;
                distanceSeen = true;
            } else if (mixin.endsWith(".mixin.free.FreeServerLevelAccess")) {
                MethodInsnNode t = invoked(node, "rustcore$naturalSpawningAllowed");
                if (t == null) problem("no invoker rustcore$naturalSpawningAllowed");
                else {
                    MethodNode m = method(node, t.name, t.desc);
                    if (m == null) problem("isNaturalSpawningAllowed not found as " + t.name + t.desc);
                    else original(m, "isNaturalSpawningAllowed");
                }
                levelSeen = true;
            }
        } catch (RuntimeException e) {
            problem("audit failed: " + e);
        }
    }

    /** Null when the pre-filter is exact; else why not. Call after the level classes are loaded (FreeLevel is made in ServerLevel's constructor). */
    public static synchronized String refusal() {
        if (!chunkMapSeen || !distanceSeen || !levelSeen) return "classes not audited (ChunkMap " + chunkMapSeen + ", DistanceManager " + distanceSeen + ", ServerLevel " + levelSeen + ")";
        if (PROBLEMS.length() > 0) return PROBLEMS.toString().trim();
        if (nearbyName == null || !nearbyName.equals(firstCallName))
            return "anyPlayerCloseEnoughForSpawning does not begin with the hasPlayersNearby test (" + firstCallName + " against " + nearbyName + ")";
        // The test must be on the DistanceManager (as declared) or on ChunkMap's own DistanceManager subclass (the field's type), which
        // vanilla does not give its own hasPlayersNearby; any other owner is another method of the same name.
        String owner = firstCallOwner;
        if (owner == null || !(owner.equals(distanceName) || chunkMapName != null && owner.startsWith(chunkMapName + "$")))
            return "anyPlayerCloseEnoughForSpawning tests " + owner + "." + firstCallName + ", not DistanceManager " + distanceName;
        return null;
    }

    private static synchronized void problem(String p) {
        PROBLEMS.append(p).append("; ");
    }

    /** The target an invoker calls (its only method call). */
    private static MethodInsnNode invoked(ClassNode node, String invoker) {
        for (MethodNode m : node.methods) {
            if (!m.name.equals(invoker)) continue;
            for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext()) if (i instanceof MethodInsnNode c) return c;
        }
        return null;
    }

    private static MethodNode method(ClassNode node, String name, String desc) {
        for (MethodNode m : node.methods) if (m.name.equals(name) && m.desc.equals(desc)) return m;
        return null;
    }

    /** No overwrite (MixinMerged on the method), no lambda, no call into a handler or other mixin-made method. */
    private static boolean original(MethodNode m, String what) {
        if (m.visibleAnnotations != null) for (AnnotationNode a : m.visibleAnnotations) {
            if (a.desc.endsWith("/MixinMerged;")) {
                problem(what + " is overwritten by a mixin");
                return false;
            }
        }
        for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof InvokeDynamicInsnNode) {
                problem(what + " has an invokedynamic");
                return false;
            }
            if (i instanceof MethodInsnNode c && c.name.indexOf('$') >= 0) {
                problem(what + " calls " + c.owner + "." + c.name);
                return false;
            }
        }
        return true;
    }

    /**
     * The name of the (J)Z method anyPlayerCloseEnoughForSpawning calls first, when the body begins as the original: only ChunkPos.toLong()
     * before it, then "IFNE; ICONST_0; IRETURN". Null otherwise.
     */
    private static String startsWithNearbyTest(MethodNode m, String desc) {
        String chunkPos = desc.substring(2, desc.indexOf(';'));
        AbstractInsnNode i = m.instructions.getFirst();
        MethodInsnNode test = null;
        for (; i != null; i = i.getNext()) {
            if (!(i instanceof MethodInsnNode c)) continue;
            if (c.owner.equals(chunkPos) && c.desc.equals("()J")) continue;
            if (!c.desc.equals("(J)Z")) {
                problem("anyPlayerCloseEnoughForSpawning calls " + c.owner + "." + c.name + c.desc + " first");
                return null;
            }
            test = c;
            break;
        }
        if (test == null) return null;
        // Its argument is the pos.toLong() result: the toLong call just before the test, or a load of the local that toLong was stored in
        // ("long l = pos.toLong();", as the original has it).
        AbstractInsnNode arg = test.getPrevious();
        while (arg != null && arg.getOpcode() < 0) arg = arg.getPrevious();
        if (!(isToLong(arg, chunkPos) || arg instanceof VarInsnNode v && v.getOpcode() == Opcodes.LLOAD && storedFromToLong(m, test, v.var, chunkPos))) {
            problem("anyPlayerCloseEnoughForSpawning's first test is not given pos.toLong()");
            return null;
        }
        AbstractInsnNode a = real(test.getNext()), b = real(a == null ? null : a.getNext()), c = real(b == null ? null : b.getNext());
        // A ternary may send the zero to a shared return rather than return it inline.
        if (c instanceof org.objectweb.asm.tree.JumpInsnNode jump && c.getOpcode() == Opcodes.GOTO) c = real(jump.label);
        if (a == null || a.getOpcode() != Opcodes.IFNE || b == null || b.getOpcode() != Opcodes.ICONST_0 || c == null || c.getOpcode() != Opcodes.IRETURN) {
            problem("anyPlayerCloseEnoughForSpawning does not return false at once without players nearby");
            return null;
        }
        firstCallOwner = test.owner;
        return test.name;
    }

    private static boolean isToLong(AbstractInsnNode i, String chunkPos) {
        return i instanceof MethodInsnNode c && c.owner.equals(chunkPos) && c.desc.equals("()J");
    }

    /** Before {@code end}, local {@code var} is stored once, right after a ChunkPos.toLong() call, and by nothing else. */
    private static boolean storedFromToLong(MethodNode m, AbstractInsnNode end, int var, String chunkPos) {
        boolean found = false;
        for (AbstractInsnNode i = m.instructions.getFirst(); i != null && i != end; i = i.getNext()) {
            if (!(i instanceof VarInsnNode v) || v.var != var || v.getOpcode() != Opcodes.LSTORE) continue;
            AbstractInsnNode p = i.getPrevious();
            while (p != null && p.getOpcode() < 0) p = p.getPrevious();
            if (found || !isToLong(p, chunkPos)) return false;
            found = true;
        }
        return found;
    }

    /** The next instruction that is not a label, line number or frame. */
    private static AbstractInsnNode real(AbstractInsnNode i) {
        while (i != null && i.getOpcode() < 0) i = i.getNext();
        return i;
    }
}
