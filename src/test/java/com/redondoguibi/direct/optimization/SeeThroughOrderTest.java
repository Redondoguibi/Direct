package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

/**
 * Layers for name tags in a batched window ({@link SeeThroughOrder}). The main check renders random scenes on a small
 * pixel grid twice, in vanilla list order and in the layered order with units in random order inside each layer, and
 * requires the same image: opaque units and normal text test and write depth, the see-through part of a tag blends
 * in an order-dependent way without any depth test.
 */
class SeeThroughOrderTest {
    private static final int W = 24, H = 24;

    /**
     * One entity: an optional body (unit) and up to two tags (see-through part plus normal text after it). The body is
     * its rectangle, or when {@code pieces} is set, those pieces inside it (the rectangle is then their bounding box).
     */
    private record Group(int[] unit, float unitDepth, List<int[]> tags, List<int[]> texts, List<Float> textDepths,
                         List<int[]> pieces) {
        Group(int[] unit, float unitDepth, List<int[]> tags, List<int[]> texts, List<Float> textDepths) {
            this(unit, unitDepth, tags, texts, textDepths, null);
        }

        void paintUnit(Image image, int id) {
            if (pieces == null) image.opaque(unit, unitDepth, id);
            else for (int[] piece : pieces) image.opaque(piece, unitDepth, id);
        }
    }

    private static float ndc(int pixel, int size) { return (pixel + 0.5f) / size * 2f - 1f; }

    private static void rect(SeeThroughOrder order, int item, int[] r, boolean after) {
        if (after) order.setAfterRect(item, ndc(r[0], W), ndc(r[1], H), ndc(r[2], W), ndc(r[3], H));
        else order.setRect(item, ndc(r[0], W), ndc(r[1], H), ndc(r[2], W), ndc(r[3], H));
    }

    private static int[] randomRect(Random random, int maxW, int maxH) {
        int w = 1 + random.nextInt(maxW), h = 1 + random.nextInt(maxH);
        int x = random.nextInt(W - w + 1), y = random.nextInt(H - h + 1);
        return new int[] {x, y, x + w - 1, y + h - 1};
    }

    /** A tag over its own entity's head: right above it, or overlapping its top by one or two rows; null if no room. */
    private static int[] overHead(Random random, int[] unit) {
        int height = 2 + random.nextInt(3), overlapRows = random.nextInt(3);
        int bottom = unit[3] + 1 - overlapRows, top = bottom + height - 1;
        if (bottom < 0 || top >= H) return null;
        int centre = (unit[0] + unit[2]) / 2, half = 1 + random.nextInt(4);
        return new int[] {Math.max(0, centre - half), bottom, Math.min(W - 1, centre + half), top};
    }

    private static List<Group> scene(Random random) {
        List<Group> groups = new ArrayList<>();
        int count = 10 + random.nextInt(60);
        for (int g = 0; g < count; g++) {
            int[] unit = random.nextInt(10) < 9 ? randomRect(random, 8, 10) : null;
            List<int[]> tags = new ArrayList<>(), texts = new ArrayList<>();
            List<Float> depths = new ArrayList<>();
            int tagCount = random.nextInt(10) < 5 ? 0 : 1 + random.nextInt(2);
            for (int t = 0; t < tagCount; t++) {
                int[] tag = unit != null && random.nextBoolean() ? overHead(random, unit) : null;
                if (tag == null) tag = randomRect(random, 9, 3);
                tags.add(tag);
                // What the entity draws after the see-through part: the text inside its background, sometimes
                // something elsewhere (a shadow, a framed item), or nothing.
                int afterKind = random.nextInt(10);
                texts.add(afterKind < 2 ? null : afterKind < 5 ? randomRect(random, 8, 6)
                        : new int[] {tag[0] + (tag[2] > tag[0] ? 1 : 0), tag[1], Math.max(tag[0], tag[2] - 1), tag[3]});
                depths.add(random.nextFloat());
            }
            groups.add(new Group(unit, random.nextFloat(), tags, texts, depths));
        }
        return groups;
    }

