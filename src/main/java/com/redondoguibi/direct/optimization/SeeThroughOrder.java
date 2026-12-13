package com.redondoguibi.direct.optimization;

import java.util.Arrays;

/**
 * Where see-through draws (name tags) go once a window of entity rendering is batched, so that every pixel ends as in
 * vanilla. Pure Java, no Minecraft types: {@link EntityBatching} feeds it screen rectangles and draws what it decides.
 *
 * <p>The see-through part of a name tag (the faint letters and the 25% black background) neither tests nor writes
 * depth. Vanilla draws it right after its entity, so the entities after it in the list paint over it and the ones
 * before it stay darkened. Drawing it after every entity, as one batch per render type does, darkens the entities
 * vanilla draws later: that is the darker background of the batched name tags.
 *
 * <p>Here the window is drawn in levels instead of all at once: E0, P0, E1, P1, ... where E holds units (an entity's
 * geometry before its tag, depth tested) and P holds tags (the see-through part, then what the entity drew after it:
 * the normal text, the shadow). Order only matters between things that cover a common pixel, so only overlapping
 * screen rectangles constrain levels:
 * <ul>
 * <li>a unit after a tag it overlaps goes to a later level than the tag ({@code e >= p + 1}); a tag after a unit it
 * overlaps goes to its level or later ({@code p >= e});</li>
 * <li>tags that overlap keep their list order (same phase or later);</li>
 * <li>so as not to add any reordering the plain batch does not already make, translucent geometry stays after the
 * geometry drawn before it that it overlaps, and decals stay after their own entity's earlier geometry.</li>
 * </ul>
 * Levels are the latest each item can take (everything goes to the last level unless something later needs it
 * earlier), and a window without tags needs this class not at all. Inside a phase, tags are drawn in list order and
 * their after-parts after all of them, in sub-phases: a tag whose see-through part covers an earlier tag's text starts
 * a new sub-phase, so that text is darkened as in vanilla.
 *
 * <p>Exact order costs a level per link of a chain "tag, entity behind it, that entity's own tag, entity behind that
 * one...", and rows of named entities seen from above form such chains only because each tag touches the top of its
 * own entity's head by a few pixels. {@link #setOwnSlack(float)} lets a tag ignore its own entity when they overlap by
 * a band no taller than that fraction of the tag: those few pixels of the head are then not darkened (vanilla darkens
 * them), and the chain, with its levels, is gone. Zero keeps the exact order.
 *
 * <p>A unit's rectangle covers corners its geometry never reaches (a tall leg seen near the edge of the screen leans
 * in perspective, so its rectangle spans the whole slant). With {@link #setUnitShapes(UnitShapes)}, an overlap with a
 * tag only counts where one of the unit's primitives reaches the tag's rectangle, which is still conservative.
 */
public final class SeeThroughOrder {
    /** Finer geometry of units than their rectangle: what their primitives cover. */
    public interface UnitShapes {
        /**
         * The height of the band where the primitives of {@code unit} overlap the rectangle (normalized device
         * coordinates), from the lowest to the highest overlap, or a negative number when none overlaps it. Only asked
         * for when the unit's rectangle overlaps it; returning the rectangles' own overlap band is always correct.
         */
        float overlapBand(int unit, float minX, float minY, float maxX, float maxY);
    }

    public static final int UNIT = 0, TAG = 1;
    /** Unit flags: has opaque or decal geometry; has translucent geometry; is outside any entity (kept in order). */
    public static final int UNIT_SOLID = 1, UNIT_TRANSLUCENT = 2, OUTSIDE = 4;
    /** Unit flag: has decals (equal depth or depth offset), drawn over geometry of its own entity drawn before it. */
    public static final int UNIT_DECAL = 32;
    /** Tag flags: what the entity drew after the see-through part has translucent geometry / decals. */
    public static final int POST_TRANSLUCENT = 8, POST_DECAL = 16;
    /** Slot kinds: units of a level, see-through parts of a sub-phase, after-parts of a sub-phase. */
    public static final int SLOT_UNITS = 0, SLOT_SEE_THROUGH = 1, SLOT_AFTER = 2;
    /**
     * Why an edge exists (diagnostics): a tag covers a later unit; a unit lies under a later tag's see-through part or
     * text; two tags overlap; translucent geometry over earlier geometry; decals after their entity; outside units.
     */
    public static final int RULE_TAG_OVER_UNIT = 1, RULE_UNIT_UNDER_TAG = 2, RULE_UNIT_UNDER_TEXT = 3, RULE_TAGS = 4,
            RULE_TRANSLUCENT = 5, RULE_DECAL = 6, RULE_OUTSIDE = 7;
    private static final int RULES = 8;

