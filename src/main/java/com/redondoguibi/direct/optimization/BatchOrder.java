package com.redondoguibi.direct.optimization;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Draw order for batched render types, the idea of Iris's {@code GraphTranslucencyRenderOrderManager} reimplemented:
 * each render type belongs to a class drawn in a fixed order (opaque, then decals, then translucent), and inside a
 * class the order must keep every "used before" relation seen inside one model. When an entity draws its base
 * texture and then an overlay at the same depth (villager profession, horse markings, collars), the overlay must
 * still come after the base once all models of the frame are grouped by type.
 *
 * <p>Inside a group (one entity or block entity) consecutive uses of two types of the same class add an edge
 * {@code previous -> next}. Uses outside any group are treated as one long group, so their order is kept as it was.
 * The order is a topological sort that prefers the type first used earliest (so without constraints it is simply the
 * order of first use); a cycle (A before B in one model, B before A in another) is broken at the type first used
 * earliest, which keeps the first relation seen. Pure Java, no Minecraft types: keys are compared by identity.
 *
 * @param <K> render type (any identity-compared key in tests)
 */
public final class BatchOrder<K> {
    public static final int CLASSES = 3;

    private final Map<K, Node<K>> nodes = new IdentityHashMap<>();
    private final List<List<Node<K>>> byClass = new ArrayList<>(CLASSES);
    private final Node<?>[] previous = new Node<?>[CLASSES];
    private int nextOrdinal;
    private boolean inGroup;

    private static final class Node<K> {
        final K key;
        final int ordinal, type;
        final List<Node<K>> successors = new ArrayList<>(2);
        int incoming;

        Node(K key, int ordinal, int type) {
            this.key = key;
            this.ordinal = ordinal;
            this.type = type;
        }
    }

    public BatchOrder() {
        for (int i = 0; i < CLASSES; i++) byClass.add(new ArrayList<>());
    }

    /** Start of one model (entity or block entity): relations from earlier models are not carried over. */
    public void startGroup() {
        java.util.Arrays.fill(previous, null);
        inGroup = true;
    }

    public void endGroup() {
        java.util.Arrays.fill(previous, null);
        inGroup = false;
    }

    public boolean inGroup() { return inGroup; }

    /** A batched use of {@code key}, which belongs to {@code type} (0 opaque, 1 decal, 2 translucent). */
    @SuppressWarnings("unchecked")
    public void use(K key, int type) {
        if (type < 0 || type >= CLASSES) throw new IllegalArgumentException("class " + type);
        Node<K> node = nodes.get(key);
        if (node == null) {
            node = new Node<>(key, nextOrdinal++, type);
            nodes.put(key, node);
            byClass.get(type).add(node);
        } else if (node.type != type) {
            throw new IllegalStateException("render type changed class: " + key);
        }
        Node<K> before = (Node<K>) previous[type];
        if (before != null && before != node && !before.successors.contains(node)) {
            before.successors.add(node);
            node.incoming++;
        }
        previous[type] = node;
    }

    public boolean isEmpty() { return nodes.isEmpty(); }

    public int size() { return nodes.size(); }

    /** Every type used since the last {@link #reset()}, in draw order: class by class, then topologically. */
    public List<K> order() {
        List<K> out = new ArrayList<>(nodes.size());
        for (int type = 0; type < CLASSES; type++) sortClass(byClass.get(type), out);
        return out;
    }

    private static <K> void sortClass(List<Node<K>> members, List<K> out) {
        if (members.isEmpty()) return;
        int[] incoming = new int[members.size()];
        Map<Node<K>, Integer> slot = new IdentityHashMap<>();
        for (int i = 0; i < members.size(); i++) {
            Node<K> node = members.get(i);
            incoming[i] = node.incoming;
            slot.put(node, i);
        }
        // Members are kept in first-use order, so the slot index is the tie-break.
        PriorityQueue<Integer> ready = new PriorityQueue<>();
        boolean[] done = new boolean[members.size()];
        for (int i = 0; i < incoming.length; i++) if (incoming[i] == 0) ready.add(i);
        int emitted = 0, firstPending = 0;
        while (emitted < members.size()) {
            Integer next = ready.poll();
            if (next == null) {
                // Cycle: release the earliest-used type still waiting, keeping the first relation seen.
                while (done[firstPending]) firstPending++;
                next = firstPending;
                incoming[next] = 0;
            } else if (done[next]) {
                continue;
            }
            done[next] = true;
            emitted++;
            Node<K> node = members.get(next);
            out.add(node.key);
            for (Node<K> successor : node.successors) {
                int index = slot.get(successor);
                if (!done[index] && --incoming[index] == 0) ready.add(index);
            }
        }
    }

    public void reset() {
        nodes.clear();
        for (List<Node<K>> list : byClass) list.clear();
        java.util.Arrays.fill(previous, null);
        nextOrdinal = 0;
    }
}