    /** Like {@link #scene}, but each body is one to three pieces that need not fill their bounding box (an L, a T). */
    private static List<Group> shapedScene(Random random) {
        List<Group> groups = new ArrayList<>();
        for (Group group : scene(random)) {
            int[] unit = group.unit();
            if (unit == null) {
                groups.add(group);
                continue;
            }
            List<int[]> pieces = new ArrayList<>();
            int[] box = {W, H, -1, -1};
            for (int k = 1 + random.nextInt(3); k > 0; k--) {
                int x0 = unit[0] + random.nextInt(unit[2] - unit[0] + 1), y0 = unit[1] + random.nextInt(unit[3] - unit[1] + 1);
                int x1 = x0 + random.nextInt(unit[2] - x0 + 1), y1 = y0 + random.nextInt(unit[3] - y0 + 1);
                pieces.add(new int[] {x0, y0, x1, y1});
                box = new int[] {Math.min(box[0], x0), Math.min(box[1], y0), Math.max(box[2], x1), Math.max(box[3], y1)};
            }
            groups.add(new Group(box, group.unitDepth(), group.tags(), group.texts(), group.textDepths(), pieces));
        }
        return groups;
    }

    private static int edges(SeeThroughOrder order) {
        int sum = 0;
        for (int rule = SeeThroughOrder.RULE_TAG_OVER_UNIT; rule <= SeeThroughOrder.RULE_OUTSIDE; rule++) sum += order.ruleCount(rule);
        return sum;
    }

    private static final class Image {
        final int[] color = new int[W * H];
        final float[] depth = new float[W * H];

        Image() { Arrays.fill(depth, 2f); }

        void opaque(int[] r, float z, int id) {
            for (int y = r[1]; y <= r[3]; y++) for (int x = r[0]; x <= r[2]; x++) {
                int p = y * W + x;
                if (z <= depth[p]) {
                    depth[p] = z;
                    color[p] = id;
                }
            }
        }

        void seeThrough(int[] r, int id) {
            for (int y = r[1]; y <= r[3]; y++) for (int x = r[0]; x <= r[2]; x++) {
                int p = y * W + x;
                color[p] = color[p] * 31 + id;
            }
        }
    }

    private static Image vanilla(List<Group> groups) {
        Image image = new Image();
        int id = 1;
        for (Group group : groups) {
            if (group.unit() != null) group.paintUnit(image, id);
            id++;
            for (int t = 0; t < group.tags().size(); t++) {
                image.seeThrough(group.tags().get(t), 1000 + id);
                if (group.texts().get(t) != null) image.opaque(group.texts().get(t), group.textDepths().get(t), 2000 + id);
                id++;
            }
        }
        return image;
    }

    /** Builds the order for a scene; returns item index per unit/tag, in vanilla order, with -1 for a missing unit. */
    private static int[][] items(SeeThroughOrder order, List<Group> groups) {
        return items(order, groups, 0f);
    }

    private static int[][] items(SeeThroughOrder order, List<Group> groups, float ownSlack) {
        return items(order, groups, ownSlack, false);
    }

    /** With {@code shaped}, overlaps with tags go by the units' pieces ({@link SeeThroughOrder.UnitShapes}). */
    private static int[][] items(SeeThroughOrder order, List<Group> groups, float ownSlack, boolean shaped) {
        order.reset();
        order.setOwnSlack(ownSlack);
        List<List<int[]>> piecesOf = new ArrayList<>();
        order.setUnitShapes(!shaped ? null : (unit, minX, minY, maxX, maxY) -> {
            float bottom = Float.POSITIVE_INFINITY, top = Float.NEGATIVE_INFINITY;
            for (int[] piece : piecesOf.get(unit)) {
                float x0 = ndc(piece[0], W), y0 = ndc(piece[1], H), x1 = ndc(piece[2], W), y1 = ndc(piece[3], H);
                if (x0 > maxX || minX > x1 || y0 > maxY || minY > y1) continue;
                bottom = Math.min(bottom, Math.max(y0, minY));
                top = Math.max(top, Math.min(y1, maxY));
            }
            return top >= bottom ? top - bottom : -1f;
        });
        int[][] index = new int[groups.size()][];
        for (int g = 0; g < groups.size(); g++) {
            Group group = groups.get(g);
            index[g] = new int[1 + group.tags().size()];
            index[g][0] = -1;
            if (group.unit() != null) {
                index[g][0] = order.addUnit(g, SeeThroughOrder.UNIT_SOLID);
                rect(order, index[g][0], group.unit(), false);
            }
            while (piecesOf.size() < order.size()) piecesOf.add(null);
            if (group.unit() != null) piecesOf.set(index[g][0], group.pieces() != null ? group.pieces() : List.of(group.unit()));
            for (int t = 0; t < group.tags().size(); t++) {
                int tag = order.addTag(g, SeeThroughOrder.POST_TRANSLUCENT);
                rect(order, tag, group.tags().get(t), false);
                if (group.texts().get(t) != null) rect(order, tag, group.texts().get(t), true);
                index[g][1 + t] = tag;
            }
        }
        order.solve();
        return index;
    }