    private static final int CELLS = 16;
    private static final float EMPTY = Float.POSITIVE_INFINITY;

    private int count;
    private int[] kind = new int[64], group = new int[64], flags = new int[64];
    /** Unit rectangle, or the tag's see-through rectangle: minX, minY, maxX, maxY in normalized device coordinates. */
    private float[] rect = new float[256];
    /** The rectangle of what the entity drew after its see-through part (tags only). */
    private float[] after = new float[256];
    private int[] earliest = new int[64], level = new int[64], subPhase = new int[64], seen = new int[64];

    private int[] edgeFrom = new int[256], edgeTo = new int[256], edgeWeight = new int[256], edgeRule = new int[256];
    private int edges;
    /** The edge that set each item's earliest level (-1: none), edges per rule, own overlaps the slack ignored. */
    private int[] cause = new int[64];
    private final int[] ruleCount = new int[RULES];
    private int relaxedOwn, rule;
    private final int[][] cellItems = new int[CELLS * CELLS][];
    private final int[] cellCount = new int[CELLS * CELLS];

    private UnitShapes shapes;
    private int levels;
    private int[] subPhases = new int[4], slotBase = new int[4];
    private int slots;
    private float ownSlack;

    /**
     * How tall a band of overlap between a tag and its own entity drawn before it may be, as a fraction of the tag's
     * height (see-through part, or text), before the tag has to follow that entity; 0 (the default) is exact.
     */
    public void setOwnSlack(float fraction) { ownSlack = Math.max(0f, fraction); }

    /** Finer unit geometry for overlaps with tags (null: the units' rectangles). */
    public void setUnitShapes(UnitShapes unitShapes) { shapes = unitShapes; }

    public void reset() {
        count = 0;
        edges = 0;
        levels = 0;
        slots = 0;
    }

    public int size() { return count; }

    /** A unit of {@code group} (an entity or block entity; outside items get their own group and {@link #OUTSIDE}). */
    public int addUnit(int group, int flags) { return add(UNIT, group, flags); }

    public int addTag(int group, int flags) { return add(TAG, group, flags); }

    public int kind(int item) { return kind[item]; }

    public void addFlags(int item, int more) { flags[item] |= more; }

    public int flags(int item) { return flags[item]; }

    private int add(int itemKind, int itemGroup, int itemFlags) {
        if (count == kind.length) grow();
        int item = count++;
        kind[item] = itemKind;
        group[item] = itemGroup;
        flags[item] = itemFlags;
        Arrays.fill(rect, item * 4, item * 4 + 4, EMPTY);
        Arrays.fill(after, item * 4, item * 4 + 4, EMPTY);
        return item;
    }

    private void grow() {
        int size = kind.length * 2;
        kind = Arrays.copyOf(kind, size);
        group = Arrays.copyOf(group, size);
        flags = Arrays.copyOf(flags, size);
        rect = Arrays.copyOf(rect, size * 4);
        after = Arrays.copyOf(after, size * 4);
        earliest = Arrays.copyOf(earliest, size);
        cause = Arrays.copyOf(cause, size);
        level = Arrays.copyOf(level, size);
        subPhase = Arrays.copyOf(subPhase, size);
        seen = Arrays.copyOf(seen, size);
    }

    /** Screen rectangle of a unit, or of a tag's see-through part (anything off screen is ignored). */
    public void setRect(int item, float minX, float minY, float maxX, float maxY) { store(rect, item, minX, minY, maxX, maxY); }

    /** Screen rectangle of what a tag's entity drew after the see-through part. */
    public void setAfterRect(int item, float minX, float minY, float maxX, float maxY) { store(after, item, minX, minY, maxX, maxY); }

    private static void store(float[] into, int item, float minX, float minY, float maxX, float maxY) {
        // Only the screen counts: two things overlapping off screen draw no common pixel.
        minX = Math.max(minX, -1f);
        minY = Math.max(minY, -1f);
        maxX = Math.min(maxX, 1f);
        maxY = Math.min(maxY, 1f);
        int at = item * 4;
        if (!(minX <= maxX && minY <= maxY)) {
            Arrays.fill(into, at, at + 4, EMPTY);
            return;
        }
        into[at] = minX;
        into[at + 1] = minY;
        into[at + 2] = maxX;
        into[at + 3] = maxY;
    }

