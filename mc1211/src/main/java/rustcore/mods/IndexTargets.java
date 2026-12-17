package rustcore.mods;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.*;
import org.slf4j.LoggerFactory;
import static org.objectweb.asm.Opcodes.*;

/** Check optional adapters before Mixin resolves any of their shadows or injection points. */
public final class IndexTargets {
    private static final String TRAINS = "com/simibubi/create/content/trains/";
    private static final String GRAPH = TRAINS + "graph/";
    private static final String WIRES = "blusunrize/immersiveengineering/api/wires/";
    private static final String MC = "net/minecraft/";
    private static final String TG = GRAPH + "TrackGraph", SYNC = GRAPH + "TrackGraphSync", MANAGER = TRAINS + "GlobalRailwayManager";
    private static final String GW = WIRES + "GlobalWireNetwork", LW = WIRES + "LocalWireNetwork", CP = WIRES + "ConnectionPoint";
    private static final String TICK = WIRES + "localhandlers/IWorldTickable";
    private static final String LEAF = "com/natamus/treeharvester_common_forge/events/LeafEvents";
    private static final String CREATE = "com/simibubi/create/Create", IE = "blusunrize/immersiveengineering/ImmersiveEngineering";
    private static final String MAP = "Ljava/util/Map;", SET = "Ljava/util/Set;", LIST = "Ljava/util/List;";
    private static final String LEVEL = d(MC + "world/level/Level");
    private static final String CHUNK = d(MC + "world/level/ChunkPos");
    private static final String POS = d(MC + "core/BlockPos");
    private static final String COLLECTION = "Ljava/util/Collection;";
    private static final String OBJ = "Ljava/lang/Object;";
    private static final String TO_ARRAY = "(Ljava/util/function/IntFunction;)[Ljava/lang/Object;";
    private static final String SEND_FULL = "(" + d(TG) + d(MC + "server/level/ServerPlayer") + ")V";
    private static final int INSTANCE = ACC_STATIC | ACC_ABSTRACT | ACC_NATIVE;
    private static final Map<Group, Boolean> CHECKED = new ConcurrentHashMap<>();
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    enum Group {
        RAIL("Create", CREATE, TG), PACKETS("Create", CREATE, SYNC, MANAGER),
        WIRE("Immersive Engineering", IE, GW, LW), LEAVES("Tree Harvester", LEAF);
        final String mod;
        final String[] markers;
        Group(String mod, String... markers) { this.mod = mod; this.markers = markers; }
    }

    @FunctionalInterface interface Resources {
        InputStream open(String internalName) throws IOException;
    }

    public static boolean allow(String mixin) {
        Group g = switch (mixin.substring(mixin.lastIndexOf('.') + 1)) {
            case "CreateRailIndexMixin" -> Group.RAIL;
            case "CreateGraphSyncMixin", "CreateLoginMixin" -> Group.PACKETS;
            case "IeGlobalWiresMixin", "IeLocalWiresMixin" -> Group.WIRE;
            case "TreeHarvesterLeavesMixin" -> Group.LEAVES;
            default -> null;
        };
        return g == null || CHECKED.computeIfAbsent(g, group -> check(group, IndexTargets::resource, reason -> {
            if (WARNED.add(group.mod)) LoggerFactory.getLogger("ruby").warn(
                    "[ruby] {} adapter does not match ({}); skipping its incompatible hooks", group.mod, reason);
        }));
    }

    static boolean check(Group group, Resources source, Consumer<String> warning) {
        try {
            boolean installed = false;
            for (String marker : group.markers) {
                try (InputStream in = source.open(marker)) {
                    if (in != null) { installed = true; break; }
                }
            }
            if (!installed) return false;
            switch (group) {
                case RAIL -> rail(source);
                case PACKETS -> packets(source);
                case WIRE -> wires(source);
                case LEAVES -> method(read(source, LEAF), "onWorldTick", "(" + d(MC + "server/level/ServerLevel") + ")V", ACC_STATIC, 0);
            }
            return true;
        } catch (IOException | RuntimeException | LinkageError e) {
            warning.accept(group.name() + ": " + e.getMessage());
            return false;
        }
    }

    private static InputStream resource(String name) {
        String path = name + ".class";
        InputStream in = IndexTargets.class.getClassLoader().getResourceAsStream(path);
        if (in != null) return in;
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        return loader == null ? null : loader.getResourceAsStream(path);
    }