    private static Image layered(List<Group> groups, SeeThroughOrder order, int[][] index, Random shuffle) {
        Image image = new Image();
        for (int slot = 0; slot < order.slots(); slot++) {
            int slotKind = order.slotKind(slot);
            List<Runnable> draws = new ArrayList<>();
            int id = 1;
            for (int g = 0; g < groups.size(); g++) {
                Group group = groups.get(g);
                final int unitId = id++;
                if (group.unit() != null && slotKind == SeeThroughOrder.SLOT_UNITS && order.unitSlot(index[g][0]) == slot)
                    draws.add(() -> group.paintUnit(image, unitId));
                for (int t = 0; t < group.tags().size(); t++) {
                    int tag = index[g][1 + t], tagId = id++, at = t;
                    if (slotKind == SeeThroughOrder.SLOT_SEE_THROUGH && order.seeThroughSlot(tag) == slot)
                        draws.add(() -> image.seeThrough(group.tags().get(at), 1000 + tagId));
                    if (slotKind == SeeThroughOrder.SLOT_AFTER && order.afterSlot(tag) == slot && group.texts().get(t) != null)
                        draws.add(() -> image.opaque(group.texts().get(at), group.textDepths().get(at), 2000 + tagId));
                }
            }
            // Inside a slot of units or after-parts the batch may draw in any order; see-through parts keep list order.
            if (slotKind != SeeThroughOrder.SLOT_SEE_THROUGH) Collections.shuffle(draws, shuffle);
            draws.forEach(Runnable::run);
        }
        return image;
    }

    /** The plain batch before this fix: every unit, then every see-through part, then every text. */
    private static Image allTagsLast(List<Group> groups) {
        Image image = new Image();
        int id = 1;
        for (Group group : groups) {
            if (group.unit() != null) group.paintUnit(image, id);
            id += 1 + group.tags().size();
        }
        id = 1;
        for (Group group : groups) {
            id++;
            for (int t = 0; t < group.tags().size(); t++) image.seeThrough(group.tags().get(t), 1000 + id++);
        }
        id = 1;
        for (Group group : groups) {
            id++;
            for (int t = 0; t < group.tags().size(); t++, id++)
                if (group.texts().get(t) != null) image.opaque(group.texts().get(t), group.textDepths().get(t), 2000 + id);
        }
        return image;
    }

    @Test
    void layeredScenesMatchVanillaPixelForPixel() {
        Random random = new Random(20261213);
        SeeThroughOrder order = new SeeThroughOrder();
        int detectedByOldBatch = 0, maxLevels = 0;
        for (int scene = 0; scene < 500; scene++) {
            List<Group> groups = scene(random);
            int[][] index = items(order, groups);
            Image expected = vanilla(groups);
            Image actual = layered(groups, order, index, random);
            assertArrayEquals(expected.color, actual.color, "scene " + scene);
            if (!Arrays.equals(expected.color, allTagsLast(groups).color)) detectedByOldBatch++;
            maxLevels = Math.max(maxLevels, order.levels());
        }
        // The pixel check is sensitive: the old order (all tags after all entities) differs in most scenes.
        assertTrue(detectedByOldBatch > 250, "old batch differs in " + detectedByOldBatch + " scenes");
        assertTrue(maxLevels >= 2, "scenes needed layers");
    }

    @Test
    void ownSlackOnlyChangesPixelsWhereATagCoversItsOwnEntity() {
        Random random = new Random(20261214);
        SeeThroughOrder exact = new SeeThroughOrder(), slack = new SeeThroughOrder();
        int fewerLevels = 0, changedPixels = 0;
        for (int scene = 0; scene < 500; scene++) {
            List<Group> groups = scene(random);
            items(exact, groups, 0f);
            int[][] index = items(slack, groups, 0.5f);
            Image expected = vanilla(groups);
            Image actual = layered(groups, slack, index, random);
            boolean[] own = new boolean[W * H];
            for (Group group : groups) {
                if (group.unit() == null) continue;
                for (int[] tag : group.tags()) {
                    int[] u = group.unit();
                    for (int y = Math.max(u[1], tag[1]); y <= Math.min(u[3], tag[3]); y++)
                        for (int x = Math.max(u[0], tag[0]); x <= Math.min(u[2], tag[2]); x++) own[y * W + x] = true;
                }
            }
            for (int p = 0; p < W * H; p++) {
                if (expected.color[p] == actual.color[p]) continue;
                changedPixels++;
                assertTrue(own[p], "scene " + scene + ": pixel " + p % W + "," + p / W + " changed outside a tag over its own entity");
            }
            assertTrue(slack.levels() <= exact.levels(), "scene " + scene);
            if (slack.levels() < exact.levels()) fewerLevels++;
        }
        assertTrue(fewerLevels > 0, "the slack saves levels");
        assertTrue(changedPixels > 0, "the slack is visible in some pixel");
    }

