package rustcore.free;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pinned areas of one level: boxes of sections whose land must always belong to one region, so that a machine inside
 * is never ticked by two region threads. Boxes that overlap or touch (sections at most 1 apart, which covers block boxes that touch)
 * form one group. Immutable; the Server thread gives a new one to {@link Land#setPins}.
 */
public final class Pins {
    public static final Pins NONE = new Pins(new HashMap<>(), new long[0][]);

    /** Section to group number. */
    private final Map<Long, Integer> group;
    /** The sections of each group. */
    private final long[][] sections;

    private Pins(Map<Long, Integer> group, long[][] sections) {
        this.group = group;
        this.sections = sections;
    }

    public boolean isEmpty() {
        return sections.length == 0;
    }

    /** The group of a section, or -1 when it is not pinned. */
    public int group(long section) {
        Integer g = group.get(section);
        return g == null ? -1 : g;
    }

    public boolean pinned(long section) {
        return group.containsKey(section);
    }

    public int groups() {
        return sections.length;
    }

    public long[] sections(int g) {
        return sections[g];
    }

    public int size() {
        return group.size();
    }

    /** One box: sections sx1..sx2, sz1..sz2, inclusive, in any order. */
    public static int[] box(int sx1, int sz1, int sx2, int sz2) {
        return new int[] {Math.min(sx1, sx2), Math.min(sz1, sz2), Math.max(sx1, sx2), Math.max(sz1, sz2)};
    }

    /** A key for comparing two lists of boxes: equal keys give equal pins. */
    public static long[] signature(List<int[]> boxes) {
        long[] out = new long[boxes.size() * 2];
        long[][] pairs = new long[boxes.size()][];
        for (int i = 0; i < boxes.size(); i++) {
            int[] b = boxes.get(i);
            pairs[i] = new long[] {((long) b[0] << 32) | (b[1] & 0xffffffffL), ((long) b[2] << 32) | (b[3] & 0xffffffffL)};
        }
        Arrays.sort(pairs, (a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        for (int i = 0; i < pairs.length; i++) {
            out[2 * i] = pairs[i][0];
            out[2 * i + 1] = pairs[i][1];
        }
        return out;
    }

    /** Groups the boxes (see the class comment). Boxes are from {@link #box}. */
    public static Pins of(List<int[]> boxes) {
        if (boxes.isEmpty()) return NONE;
        int n = boxes.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        // Section to the first box that covers it.
        Map<Long, Integer> box = new HashMap<>();
        for (int i = 0; i < n; i++) {
            int[] b = boxes.get(i);
            for (int x = b[0]; x <= b[2]; x++) {
                for (int z = b[1]; z <= b[3]; z++) {
                    Integer old = box.putIfAbsent(Land.key(x, z), i);
                    if (old != null) union(parent, old, i);
                }
            }
        }
        for (Map.Entry<Long, Integer> e : box.entrySet()) {
            int x = Land.sx(e.getKey()), z = Land.sz(e.getKey());
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    Integer o = box.get(Land.key(x + dx, z + dz));
                    if (o != null) union(parent, o, e.getValue());
                }
            }
        }
        Map<Integer, Integer> number = new HashMap<>();
        Map<Long, Integer> group = new HashMap<>();
        List<List<Long>> lists = new ArrayList<>();
        for (Map.Entry<Long, Integer> e : box.entrySet()) {
            int root = find(parent, e.getValue());
            Integer g = number.get(root);
            if (g == null) {
                g = lists.size();
                number.put(root, g);
                lists.add(new ArrayList<>());
            }
            group.put(e.getKey(), g);
            lists.get(g).add(e.getKey());
        }
        long[][] sections = new long[lists.size()][];
        for (int g = 0; g < sections.length; g++) {
            List<Long> l = lists.get(g);
            sections[g] = new long[l.size()];
            for (int i = 0; i < l.size(); i++) sections[g][i] = l.get(i);
        }
        return new Pins(group, sections);
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a), rb = find(parent, b);
        if (ra != rb) parent[Math.max(ra, rb)] = Math.min(ra, rb);
    }
}