    private static ClassNode read(Resources source, String name) throws IOException {
        try (InputStream in = source.open(name)) {
            need(in != null, "missing class " + name);
            ClassNode out = new ClassNode();
            new ClassReader(in).accept(out, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            need(name.equals(out.name), "wrong class at " + name);
            return out;
        }
    }

    private static String d(String internal) { return "L" + internal + ";"; }

    private static void need(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException(reason);
    }

    private static MethodNode method(ClassNode owner, String name, String desc, int require, int forbid) {
        List<MethodNode> found = owner.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc)).toList();
        need(found.size() == 1, owner.name + "." + name + desc);
        MethodNode m = found.getFirst();
        need((m.access & require) == require && (m.access & forbid) == 0, "access to " + owner.name + "." + name);
        return m;
    }

    private static MethodNode hook(ClassNode owner, String name, String desc) {
        MethodNode m = method(owner, name, desc, 0, INSTANCE);
        // Existing name-only Mixin selectors would also hit any new overload.
        if (!name.equals("<init>")) need(owner.methods.stream().filter(x -> x.name.equals(name)).count() == 1, "overloaded " + name);
        return m;
    }

    private static void field(ClassNode owner, String name, String desc, int require, int forbid) {
        need(owner.fields.stream().anyMatch(f -> f.name.equals(name) && f.desc.equals(desc)
                && (f.access & require) == require && (f.access & (ACC_STATIC | forbid)) == 0), owner.name + "." + name);
    }

    private static List<AbstractInsnNode> code(MethodNode m) {
        List<AbstractInsnNode> code = new ArrayList<>();
        for (AbstractInsnNode i : m.instructions) if (i.getOpcode() >= 0) code.add(i);
        return code;
    }

    private static boolean call(AbstractInsnNode i, String owner, String name, String desc) {
        return i instanceof MethodInsnNode m && m.owner.equals(owner) && m.name.equals(name) && m.desc.equals(desc);
    }

    private static boolean fieldInsn(AbstractInsnNode i, int op, String owner, String name, String desc) {
        return i instanceof FieldInsnNode f && f.getOpcode() == op && f.owner.equals(owner) && f.name.equals(name) && f.desc.equals(desc);
    }

    private static List<Integer> calls(List<AbstractInsnNode> code, String owner, String name, String desc, int count) {
        List<Integer> found = new ArrayList<>();
        for (int i = 0; i < code.size(); i++) if (call(code.get(i), owner, name, desc)) found.add(i);
        need(found.size() == count, owner + "." + name + ": expected " + count + ", found " + found.size());
        return found;
    }

    private static int one(List<AbstractInsnNode> code, String owner, String name, String desc) {
        return calls(code, owner, name, desc, 1).getFirst();
    }

    private static int jump(List<AbstractInsnNode> code, int i, int opcode) {
        need(i >= 0 && i < code.size() && code.get(i) instanceof JumpInsnNode && code.get(i).getOpcode() == opcode, "loop branch");
        AbstractInsnNode target = ((JumpInsnNode) code.get(i)).label;
        while (target != null && target.getOpcode() < 0) target = target.getNext();
        int index = code.indexOf(target);
        need(index >= 0, "loop branch target");
        return index;
    }

    private static boolean var(AbstractInsnNode n, int opcode, int slot) {
        return n instanceof VarInsnNode v && v.getOpcode() == opcode && v.var == slot;
    }

    private static int local(List<AbstractInsnNode> code, int index, int opcode) {
        need(index >= 0 && index < code.size() && code.get(index) instanceof VarInsnNode && code.get(index).getOpcode() == opcode,
                "expected a local variable");
        return ((VarInsnNode) code.get(index)).var;
    }

    private static void receiver(List<AbstractInsnNode> code, int i, String owner, String field, String desc) {
        need(i >= 2 && var(code.get(i - 2), ALOAD, 0) && fieldInsn(code.get(i - 1), GETFIELD, owner, field, desc), "receiver " + field);
    }

    private static void exit(List<AbstractInsnNode> code, int opcode, int count) {
        need(code.stream().filter(x -> x.getOpcode() == opcode).count() == count
                && code.getLast().getOpcode() == opcode, "return site");
    }

    private static void packets(Resources source) throws IOException {
        ClassNode sync = read(source, SYNC), manager = read(source, MANAGER);
        field(sync, "queuedPackets", LIST, 0, ACC_PRIVATE);
        field(manager, "sync", d(SYNC), ACC_PUBLIC, 0);
        method(sync, "flushGraphPacket", "()V", ACC_PRIVATE, INSTANCE);
        MethodNode server = hook(sync, "serverTick", "()V");
        need((server.access & ACC_PUBLIC) != 0, "public serverTick");
        List<AbstractInsnNode> tick = code(server);
        int flush = one(tick, SYNC, "flushGraphPacket", "()V");
        int get = one(tick, "java/util/List", "iterator", "()Ljava/util/Iterator;");
        int has = one(tick, "java/util/Iterator", "hasNext", "()Z");
        int next = one(tick, "java/util/Iterator", "next", "()" + OBJ);
        int clear = one(tick, "java/util/List", "clear", "()V");
        int roll = one(tick, SYNC, "sendRollCall", "()V");
        receiver(tick, get, SYNC, "queuedPackets", LIST);
        receiver(tick, clear, SYNC, "queuedPackets", LIST);
        int iterator = local(tick, get + 1, ASTORE);
        need(flush == 1 && get < has && next == has + 3 && var(tick.get(has - 1), ALOAD, iterator)
                && var(tick.get(next - 1), ALOAD, iterator)
                && jump(tick, has + 1, IFEQ) == clear - 2 && jump(tick, clear - 3, GOTO) == has - 1 && clear < roll,
                "queued packet traversal or roll call order");
        calls(tick, "java/util/Iterator", "remove", "()V", 0);
        // The waiting packets go out at the head of playerLogin, so it does not matter which loop or lambda sends the full graphs.
        hook(manager, "playerLogin", "(" + d(MC + "world/entity/player/Player") + ")V");
        method(sync, "sendFullGraphTo", SEND_FULL, 0, INSTANCE);
    }

    private static void rail(Resources source) throws IOException {
        String nodeType = GRAPH + "TrackNode", location = GRAPH + "TrackNodeLocation", edgeType = GRAPH + "TrackEdge";
        String turnType = TRAINS + "track/BezierConnection", vec = MC + "world/phys/Vec3", box = MC + "world/phys/AABB";
        String discovered = location + "$DiscoveredLocation", levelAccessor = d(MC + "world/level/LevelAccessor");
        ClassNode graph = read(source, TG), node = read(source, nodeType), loc = read(source, location);
        ClassNode edge = read(source, edgeType), turn = read(source, turnType), subclass = read(source, discovered);
        field(graph, "nodes", MAP, 0, ACC_FINAL);
        field(graph, "connectionsByNode", MAP, 0, ACC_FINAL);
        field(edge, "turn", d(turnType), 0, 0);
        need((node.access & ACC_PUBLIC) != 0 && (loc.access & ACC_PUBLIC) != 0 && (turn.access & ACC_PUBLIC) != 0,
                "rail reflection classes");
        List<AbstractInsnNode> getLocation = code(method(node, "getLocation", "()" + d(location), ACC_PUBLIC, INSTANCE));
        need(getLocation.size() == 3 && var(getLocation.getFirst(), ALOAD, 0)
                && fieldInsn(getLocation.get(1), GETFIELD, nodeType, "location", d(location))
                && getLocation.getLast().getOpcode() == ARETURN, "rail node location accessor");
        method(loc, "getLocation", "()" + d(vec), ACC_PUBLIC, INSTANCE);
        need(location.equals(subclass.superName) && subclass.methods.stream().noneMatch(m -> m.name.equals("getLocation")),
                "discovered location must use the same accessor");
        method(turn, "getBounds", "()" + d(box), ACC_PUBLIC, INSTANCE);
        method(turn, "isPrimary", "()Z", ACC_PUBLIC, INSTANCE);

        List<AbstractInsnNode> init = code(hook(graph, "<init>", "(Ljava/util/UUID;)V"));
        exit(init, RETURN, 1);
        need(init.stream().anyMatch(n -> fieldInsn(n, PUTFIELD, TG, "nodes", MAP))
                && init.stream().anyMatch(n -> fieldInsn(n, PUTFIELD, TG, "connectionsByNode", MAP)), "rail map initialization");
        List<AbstractInsnNode> connect = code(hook(graph, "connectNodes", "(" + levelAccessor + d(discovered) + d(discovered) + d(turnType) + ")V"));
        String put = "(" + d(nodeType) + d(nodeType) + d(edgeType) + ")Z";
        List<AbstractInsnNode> putEdge = code(hook(graph, "putConnection", put));
        one(putEdge, "java/util/Map", "computeIfAbsent", "(" + OBJ + "Ljava/util/function/Function;)" + OBJ);
        one(putEdge, "java/util/Map", "put", "(" + OBJ + OBJ + ")" + OBJ);
        List<AbstractInsnNode> transferAll = code(hook(graph, "transferAll", "(" + d(TG) + ")V"));
        List<AbstractInsnNode> transferOne = code(hook(graph, "transfer", "(" + levelAccessor + d(nodeType) + d(TG) + ")V"));
        String forEach = "(Ljava/util/function/BiConsumer;)V";
        int moveAll = precedingFieldCall(transferAll, TG, "connectionsByNode", MAP, "java/util/Map", "forEach", forEach, 3);
        MethodNode outerMove = lambda(graph, transferAll.get(moveAll - 1), "(" + d(TG) + d(nodeType) + MAP + ")V");
        List<AbstractInsnNode> outerMoveCode = code(outerMove);
        int inner = one(outerMoveCode, "java/util/Map", "forEach", forEach);
        MethodNode innerMove = lambda(graph, outerMoveCode.get(inner - 1),
                "(" + d(TG) + d(nodeType) + d(nodeType) + d(edgeType) + ")V");
        one(code(innerMove), TG, "putConnection", put);
        precedingFieldCall(transferAll, TG, "connectionsByNode", MAP, "java/util/Map", "clear", "()V", 1);
        precedingFieldCall(transferOne, TG, "connectionsByNode", MAP, "java/util/Map", "put", "(" + OBJ + OBJ + ")" + OBJ, 3);
        precedingFieldCall(transferOne, TG, "connectionsByNode", MAP, "java/util/Map", "remove", "(" + OBJ + ")" + OBJ, 2);

        fieldUsers(graph, TG, "connectionsByNode", MAP, Map.ofEntries(Map.entry("<init>", 1L),
                Map.entry("removeNode", 4L), Map.entry("transferAll", 2L), Map.entry("transfer", 2L),
                Map.entry("getConnectionsFrom", 1L), Map.entry("connectNodes", 1L), Map.entry("disconnectNodes", 2L),
                Map.entry("putConnection", 1L), Map.entry("resolveIntersectingEdgeGroups", 2L), Map.entry("write", 1L)));
        List<Integer> values = calls(connect, "java/util/Map", "values", "()" + COLLECTION, 2);
        int world = values.get(0), nodes = values.get(1);
        need(fieldInsn(connect.get(world - 1), GETFIELD, MANAGER, "trackNetworks", MAP)
                && fieldInsn(connect.get(nodes - 1), GETFIELD, TG, "nodes", MAP)
                && call(connect.get(world + 1), "java/util/Collection", "iterator", "()Ljava/util/Iterator;")
                && call(connect.get(nodes + 1), "java/util/Collection", "iterator", "()Ljava/util/Iterator;"),
                "ordinal 1 must be the node walk");
        int worldIterator = local(connect, world + 2, ASTORE);
        int nodeIterator = local(connect, nodes + 2, ASTORE);
        int worldMore = world + 4, nodeMore = nodes + 4;
        need(var(connect.get(worldMore - 1), ALOAD, worldIterator)
                && var(connect.get(nodeMore - 1), ALOAD, nodeIterator)
                && call(connect.get(worldMore), "java/util/Iterator", "hasNext", "()Z")
                && call(connect.get(nodeMore), "java/util/Iterator", "hasNext", "()Z"),
                "graph and node iterator sources");
        int graphLocal = local(connect, worldMore + 5, ASTORE);
        need(var(connect.get(nodes - 2), ALOAD, graphLocal), "node map of the graph being visited");
        int worldEnd = jump(connect, worldMore + 1, IFEQ), nodeEnd = jump(connect, nodeMore + 1, IFEQ);
        need(nodeEnd == worldEnd - 1 && jump(connect, nodeEnd, GOTO) == worldMore - 1,
                "node loop must return to the all-graph loop");
        String cross = "(" + d(nodeType) + d(nodeType) + d(edgeType) + d(nodeType) + d(nodeType) + ")" + COLLECTION;
        int intersect = one(connect, edgeType, "getIntersection", cross);
        int entries = one(connect, "java/util/Map", "entrySet", "()" + SET);
        int entryMore = entries + 4;
        need(call(connect.get(entries + 1), "java/util/Set", "iterator", "()Ljava/util/Iterator;")
                && call(connect.get(entryMore), "java/util/Iterator", "hasNext", "()Z")
                && jump(connect, entryMore + 1, IFEQ) == nodeEnd - 1
                && jump(connect, nodeEnd - 1, GOTO) == nodeMore - 1,
                "edge loop must return to the candidate node loop");
        List<Integer> puts = calls(connect, TG, "putConnection", put, 2);
        List<Integer> dimensions = calls(connect, edgeType, "isInterDimensional", "()Z", 2);
        List<Integer> turns = calls(connect, edgeType, "isTurn", "()Z", 2);
        int primary = one(connect, turnType, "isPrimary", "()Z");
        need(nodes < entries && entries < dimensions.getFirst() && dimensions.getLast() < turns.getFirst()
                && turns.getLast() < primary && primary < intersect && intersect < puts.getFirst()
                && dimensionGate(connect, entries, intersect, location),
                "candidate graphs must still run the original edge filters before crossing");

        // Curves reject an unrelated box before sampling; straight pairs are intersected as bounded XZ segments.
        List<AbstractInsnNode> crossing = code(method(edge, "getIntersection", cross, ACC_PUBLIC, INSTANCE));
        List<Integer> bounds = calls(crossing, turnType, "getBounds", "()" + d(box), 2);
        int lineBox = one(crossing, box, "intersects", "(" + d(vec) + d(vec) + ")Z");
        int curveBox = one(crossing, box, "intersects", "(" + d(box) + ")Z");
        List<Integer> ranged = calls(crossing, "net/createmod/catnip/math/VecHelper", "intersectRanged",
                "(" + d(vec).repeat(4) + d(MC + "core/Direction$Axis") + ")[D", 3);
        calls(crossing, location, "getLocation", "()" + d(vec), 4);
        one(crossing, edgeType, "getIntersection", cross);
        need(ranged.getFirst() < bounds.getFirst() && bounds.getFirst() < lineBox && lineBox < ranged.get(1)
                && ranged.get(1) < bounds.getLast() && bounds.getLast() < curveBox && curveBox < ranged.getLast(),
                "curve bounds must precede segment intersection");
        boxGuard(crossing, lineBox);
        boxGuard(crossing, curveBox);
        for (int i : ranged) need(fieldInsn(crossing.get(i - 1), GETSTATIC, MC + "core/Direction$Axis", "Y",
                d(MC + "core/Direction$Axis")), "crossings must project onto XZ");
    }

    private static int precedingFieldCall(List<AbstractInsnNode> code, String owner, String name, String desc,
                                           String callOwner, String callName, String callDesc, int back) {
        int found = -1;
        for (int i = back; i < code.size(); i++) if (call(code.get(i), callOwner, callName, callDesc)
                && fieldInsn(code.get(i - back), GETFIELD, owner, name, desc)) {
            need(found == -1, "multiple calls off " + name + " to " + callName);
            found = i;
        }
        need(found >= 0, name + " must call " + callName);
        return found;
    }

    private static MethodNode lambda(ClassNode owner, AbstractInsnNode insn, String desc) {
        need(insn instanceof InvokeDynamicInsnNode, "missing transfer lambda");
        InvokeDynamicInsnNode dyn = (InvokeDynamicInsnNode) insn;
        need(dyn.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory") && dyn.bsmArgs.length >= 2
                && dyn.bsmArgs[1] instanceof org.objectweb.asm.Handle, "invalid transfer lambda");
        org.objectweb.asm.Handle impl = (org.objectweb.asm.Handle) dyn.bsmArgs[1];
        need(impl.getOwner().equals(owner.name) && impl.getDesc().equals(desc) && impl.getTag() == H_INVOKESTATIC,
                "unexpected transfer lambda");
        return method(owner, impl.getName(), desc, ACC_STATIC, ACC_ABSTRACT | ACC_NATIVE);
    }

    private static boolean dimensionGate(List<AbstractInsnNode> code, int from, int to, String location) {
        String key = d(MC + "resources/ResourceKey");
        for (int i = from + 1; i < to; i++) if (code.get(i).getOpcode() == IF_ACMPEQ
                && fieldInsn(code.get(i - 1), GETFIELD, location, "dimension", key)) {
            int pass = jump(code, i, IF_ACMPEQ);
            return pass > i && pass < to;
        }
        return false;
    }

    private static void boxGuard(List<AbstractInsnNode> code, int intersects) {
        need(jump(code, intersects + 1, IFNE) == intersects + 4
                && call(code.get(intersects + 2), "java/util/Collections", "emptyList", "()" + LIST)
                && code.get(intersects + 3).getOpcode() == ARETURN, "bounds rejection must return no crossings");
    }

    private static void wires(Resources source) throws IOException {
        ClassNode global = read(source, GW), local = read(source, LW), point = read(source, CP), tickable = read(source, TICK);
        need((point.access & ACC_PUBLIC) != 0 && (tickable.access & ACC_INTERFACE) != 0, "wire reflection types");
        method(tickable, "update", "(" + LEVEL + ")V", ACC_PUBLIC | ACC_ABSTRACT, ACC_STATIC);
        field(global, "localNetsByPos", MAP, ACC_PRIVATE | ACC_FINAL, 0);
        field(global, "localNetSet", SET, ACC_PRIVATE | ACC_FINAL, 0);
        field(local, "handlers", MAP, ACC_PRIVATE | ACC_FINAL, 0);
        field(local, "runNextTick", LIST, ACC_PRIVATE, ACC_FINAL);

        String globalCtor = "(Z" + d(WIRES + "proxy/IICProxyProvider") + d(WIRES + "IWireSyncManager") + ")V";
        MethodNode ctor = hook(global, "<init>", globalCtor);
        need(global.methods.stream().filter(m -> m.name.equals("<init>")).count() == 1, "global wire constructor count");
        List<AbstractInsnNode> init = code(ctor);
        exit(init, RETURN, 1);
        newField(init, GW, "localNetsByPos", MAP, "java/util/HashMap");
        newField(init, GW, "localNetSet", SET, "it/unimi/dsi/fastutil/objects/ReferenceOpenHashSet");

        List<AbstractInsnNode> access = code(method(point, "position", "()" + POS, ACC_PUBLIC, INSTANCE));
        need(access.size() == 3 && var(access.getFirst(), ALOAD, 0)
                && fieldInsn(access.get(1), GETFIELD, CP, "position", POS) && access.getLast().getOpcode() == ARETURN,
                "connector position accessor");
        field(point, "position", POS, ACC_FINAL, 0);

        // The replacement asks exactly the same position-to-chunk question as the stock walk.
        List<AbstractInsnNode> find = code(hook(global, "getAllConnectorsIn", "(" + CHUNK + ")" + COLLECTION));
        int keys = one(find, "java/util/Map", "keySet", "()" + SET);
        int position = one(find, CP, "position", "()" + POS);
        int chunk = one(find, MC + "world/level/ChunkPos", "<init>", "(" + POS + ")V");
        int equal = one(find, MC + "world/level/ChunkPos", "equals", "(" + OBJ + ")Z");
        int add = one(find, "java/util/Collection", "add", "(" + OBJ + ")Z");
        int hasConnector = one(find, "java/util/Iterator", "hasNext", "()Z");
        int nextConnector = one(find, "java/util/Iterator", "next", "()" + OBJ);
        receiver(find, keys, GW, "localNetsByPos", MAP);
        int connector = local(find, nextConnector + 2, ASTORE);
        int result = local(find, 3, ASTORE);
        need(find.getFirst() instanceof TypeInsnNode list && list.getOpcode() == NEW && list.desc.equals("java/util/ArrayList")
                && var(find.get(add - 2), ALOAD, result) && var(find.get(find.size() - 2), ALOAD, result), "chunk result list");
        need(keys < hasConnector && var(find.get(position - 1), ALOAD, connector)
                && var(find.get(position - 4), ALOAD, 1) && position + 1 == chunk && chunk + 1 == equal
                && var(find.get(add - 1), ALOAD, connector) && jump(find, equal + 1, IFEQ) == add + 2
                && jump(find, add + 2, GOTO) == hasConnector - 1 && jump(find, hasConnector + 1, IFEQ) == find.size() - 2,
                "connector chunk filter");
        exit(find, ARETURN, 1);

        List<AbstractInsnNode> update = code(hook(global, "update", "(" + LEVEL + ")V"));
        int array = one(update, "java/util/Set", "toArray", TO_ARRAY);
        receiver(update, array - 1, GW, "localNetSet", SET);
        need(update.get(array - 1) instanceof InvokeDynamicInsnNode make
                && make.desc.equals("()Ljava/util/function/IntFunction;")
                && update.get(array + 1) instanceof TypeInsnNode cast && cast.getOpcode() == CHECKCAST
                && cast.desc.equals("[" + d(LW)), "local net array");
        List<AbstractInsnNode> arrayFactory = code(lambda(global, update.get(array - 1), "(I)[" + d(LW)));
        need(arrayFactory.size() == 3 && var(arrayFactory.getFirst(), ILOAD, 0)
                && arrayFactory.get(1) instanceof TypeInsnNode e && e.getOpcode() == ANEWARRAY && e.desc.equals(LW)
                && arrayFactory.getLast().getOpcode() == ARETURN, "snapshot factory must allocate a local net array");
        int localUpdate = one(update, LW, "update", "(" + LEVEL + ")V");
        need(array < localUpdate, "local net update after snapshot");

        List<AbstractInsnNode> task = code(hook(local, "addAsFutureTask", "(Ljava/lang/Runnable;)V"));
        int queue = one(task, "java/util/List", "add", "(" + OBJ + ")Z");
        receiver(task, queue - 1, LW, "runNextTick", LIST);
        need(var(task.get(queue - 1), ALOAD, 1) && task.size() == 6, "task queue insertion");
        exit(task, RETURN, 1);
        List<AbstractInsnNode> addHandlers = code(hook(local, "addRequestedHandlers",
                "(" + d(WIRES + "localhandlers/ILocalHandlerProvider") + d(GW) + ")V"));
        one(addHandlers, "java/util/Map", "put", "(" + OBJ + OBJ + ")" + OBJ);
        exit(addHandlers, RETURN, 1);
        List<AbstractInsnNode> merge = code(hook(local, "merge", "(" + d(LW) + "Ljava/util/function/Supplier;)" + d(LW)));
        one(merge, "java/util/function/Supplier", "get", "()" + OBJ);
        calls(merge, "java/util/Map", "merge", "(" + OBJ + OBJ + "Ljava/util/function/BiFunction;)" + OBJ, 2);
        exit(merge, ARETURN, 1);

        // Skipped networks do only these empty loops and replace a private, empty list.
        List<AbstractInsnNode> loop = code(hook(local, "update", "(" + LEVEL + ")V"));
        int values = one(loop, "java/util/Map", "values", "()" + COLLECTION);
        receiver(loop, values, LW, "handlers", MAP);
        int visit = one(loop, TICK, "update", "(" + LEVEL + ")V");
        int run = one(loop, "java/lang/Runnable", "run", "()V");
        List<Integer> more = calls(loop, "java/util/Iterator", "hasNext", "()Z", 2);
        List<Integer> next = calls(loop, "java/util/Iterator", "next", "()" + OBJ, 2);
        int startTasks = jump(loop, more.get(0) + 1, IFEQ);
        need(values == 2 && visit == next.get(0) + 9
                && loop.get(visit - 2) instanceof TypeInsnNode t && t.getOpcode() == CHECKCAST && t.desc.equals(TICK)
                && loop.get(visit - 5) instanceof TypeInsnNode test && test.getOpcode() == INSTANCEOF && test.desc.equals(TICK)
                && jump(loop, visit - 4, IFEQ) == visit + 1 && jump(loop, visit + 1, GOTO) == more.get(0) - 1
                && startTasks == visit + 2 && fieldInsn(loop.get(startTasks + 1), GETFIELD, LW, "runNextTick", LIST),
                "wire handler loop");
        int taskList = local(loop, startTasks + 2, ASTORE);
        newField(loop, LW, "runNextTick", LIST, "java/util/ArrayList");
        int tasks = one(loop, "java/util/List", "iterator", "()Ljava/util/Iterator;");
        need(tasks == startTasks + 9 && var(loop.get(tasks - 1), ALOAD, taskList)
                && run == next.get(1) + 4 && jump(loop, more.get(1) + 1, IFEQ) == run + 2
                && jump(loop, run + 1, GOTO) == more.get(1) - 1 && run + 3 == loop.size(),
                "wire task loop");
        exit(loop, RETURN, 1);
        // Verify the known key addition and network registration paths use wrapper overrides.
        String mapWrite = "(" + OBJ + OBJ + ")" + OBJ;
        List<AbstractInsnNode> putLocalNet = code(method(global, "putLocalNet", "(" + d(CP) + d(LW) + ")V", 0, INSTANCE));
        int putPoint = one(putLocalNet, "java/util/Map", "put", mapWrite);
        receiver(putLocalNet, putPoint - 2, GW, "localNetsByPos", MAP);
        int addNet = one(putLocalNet, "java/util/Set", "add", "(" + OBJ + ")Z");
        receiver(putLocalNet, addNet - 1, GW, "localNetSet", SET);
        List<AbstractInsnNode> computeNet = code(method(global, "getLocalNet", "(" + d(CP) + ")" + d(LW), 0, INSTANCE));
        int compute = one(computeNet, "java/util/Map", "computeIfAbsent", "(" + OBJ + "Ljava/util/function/Function;)" + OBJ);
        receiver(computeNet, compute - 4, GW, "localNetsByPos", MAP);

        fieldUsers(local, LW, "runNextTick", LIST, Map.of("<init>", 1L, "update", 2L, "addAsFutureTask", 1L));
        fieldUsers(local, LW, "handlers", MAP, Map.ofEntries(Map.entry("<init>", 1L), Map.entry("loadConnector", 1L),
                Map.entry("unloadConnector", 1L), Map.entry("merge", 5L), Map.entry("removeConnection", 1L),
                Map.entry("removeConnector", 1L), Map.entry("addConnection", 1L), Map.entry("removeHandlersFor", 3L),
                Map.entry("addRequestedHandlers", 2L), Map.entry("update", 1L), Map.entry("getHandler", 1L),
                Map.entry("getAllHandlers", 1L)));
        fieldUsers(global, GW, "localNetsByPos", MAP, Map.ofEntries(Map.entry("<init>", 1L), Map.entry("readFromNBT", 1L),
                Map.entry("getLocalNet", 1L), Map.entry("getNullableLocalNet", 1L), Map.entry("validate", 2L),
                Map.entry("getAllConnectorsIn", 1L), Map.entry("removeConnector", 1L), Map.entry("putLocalNet", 3L),
                Map.entry("lambda$validate$", 4L)));
        fieldUsers(global, GW, "localNetSet", SET, Map.ofEntries(Map.entry("<init>", 1L), Map.entry("readFromNBT", 2L),
                Map.entry("save", 1L), Map.entry("removeConnector", 1L), Map.entry("update", 1L), Map.entry("validate", 3L),
                Map.entry("putLocalNet", 2L), Map.entry("lambda$getLocalNet$", 1L)));
    }

    private static void newField(List<AbstractInsnNode> code, String owner, String name, String desc, String implementation) {
        long writes = 0;
        for (int i = 0; i < code.size(); i++) if (fieldInsn(code.get(i), PUTFIELD, owner, name, desc)) {
            writes++;
            need(i >= 4 && var(code.get(i - 4), ALOAD, 0)
                    && code.get(i - 3) instanceof TypeInsnNode n && n.getOpcode() == NEW && n.desc.equals(implementation)
                    && code.get(i - 2).getOpcode() == DUP
                    && call(code.get(i - 1), implementation, "<init>", "()V"), "new " + name);
        }
        need(writes == 1, "initialization count for " + name);
    }

    // Inventory field users so a new mutation path cannot silently bypass index maintenance.
    private static void fieldUsers(ClassNode c, String owner, String name, String desc, Map<String, Long> expected) {
        Map<String, Long> found = new java.util.HashMap<>();
        for (MethodNode method : c.methods) for (AbstractInsnNode n : method.instructions) {
            if (!fieldInsn(n, GETFIELD, owner, name, desc) && !fieldInsn(n, PUTFIELD, owner, name, desc)) continue;
            String methodName = method.name.replaceFirst("(?<=\\$)[0-9]+$", "");
            found.merge(methodName, 1L, Long::sum);
        }
        need(found.equals(expected), "unexpected readers or writers of " + name);
    }

    private IndexTargets() {}
}