    @Test
    void unitShapesSkipEmptyCornersAndKeepEveryPixel() {
        Random random = new Random(20261215);
        SeeThroughOrder boxes = new SeeThroughOrder(), shaped = new SeeThroughOrder();
        int fewerEdges = 0, fewerLevels = 0;
        for (int scene = 0; scene < 500; scene++) {
            List<Group> groups = shapedScene(random);
            Image expected = vanilla(groups);
            int[][] boxIndex = items(boxes, groups, 0f, false);
            assertArrayEquals(expected.color, layered(groups, boxes, boxIndex, random).color, "rectangles, scene " + scene);
            int[][] index = items(shaped, groups, 0f, true);
            assertArrayEquals(expected.color, layered(groups, shaped, index, random).color, "shapes, scene " + scene);
            // Shapes only drop constraints whose rectangles overlap in a corner no piece reaches.
            assertTrue(shaped.levels() <= boxes.levels(), "scene " + scene);
            assertTrue(edges(shaped) <= edges(boxes), "scene " + scene);
            if (edges(shaped) < edges(boxes)) fewerEdges++;
            if (shaped.levels() < boxes.levels()) fewerLevels++;
        }
        assertTrue(fewerEdges > 100, "shapes drop constraints in " + fewerEdges + " scenes");
        assertTrue(fewerLevels > 0, "shapes save levels");
    }

    @Test
    void withShapesTheOwnSlackStillOnlyChangesPixelsOfTheTagsOwnEntity() {
        Random random = new Random(20261216);
        SeeThroughOrder order = new SeeThroughOrder();
        int changedPixels = 0;
        for (int scene = 0; scene < 500; scene++) {
            List<Group> groups = shapedScene(random);
            int[][] index = items(order, groups, 0.5f, true);
            Image expected = vanilla(groups);
            Image actual = layered(groups, order, index, random);
            boolean[] own = new boolean[W * H];
            for (Group group : groups) {
                if (group.unit() == null) continue;
                for (int[] tag : group.tags()) {
                    for (int[] u : group.pieces()) {
                        for (int y = Math.max(u[1], tag[1]); y <= Math.min(u[3], tag[3]); y++)
                            for (int x = Math.max(u[0], tag[0]); x <= Math.min(u[2], tag[2]); x++) own[y * W + x] = true;
                    }
                }
            }
            for (int p = 0; p < W * H; p++) {
                if (expected.color[p] == actual.color[p]) continue;
                changedPixels++;
                assertTrue(own[p], "scene " + scene + ": pixel " + p % W + "," + p / W + " changed outside a tag over its own entity");
            }
        }
        assertTrue(changedPixels > 0, "the slack is visible in some pixel");
    }

    @Test
    void aLeaningLegsEmptyCornerDoesNotChainLevels() {
        // Near the edge of the screen a tall leg leans in perspective: its rectangle spans the slant, so it reaches a
        // later tag the leg never touches. Order: an earlier tag over the leg's foot, the leg, that later tag, and an
        // entity behind the later tag. By rectangles: earlier tag, leg, later tag, entity behind = 3 levels.
        SeeThroughOrder order = new SeeThroughOrder();
        float[][][] pieces = new float[4][][];
        int earlierTag = order.addTag(0, SeeThroughOrder.POST_TRANSLUCENT);
        order.setRect(earlierTag, -0.95f, -0.50f, -0.80f, -0.45f);
        int leg = order.addUnit(1, SeeThroughOrder.UNIT_SOLID);
        order.setRect(leg, -0.90f, -0.60f, -0.78f, 0.30f);
        pieces[leg] = new float[][] {{-0.90f, -0.60f, -0.86f, -0.30f}, {-0.86f, -0.30f, -0.82f, 0f}, {-0.82f, 0f, -0.78f, 0.30f}};
        int laterTag = order.addTag(2, SeeThroughOrder.POST_TRANSLUCENT);
        order.setRect(laterTag, -0.95f, 0.20f, -0.84f, 0.25f);
        int behind = order.addUnit(3, SeeThroughOrder.UNIT_SOLID);
        order.setRect(behind, -0.93f, 0.22f, -0.88f, 0.40f);
        pieces[behind] = new float[][] {{-0.93f, 0.22f, -0.88f, 0.40f}};
        order.solve();
        assertEquals(3, order.levels());
        assertEquals(SeeThroughOrder.RULE_UNIT_UNDER_TAG, order.causeRule(laterTag));

        order.setUnitShapes((unit, minX, minY, maxX, maxY) -> {
            float bottom = Float.POSITIVE_INFINITY, top = Float.NEGATIVE_INFINITY;
            for (float[] piece : pieces[unit]) {
                if (piece[0] > maxX || minX > piece[2] || piece[1] > maxY || minY > piece[3]) continue;
                bottom = Math.min(bottom, Math.max(piece[1], minY));
                top = Math.max(top, Math.min(piece[3], maxY));
            }
            return top >= bottom ? top - bottom : -1f;
        });
        order.solve();
        assertEquals(2, order.levels(), "only the foot is under the earlier tag; nothing of the leg is under the later one");
        assertTrue(order.level(leg) > order.level(earlierTag));
        assertTrue(order.level(behind) > order.level(laterTag));
        assertEquals(0, order.causeRule(laterTag));
    }