    /**
     * Whether triangle (a, b, c) and rectangle [x0, x1] x [y0, y1] share a point (touching counts), by separating axes:
     * the rectangle's two axes and the triangle's three edge normals. Degenerate triangles count as touching whenever
     * their bounding box does, so the answer never misses a real overlap.
     */
    static boolean triangleTouchesRect(float ax, float ay, float bx, float by, float cx, float cy, float x0, float y0, float x1, float y1) {
        if (Math.max(ax, Math.max(bx, cx)) < x0 || Math.min(ax, Math.min(bx, cx)) > x1) return false;
        if (Math.max(ay, Math.max(by, cy)) < y0 || Math.min(ay, Math.min(by, cy)) > y1) return false;
        return !separates(ax, ay, bx, by, cx, cy, x0, y0, x1, y1) && !separates(bx, by, cx, cy, ax, ay, x0, y0, x1, y1)
                && !separates(cx, cy, ax, ay, bx, by, x0, y0, x1, y1);
    }

    /** Whether the line through edge (p, q) leaves the whole rectangle strictly on the side away from corner r. */
    private static boolean separates(float px, float py, float qx, float qy, float rx, float ry, float x0, float y0, float x1, float y1) {
        float nx = qy - py, ny = px - qx;
        float side = nx * (rx - px) + ny * (ry - py);
        float c0 = nx * (x0 - px) + ny * (y0 - py), c1 = nx * (x1 - px) + ny * (y0 - py);
        float c2 = nx * (x0 - px) + ny * (y1 - py), c3 = nx * (x1 - px) + ny * (y1 - py);
        if (side > 0f) return Math.max(Math.max(c0, c1), Math.max(c2, c3)) < 0f;
        if (side < 0f) return Math.min(Math.min(c0, c1), Math.min(c2, c3)) > 0f;
        return false;
    }

    static boolean overlap(float[] a, int i, float[] b, int j) {
        int p = i * 4, q = j * 4;
        if (a[p] == EMPTY || b[q] == EMPTY) return false;
        return a[p] <= b[q + 2] && b[q] <= a[p + 2] && a[p + 1] <= b[q + 3] && b[q + 1] <= a[p + 3];
    }

    /** Computes levels, phases and sub-phases for every item added since {@link #reset()}. */
    public void solve() {
        edges = 0;
        relaxedOwn = 0;
        Arrays.fill(ruleCount, 0);
        for (int i = 0; i < cellCount.length; i++) cellCount[i] = 0;
        Arrays.fill(seen, 0, count, -1);
        int lastOutside = -1, currentGroup = Integer.MIN_VALUE, groupStart = 0, maxLevel = 0;
        for (int j = 0; j < count; j++) {
            earliest[j] = 0;
            cause[j] = -1;
            if (group[j] != currentGroup) {
                currentGroup = group[j];
                groupStart = j;
            }
            if (kind[j] == UNIT && (flags[j] & OUTSIDE) != 0) {
                if (lastOutside >= 0) edge(lastOutside, j, 0, RULE_OUTSIDE);
                lastOutside = j;
            }
            if ((flags[j] & (kind[j] == UNIT ? UNIT_DECAL : POST_DECAL)) != 0) {
                // Decals sit on their own entity's geometry: keep them after every unit of the entity drawn before.
                for (int i = groupStart; i < j; i++) if (kind[i] == UNIT) edge(i, j, 0, RULE_DECAL);
            }
            int cx0, cx1, cy0, cy1;
            {
                int p = j * 4;
                float minX = Math.min(rect[p], after[p]), minY = Math.min(rect[p + 1], after[p + 1]);
                float maxX = rect[p] == EMPTY ? after[p + 2] : after[p] == EMPTY ? rect[p + 2] : Math.max(rect[p + 2], after[p + 2]);
                float maxY = rect[p] == EMPTY ? after[p + 3] : after[p] == EMPTY ? rect[p + 3] : Math.max(rect[p + 3], after[p + 3]);
                if (minX == EMPTY) {
                    maxLevel = Math.max(maxLevel, earliest[j]);
                    continue;
                }
                cx0 = cell(minX);
                cx1 = cell(maxX);
                cy0 = cell(minY);
                cy1 = cell(maxY);
            }
            for (int cy = cy0; cy <= cy1; cy++) {
                for (int cx = cx0; cx <= cx1; cx++) {
                    int c = cy * CELLS + cx;
                    int[] list = cellItems[c];
                    for (int k = 0, n = cellCount[c]; k < n; k++) {
                        int i = list[k];
                        if (seen[i] == j) continue;
                        seen[i] = j;
                        int weight = relation(i, j);
                        if (weight >= 0) edge(i, j, weight, rule);
                    }
                }
            }
            for (int cy = cy0; cy <= cy1; cy++) {
                for (int cx = cx0; cx <= cx1; cx++) {
                    int c = cy * CELLS + cx;
                    int[] list = cellItems[c];
                    if (list == null) cellItems[c] = list = new int[16];
                    else if (cellCount[c] == list.length) cellItems[c] = list = Arrays.copyOf(list, list.length * 2);
                    list[cellCount[c]++] = j;
                }
            }
            maxLevel = Math.max(maxLevel, earliest[j]);
        }
        // Latest level each item can take: the edge list is ordered by target, so walking it backwards finishes every
        // item's successors before the item itself.
        for (int i = 0; i < count; i++) level[i] = maxLevel;
        for (int e = edges - 1; e >= 0; e--) {
            int from = edgeFrom[e], to = edgeTo[e];
            level[from] = Math.min(level[from], level[to] - edgeWeight[e]);
        }
        levels = maxLevel + 1;
        assignSubPhases();
    }

