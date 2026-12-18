package rustcore.free;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Admits the natural-spawn prefilter only when bytecode checks prove it matches vanilla predicates. */
public final class SpawnAudit {
    private SpawnAudit() {}

    private static final StringBuilder PROBLEMS = new StringBuilder();
    private static volatile String nearbyName, firstCallName;
    private static volatile String firstCallOwner, chunkMapName, distanceName;
    private static volatile boolean chunkMapSeen, distanceSeen, levelSeen;

    /** Called by the mixin plugin after all mixins on a target class are applied. */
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

    /** Returns null if the prefilter is exact, or the refusal reason; call after level classes load. */
    public static synchronized String refusal() {
        if (!chunkMapSeen || !distanceSeen || !levelSeen) return "classes not audited (ChunkMap " + chunkMapSeen + ", DistanceManager " + distanceSeen + ", ServerLevel " + levelSeen + ")";
        if (PROBLEMS.length() > 0) return PROBLEMS.toString().trim();
        if (nearbyName == null || !nearbyName.equals(firstCallName))
            return "anyPlayerCloseEnoughForSpawning does not begin with the hasPlayersNearby test (" + firstCallName + " against " + nearbyName + ")";
        // Owner must be DistanceManager or ChunkMap's inner DistanceManager subclass.
        String owner = firstCallOwner;
        if (owner == null || !(owner.equals(distanceName) || chunkMapName != null && owner.startsWith(chunkMapName + "$")))
            return "anyPlayerCloseEnoughForSpawning tests " + owner + "." + firstCallName + ", not DistanceManager " + distanceName;
        return null;
    }

    private static synchronized void problem(String p) {
        PROBLEMS.append(p).append("; ");
    }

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

    /** Returns true if the method has no MixinMerged overwrite, invokedynamic, or mixin handler calls. */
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

    /** Verifies anyPlayerCloseEnoughForSpawning starts with pos.toLong() -> (J)Z -> IFNE; ICONST_0; IRETURN. */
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

    private static AbstractInsnNode real(AbstractInsnNode i) {
        while (i != null && i.getOpcode() < 0) i = i.getNext();
        return i;
    }
}