    @Test
    void triangleAgainstRectangleNeverMissesAnOverlap() {
        // Thin leaning triangles (a leg near the edge of the screen), degenerate ones and ordinary ones against random
        // rectangles: any sample point inside both must be reported, and the test must also reject some triangles
        // whose bounding box overlaps the rectangle.
        Random random = new Random(20261217);
        int refined = 0;
        for (int round = 0; round < 20000; round++) {
            float[] t = new float[6];
            for (int k = 0; k < 6; k++) t[k] = random.nextFloat() * 2f - 1f;
            if (round % 3 == 0) {
                // a thin sliver along a slanted line
                t[2] = t[0] + (t[4] - t[0]) * 0.5f + (random.nextFloat() - 0.5f) * 0.02f;
                t[3] = t[1] + (t[5] - t[1]) * 0.5f + (random.nextFloat() - 0.5f) * 0.02f;
            } else if (round % 7 == 0) {
                t[2] = t[0];
                t[3] = t[1];
            }
            float x0 = random.nextFloat() * 2f - 1f, y0 = random.nextFloat() * 2f - 1f;
            float x1 = x0 + random.nextFloat() * 0.5f, y1 = y0 + random.nextFloat() * 0.3f;
            boolean reported = SeeThroughOrder.triangleTouchesRect(t[0], t[1], t[2], t[3], t[4], t[5], x0, y0, x1, y1);
            boolean sampled = false;
            for (int i = 0; i <= 40 && !sampled; i++) {
                for (int j = 0; j <= 40 && !sampled; j++) {
                    float px = x0 + (x1 - x0) * i / 40f, py = y0 + (y1 - y0) * j / 40f;
                    sampled = inside(t, px, py);
                }
            }
            if (sampled) assertTrue(reported, "round " + round + ": missed an overlap");
            boolean boxes = Math.max(t[0], Math.max(t[2], t[4])) >= x0 && Math.min(t[0], Math.min(t[2], t[4])) <= x1
                    && Math.max(t[1], Math.max(t[3], t[5])) >= y0 && Math.min(t[1], Math.min(t[3], t[5])) <= y1;
            if (boxes && !reported) refined++;
        }
        assertTrue(refined > 1000, "rejected " + refined + " triangles whose box overlaps");
    }

    /**
     * Whether a point is inside a triangle or on its edges (with a tiny tolerance for rounding). The bounding box check
     * keeps degenerate triangles (segments) to their own extent instead of their whole line.
     */
    private static boolean inside(float[] t, float px, float py) {
        float e0 = 1e-6f;
        if (px < Math.min(t[0], Math.min(t[2], t[4])) - e0 || px > Math.max(t[0], Math.max(t[2], t[4])) + e0) return false;
        if (py < Math.min(t[1], Math.min(t[3], t[5])) - e0 || py > Math.max(t[1], Math.max(t[3], t[5])) + e0) return false;
        float d1 = (px - t[2]) * (t[1] - t[3]) - (t[0] - t[2]) * (py - t[3]);
        float d2 = (px - t[4]) * (t[3] - t[5]) - (t[2] - t[4]) * (py - t[5]);
        float d3 = (px - t[0]) * (t[5] - t[1]) - (t[4] - t[0]) * (py - t[1]);
        float e = 1e-6f;
        boolean negative = d1 < -e || d2 < -e || d3 < -e, positive = d1 > e || d2 > e || d3 > e;
        return !(negative && positive);
    }