    private static int cell(float value) {
        int c = (int) ((value + 1f) * 0.5f * CELLS);
        return c < 0 ? 0 : Math.min(c, CELLS - 1);
    }

    private void edge(int from, int to, int weight, int why) {
        if (edges == edgeFrom.length) {
            int size = edges * 2;
            edgeFrom = Arrays.copyOf(edgeFrom, size);
            edgeTo = Arrays.copyOf(edgeTo, size);
            edgeWeight = Arrays.copyOf(edgeWeight, size);
            edgeRule = Arrays.copyOf(edgeRule, size);
        }
        if (earliest[from] + weight > earliest[to] || cause[to] < 0) {
            earliest[to] = Math.max(earliest[to], earliest[from] + weight);
            cause[to] = edges;
        }
        ruleCount[why]++;
        edgeFrom[edges] = from;
        edgeTo[edges] = to;
        edgeRule[edges] = why;
        edgeWeight[edges++] = weight;
    }

    /** Constraint between an earlier item {@code i} and a later item {@code j}: minimum level gap, or -1 for none. */
    private int relation(int i, int j) {
        if (kind[i] == TAG) {
            if (kind[j] == UNIT) {
                rule = RULE_TAG_OVER_UNIT;
                return band(j, rect, i) >= 0f ? 1 : -1;
            }
            rule = RULE_TAGS;
            return overlap(rect, j, rect, i) || overlap(rect, j, after, i) || overlap(after, j, rect, i) ? 0 : -1;
        }
        if (kind[j] == TAG) {
            boolean own = group[i] == group[j];
            float under = band(i, rect, j);
            if (under >= 0f) {
                if (!(own && thin(under, rect, j))) {
                    rule = RULE_UNIT_UNDER_TAG;
                    return 0;
                }
                relaxedOwn++;
            }
            rule = RULE_UNIT_UNDER_TEXT;
            if ((flags[i] & UNIT_SOLID) == 0 || (flags[j] & POST_TRANSLUCENT) == 0) return -1;
            float text = band(i, after, j);
            return text >= 0f && !(own && thin(text, after, j)) ? 0 : -1;
        }
        rule = RULE_TRANSLUCENT;
        return (flags[j] & UNIT_TRANSLUCENT) != 0 && overlap(rect, i, rect, j) ? 0 : -1;
    }

    /**
     * Height of the band where unit {@code u} overlaps rectangle {@code b[j]} (by its shape when there is one), or a
     * negative number when it does not.
     */
    private float band(int u, float[] b, int j) {
        if (!overlap(rect, u, b, j)) return -1f;
        int p = u * 4, q = j * 4;
        if (shapes != null) return shapes.overlapBand(u, b[q], b[q + 1], b[q + 2], b[q + 3]);
        return Math.min(rect[p + 3], b[q + 3]) - Math.max(rect[p + 1], b[q + 1]);
    }

