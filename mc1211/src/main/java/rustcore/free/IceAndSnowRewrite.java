package rustcore.free;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * S2, ServerCore (optimizations.ticking.chunk.random, ServerLevelMixin): {@code servercore$currentIceAndSnowTick} is one int on the level.
 * tickChunks sets it to one nextInt(16) of level.random at its start ({@code servercore$resetIceAndSnowTick}) and every tickChunk takes
 * {@code counter++ & 15} in place of vanilla's {@code random.nextInt(16)} for ice and snow. Free mode calls the reset at the start of each
 * region's chunk part (ChunkTickCompat.startChunks) and region threads tick chunks at once, so they raced on the one int and each reset
 * moved every other region's phase.
 *
 * <p>Called by rustcore.mixin.Plugin after the mixins of ServerLevel are applied (only in free mode). Every read and write of the field
 * in ServerLevel's code (ServerCore's merged reset and redirect) is wrapped: a read gives the counter of the region the thread ticks
 * ({@link ChunkTickCompat#iceGet}), a write also goes there ({@link ChunkTickCompat#iceTake}). Outside region ticks the field itself is
 * used as before. So each region has ServerCore's counter for its own chunk part: reset by its own draw at the start, +1 per tickChunk
 * of its own, which for one region is exactly ServerCore's sequence. Without ServerCore the field is not there and nothing changes.
 * -Druby.free.iceAndSnow=off keeps the shared field.
 */
public final class IceAndSnowRewrite {
    private IceAndSnowRewrite() {}

    static final boolean ON = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.iceAndSnow", false));
    /** ChunkTickCompat's internal name, from this class's own (the Fabric copy is moved to another package). */
    private static final String OWNER = IceAndSnowRewrite.class.getName().replace('.', '/').replace("IceAndSnowRewrite", "ChunkTickCompat");

    /** Number of field accesses wrapped in the last call (for the log of the caller). */
    public static int rewrite(ClassNode node) {
        if (!ON) return 0;
        int n = 0;
        for (MethodNode m : node.methods) {
            if (m.name.equals("<init>") || m.instructions == null) continue;
            int here = 0;
            for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext()) {
                if (!(i instanceof FieldInsnNode f) || !f.owner.equals(node.name) || !f.desc.equals("I") || !f.name.contains("currentIceAndSnowTick")) continue;
                if (f.getOpcode() == Opcodes.GETFIELD) {
                    // level -> level level -> level value -> value
                    InsnList before = new InsnList();
                    before.add(new InsnNode(Opcodes.DUP));
                    m.instructions.insertBefore(f, before);
                    m.instructions.insert(f, new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "iceGet", "(Ljava/lang/Object;I)I", false));
                    here++;
                } else if (f.getOpcode() == Opcodes.PUTFIELD) {
                    // level value -> level value level value -> level value -> (field written)
                    InsnList before = new InsnList();
                    before.add(new InsnNode(Opcodes.DUP2));
                    before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "iceTake", "(Ljava/lang/Object;I)V", false));
                    m.instructions.insertBefore(f, before);
                    here++;
                }
            }
            if (here > 0) {
                m.maxStack += 2;
                n += here;
            }
        }
        return n;
    }
}