    @Test
    void withoutTagsEverythingIsOneLayer() {
        SeeThroughOrder order = new SeeThroughOrder();
        for (int i = 0; i < 20; i++) {
            int unit = order.addUnit(i, SeeThroughOrder.UNIT_SOLID);
            order.setRect(unit, -1f + i * 0.05f, -0.5f, -0.8f + i * 0.05f, 0.5f);
        }
        order.solve();
        assertEquals(1, order.levels());
        assertEquals(1, order.slots());
        for (int i = 0; i < 20; i++) assertEquals(0, order.unitSlot(i));
    }

    @Test
    void anEntityBehindAnEarlierTagIsDrawnAfterIt() {
        SeeThroughOrder order = new SeeThroughOrder();
        int front = order.addUnit(0, SeeThroughOrder.UNIT_SOLID);
        order.setRect(front, -0.2f, -0.8f, 0.2f, 0f);
        int tag = order.addTag(0, SeeThroughOrder.POST_TRANSLUCENT);
        order.setRect(tag, -0.3f, 0.1f, 0.3f, 0.2f);
        order.setAfterRect(tag, -0.25f, 0.1f, 0.25f, 0.2f);
        int behind = order.addUnit(1, SeeThroughOrder.UNIT_SOLID);
        order.setRect(behind, -0.1f, 0.05f, 0.1f, 0.4f);
        int elsewhere = order.addUnit(2, SeeThroughOrder.UNIT_SOLID);
        order.setRect(elsewhere, 0.6f, -0.5f, 0.8f, 0.5f);
        order.solve();
        assertEquals(2, order.levels());
        assertTrue(order.seeThroughSlot(tag) < order.unitSlot(behind));
        // Units nothing constrains go to the last layer, with the one that must be after the tag.
        assertEquals(order.unitSlot(behind), order.unitSlot(front));
        assertEquals(order.unitSlot(behind), order.unitSlot(elsewhere));
    }

    @Test
    void anEntityUnderALaterTagIsDrawnBeforeIt() {
        SeeThroughOrder order = new SeeThroughOrder();
        int under = order.addUnit(0, SeeThroughOrder.UNIT_SOLID);
        order.setRect(under, -0.2f, -0.2f, 0.2f, 0.2f);
        int other = order.addUnit(1, SeeThroughOrder.UNIT_SOLID);
        order.setRect(other, 0.5f, 0.5f, 0.6f, 0.6f);
        int tag = order.addTag(1, SeeThroughOrder.POST_TRANSLUCENT);
        order.setRect(tag, -0.1f, 0f, 0.1f, 0.1f);
        order.solve();
        assertEquals(1, order.levels(), "one level, the tag after it");
        assertTrue(order.unitSlot(under) < order.seeThroughSlot(tag));
        assertTrue(order.seeThroughSlot(tag) < order.afterSlot(tag));
    }

    @Test
    void translucentGeometryStaysAfterOpaqueGeometryDrawnBeforeIt() {
        // The opaque entity must follow the first tag; the glass over it must precede a later tag that must precede a
        // later entity. Placing the glass by tags alone would put it in an earlier layer than the opaque entity under
        // it (glass first, then the entity over it): the glass has to pull the later tag and entity one level down.
        SeeThroughOrder order = new SeeThroughOrder();
        int first = order.addTag(0, 0);
        order.setRect(first, -0.5f, -0.5f, -0.3f, 0.5f);
        int opaque = order.addUnit(1, SeeThroughOrder.UNIT_SOLID);
        order.setRect(opaque, -0.4f, -0.1f, -0.2f, 0.1f);
        int glass = order.addUnit(2, SeeThroughOrder.UNIT_TRANSLUCENT);
        order.setRect(glass, -0.25f, -0.05f, -0.1f, 0.05f);
        int second = order.addTag(3, 0);
        order.setRect(second, -0.15f, -0.02f, 0f, 0.02f);
        int last = order.addUnit(4, SeeThroughOrder.UNIT_SOLID);
        order.setRect(last, -0.05f, -0.1f, 0.1f, 0.1f);
        order.solve();
        assertTrue(order.seeThroughSlot(first) < order.unitSlot(opaque));
        assertTrue(order.unitSlot(opaque) <= order.unitSlot(glass));
        assertTrue(order.unitSlot(glass) < order.seeThroughSlot(second));
        assertTrue(order.seeThroughSlot(second) < order.unitSlot(last));
        assertEquals(3, order.levels());
    }