    /** Whether an overlap band is within {@link #ownSlack} of the height of rectangle {@code b[j]}. */
    private boolean thin(float band, float[] b, int j) {
        if (ownSlack <= 0f) return false;
        int q = j * 4;
        return band <= ownSlack * (b[q + 3] - b[q + 1]);
    }

    private void assignSubPhases() {
        if (subPhases.length < levels) {
            subPhases = new int[levels];
            slotBase = new int[levels];
        }
        Arrays.fill(subPhases, 0, levels, 0);
        // Per phase: the tags of its current sub-phase (their after-parts must not be covered by a later see-through).
        int[][] open = new int[levels][];
        int[] openCount = new int[levels];
        for (int j = 0; j < count; j++) {
            if (kind[j] != TAG) continue;
            int phase = level[j];
            int[] members = open[phase];
            if (members == null) {
                open[phase] = members = new int[8];
                subPhases[phase] = 1;
            }
            boolean covers = false;
            for (int k = 0; k < openCount[phase] && !covers; k++) covers = overlap(rect, j, after, members[k]);
            if (covers) {
                subPhases[phase]++;
                openCount[phase] = 0;
            }
            if (openCount[phase] == members.length) open[phase] = members = Arrays.copyOf(members, members.length * 2);
            members[openCount[phase]++] = j;
            subPhase[j] = subPhases[phase] - 1;
        }
        int slot = 0;
        for (int k = 0; k < levels; k++) {
            slotBase[k] = slot;
            slot += 1 + 2 * subPhases[k];
        }
        slots = slot;
    }

    public int levels() { return levels; }

    /**
     * Diagnostics: fills {@code out} with a longest chain of constraints, first item first, and returns its length (at
     * most {@code out.length}; the start of a longer chain is cut).
     */
    public int chain(int[] out) {
        int last = -1;
        for (int i = 0; i < count; i++) if (last < 0 || earliest[i] > earliest[last]) last = i;
        int length = 0;
        for (int item = last; item >= 0 && length < out.length; item = cause[item] < 0 ? -1 : edgeFrom[cause[item]]) {
            out[length++] = item;
        }
        for (int a = 0, b = length - 1; a < b; a++, b--) {
            int swap = out[a];
            out[a] = out[b];
            out[b] = swap;
        }
        return length;
    }

    /** Diagnostics: the rule of the edge that set an item's earliest level, 0 if none. */
    public int causeRule(int item) { return cause[item] < 0 ? 0 : edgeRule[cause[item]]; }

    /** Diagnostics: an item's earliest level (the level a chain of constraints forces at least). */
    public int earliest(int item) { return earliest[item]; }

    public int group(int item) { return group[item]; }

    /** Diagnostics: edges added by a rule in the last {@link #solve()}. */
    public int ruleCount(int why) { return ruleCount[why]; }

    /** Diagnostics: own-entity overlaps the slack let a tag ignore in the last {@link #solve()}. */
    public int relaxedOwn() { return relaxedOwn; }

    /** Diagnostics: a rectangle of an item ({@code after}: the tag's after-part), or null when it has none. */
    public float[] rect(int item, boolean afterPart) {
        float[] from = afterPart ? after : rect;
        int at = item * 4;
        return from[at] == EMPTY ? null : Arrays.copyOfRange(from, at, at + 4);
    }

    public int level(int item) { return level[item]; }

    public int subPhase(int tag) { return subPhase[tag]; }

    public int subPhases(int level) { return subPhases[level]; }

    /** Number of draw slots, in draw order: level 0's units, then each sub-phase's see-through and after parts, ... */
    public int slots() { return slots; }

    public int unitSlot(int unit) { return slotBase[level[unit]]; }

    public int seeThroughSlot(int tag) { return slotBase[level[tag]] + 1 + 2 * subPhase[tag]; }

    public int afterSlot(int tag) { return slotBase[level[tag]] + 2 + 2 * subPhase[tag]; }

    public int slotKind(int slot) {
        int k = 0;
        while (k + 1 < levels && slotBase[k + 1] <= slot) k++;
        int offset = slot - slotBase[k];
        return offset == 0 ? SLOT_UNITS : (offset - 1) % 2 == 0 ? SLOT_SEE_THROUGH : SLOT_AFTER;
    }
}