    @Test
    void translucentGeometryKeepsItsOrderWithTranslucentGeometryItOverlaps() {
        // Blending order matters between two translucent models: the later one must not go a level before the earlier.
        SeeThroughOrder order = new SeeThroughOrder();
        int first = order.addTag(0, 0);
        order.setRect(first, -0.5f, -0.5f, -0.3f, 0.5f);
        int earlier = order.addUnit(1, SeeThroughOrder.UNIT_TRANSLUCENT);
        order.setRect(earlier, -0.4f, -0.1f, -0.2f, 0.1f);
        int later = order.addUnit(2, SeeThroughOrder.UNIT_TRANSLUCENT);
        order.setRect(later, -0.25f, -0.05f, -0.1f, 0.05f);
        int second = order.addTag(3, 0);
        order.setRect(second, -0.15f, -0.02f, 0f, 0.02f);
        int last = order.addUnit(4, SeeThroughOrder.UNIT_SOLID);
        order.setRect(last, -0.05f, -0.1f, 0.1f, 0.1f);
        order.solve();
        assertTrue(order.unitSlot(earlier) <= order.unitSlot(later));
        assertTrue(order.unitSlot(later) < order.seeThroughSlot(second));
        assertTrue(order.seeThroughSlot(second) < order.unitSlot(last));
    }

    @Test
    void aTagOverAnEarlierTagsTextStartsANewSubPhase() {
        SeeThroughOrder order = new SeeThroughOrder();
        int front = order.addTag(0, SeeThroughOrder.POST_TRANSLUCENT);
        order.setRect(front, -0.3f, 0f, 0.3f, 0.1f);
        order.setAfterRect(front, -0.25f, 0f, 0.25f, 0.1f);
        int back = order.addTag(1, SeeThroughOrder.POST_TRANSLUCENT);
        order.setRect(back, -0.2f, 0.05f, 0.2f, 0.15f);
        order.setAfterRect(back, -0.15f, 0.05f, 0.15f, 0.15f);
        int apart = order.addTag(2, SeeThroughOrder.POST_TRANSLUCENT);
        order.setRect(apart, 0.6f, 0.6f, 0.9f, 0.7f);
        order.setAfterRect(apart, 0.65f, 0.6f, 0.85f, 0.7f);
        order.solve();
        assertEquals(order.level(front), order.level(back));
        assertTrue(order.afterSlot(front) < order.seeThroughSlot(back), "the back tag darkens the front text");
        assertEquals(order.seeThroughSlot(back), order.seeThroughSlot(apart), "unrelated tags share a sub-phase");
    }

    @Test
    void decalsAfterATagStayAfterTheirEntity() {
        SeeThroughOrder order = new SeeThroughOrder();
        int tag = order.addTag(0, 0);
        order.setRect(tag, -0.5f, -0.5f, 0.5f, 0.5f);
        int body = order.addUnit(1, SeeThroughOrder.UNIT_SOLID);
        order.setRect(body, -0.1f, -0.1f, 0.1f, 0.1f);
        int own = order.addTag(1, SeeThroughOrder.POST_DECAL);
        order.setRect(own, 0.6f, 0.6f, 0.7f, 0.7f);
        order.solve();
        assertTrue(order.unitSlot(body) < order.afterSlot(own));
    }

    @Test
    void aGridOfNamedEntitiesNeedsTwoLevelsWithTheOwnSlack() {
        // The bench scene's shape: rows of entities, the camera above and in front. Each tag covers the bodies of the
        // row behind (later in the list) and touches the top of its own entity's head by a quarter of its height.
        for (float ownSlack : new float[] {0f, 0.5f}) {
            SeeThroughOrder order = new SeeThroughOrder();
            order.setOwnSlack(ownSlack);
            int rows = 8, columns = 20;
            for (int row = 0; row < rows; row++) {
                for (int column = 0; column < columns; column++) {
                    int group = row * columns + column;
                    float x = -0.95f + column * 0.095f, base = -0.9f + row * 0.12f;
                    int body = order.addUnit(group, SeeThroughOrder.UNIT_SOLID | SeeThroughOrder.UNIT_TRANSLUCENT);
                    order.setRect(body, x, base, x + 0.04f, base + 0.2f);
                    int tag = order.addTag(group, SeeThroughOrder.POST_TRANSLUCENT);
                    order.setRect(tag, x - 0.02f, base + 0.19f, x + 0.06f, base + 0.23f);
                    order.setAfterRect(tag, x - 0.015f, base + 0.195f, x + 0.055f, base + 0.225f);
                }
            }
            order.solve();
            if (ownSlack == 0f) {
                assertEquals(rows, order.levels(), "exact: every row a level of its own");
                // The chain behind it: body, its own tag, the body behind, its tag... down the rows.
                int[] chain = new int[64];
                int length = order.chain(chain);
                assertEquals(2 * rows - 1, length);
                for (int k = 1; k < length; k++) {
                    boolean unit = order.kind(chain[k]) == SeeThroughOrder.UNIT;
                    assertEquals(k % 2 == 0, unit, "kinds alternate");
                    assertEquals(unit ? SeeThroughOrder.RULE_TAG_OVER_UNIT : SeeThroughOrder.RULE_UNIT_UNDER_TAG, order.causeRule(chain[k]));
                }
                assertEquals(rows - 1, order.earliest(chain[length - 1]));
            } else {
                assertTrue(order.relaxedOwn() > 0);
                assertEquals(2, order.levels());
                assertEquals(1, order.subPhases(0));
            }
        }
    }

    @Test
    void theOwnSlackIgnoresOnlyThinBands() {
        // Seen from above, a tag can sit in the middle of its own entity: then it must still follow it.
        SeeThroughOrder order = new SeeThroughOrder();
        order.setOwnSlack(0.5f);
        int first = order.addTag(0, 0);
        order.setRect(first, -0.3f, -0.6f, 0.3f, -0.4f);
        int body = order.addUnit(1, SeeThroughOrder.UNIT_SOLID);
        order.setRect(body, -0.2f, -0.5f, 0.2f, 0.5f);
        int own = order.addTag(1, SeeThroughOrder.POST_TRANSLUCENT);
        order.setRect(own, -0.1f, 0f, 0.1f, 0.1f);
        int overOwn = order.addUnit(2, SeeThroughOrder.UNIT_SOLID);
        order.setRect(overOwn, -0.05f, 0.05f, 0.05f, 0.3f);
        int touching = order.addUnit(3, SeeThroughOrder.UNIT_SOLID);
        order.setRect(touching, 0.5f, 0.5f, 0.6f, 0.6f);
        int thin = order.addTag(3, SeeThroughOrder.POST_TRANSLUCENT);
        order.setRect(thin, 0.45f, 0.58f, 0.65f, 0.66f);
        int behind = order.addUnit(4, SeeThroughOrder.UNIT_SOLID);
        order.setRect(behind, 0.4f, 0.62f, 0.7f, 0.9f);
        order.solve();
        assertTrue(order.seeThroughSlot(first) < order.unitSlot(body));
        assertTrue(order.unitSlot(body) < order.seeThroughSlot(own), "a tag inside its entity follows it");
        assertTrue(order.seeThroughSlot(own) < order.unitSlot(overOwn));
        assertTrue(order.seeThroughSlot(thin) < order.unitSlot(touching), "a tag touching its entity's top may go first");
        assertTrue(order.seeThroughSlot(thin) < order.unitSlot(behind));
    }

    @Test
    void decalsOfAUnitAfterATagStayAfterTheirEntitysEarlierUnits() {
        // Entity 1 is behind tag 0 (last level); after its own tag it draws decals on itself, which a later tag
        // covers, and that tag covers a later entity: by tags alone the decals would go a level before their body.
        SeeThroughOrder order = new SeeThroughOrder();
        int first = order.addTag(0, 0);
        order.setRect(first, -0.5f, -0.5f, -0.3f, 0.5f);
        int body = order.addUnit(1, SeeThroughOrder.UNIT_SOLID);
        order.setRect(body, -0.45f, -0.1f, -0.35f, 0.1f);
        int own = order.addTag(1, SeeThroughOrder.POST_TRANSLUCENT);
        order.setRect(own, 0.8f, 0.8f, 0.9f, 0.9f);
        int decals = order.addUnit(1, SeeThroughOrder.UNIT_SOLID | SeeThroughOrder.UNIT_DECAL);
        order.setRect(decals, 0.1f, 0.1f, 0.2f, 0.2f);
        int later = order.addTag(2, 0);
        order.setRect(later, 0.15f, 0.15f, 0.3f, 0.3f);
        int last = order.addUnit(3, SeeThroughOrder.UNIT_SOLID);
        order.setRect(last, 0.25f, 0.25f, 0.4f, 0.4f);
        order.solve();
        assertTrue(order.seeThroughSlot(first) < order.unitSlot(body));
        assertTrue(order.unitSlot(body) <= order.unitSlot(decals), "decals after their body");
        assertTrue(order.unitSlot(decals) < order.seeThroughSlot(later));
        assertTrue(order.seeThroughSlot(later) < order.unitSlot(last));
    }
}
