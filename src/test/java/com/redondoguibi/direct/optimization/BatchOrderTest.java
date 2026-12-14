package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

/** Draw order of batched entity render types (Iris-style): classes in order, model-local relations kept. */
class BatchOrderTest {
    private static final int OPAQUE = EntityBatching.OPAQUE, DECAL = EntityBatching.DECAL, TRANSLUCENT = EntityBatching.TRANSLUCENT;

    @Test
    void withoutRelationsTheOrderIsFirstUse() {
        var order = new BatchOrder<String>();
        for (String type : List.of("cow", "sheep", "pig", "cow", "sheep")) {
            order.startGroup();
            order.use(type, OPAQUE);
            order.endGroup();
        }
        assertEquals(List.of("cow", "sheep", "pig"), order.order());
    }

    @Test
    void classesAreDrawnOpaqueThenDecalsThenTranslucent() {
        var order = new BatchOrder<String>();
        order.startGroup();
        order.use("shadow", TRANSLUCENT);
        order.use("eyes", TRANSLUCENT);
        order.use("decal", DECAL);
        order.use("spider", OPAQUE);
        order.endGroup();
        assertEquals(List.of("spider", "decal", "shadow", "eyes"), order.order());
    }

    @Test
    void overlaysStayAfterTheirBaseAcrossModels() {
        // Villager A: type then profession; villager C uses a type first used after the profession. Grouping by first
        // use alone would draw P1 before T2 and lose C's overlay (equal depth, LEQUAL): the edge T2 -> P1 prevents it.
        var order = new BatchOrder<String>();
        order.startGroup(); order.use("T1", OPAQUE); order.use("P1", OPAQUE); order.endGroup();
        order.startGroup(); order.use("T2", OPAQUE); order.use("P1", OPAQUE); order.endGroup();
        List<String> sequence = order.order();
        assertTrue(sequence.indexOf("T1") < sequence.indexOf("P1"));
        assertTrue(sequence.indexOf("T2") < sequence.indexOf("P1"));
    }

    @Test
    void relationsAreLocalToAModel() {
        // Consecutive models never relate to each other: B then A in different models adds no edge.
        var order = new BatchOrder<String>();
        order.startGroup(); order.use("A", OPAQUE); order.endGroup();
        order.startGroup(); order.use("B", OPAQUE); order.endGroup();
        order.startGroup(); order.use("B", OPAQUE); order.use("A", OPAQUE); order.endGroup();
        assertEquals(List.of("B", "A"), order.order());
    }

    @Test
    void cyclesKeepTheFirstRelationSeen() {
        var order = new BatchOrder<String>();
        order.startGroup(); order.use("A", OPAQUE); order.use("B", OPAQUE); order.endGroup();
        order.startGroup(); order.use("B", OPAQUE); order.use("A", OPAQUE); order.endGroup();
        assertEquals(List.of("A", "B"), order.order());
    }

    @Test
    void relationsSkipOtherClasses() {
        // Base, shadow (translucent), overlay: the opaque relation base -> overlay still holds.
        var order = new BatchOrder<String>();
        order.startGroup(); order.use("overlay", OPAQUE); order.endGroup();
        order.startGroup(); order.use("base", OPAQUE); order.use("shadow", TRANSLUCENT); order.use("overlay", OPAQUE); order.endGroup();
        List<String> sequence = order.order();
        assertTrue(sequence.indexOf("base") < sequence.indexOf("overlay"));
        assertEquals("shadow", sequence.get(2));
    }

    @Test
    void randomScenesEmitEveryTypeOnceAndKeepAllAcyclicRelations() {
        Random random = new Random(7);
        for (int scene = 0; scene < 500; scene++) {
            var order = new BatchOrder<Integer>();
            int types = 2 + random.nextInt(20);
            int[] classes = new int[types];
            for (int t = 0; t < types; t++) classes[t] = random.nextInt(3);
            // Models draw types in increasing id order, so every relation is acyclic and must hold.
            List<int[]> relations = new ArrayList<>();
            int used = 0;
            for (int model = 0; model < 30; model++) {
                order.startGroup();
                int[] last = {-1, -1, -1};
                for (int t = 0; t < types; t++) {
                    if (random.nextInt(4) != 0) continue;
                    order.use(t, classes[t]);
                    used |= 1 << t;
                    if (last[classes[t]] >= 0) relations.add(new int[] {last[classes[t]], t});
                    last[classes[t]] = t;
                }
                order.endGroup();
            }
            List<Integer> sequence = order.order();
            assertEquals(Integer.bitCount(used), sequence.size());
            assertEquals(Integer.bitCount(used), new java.util.HashSet<>(sequence).size());
            for (int[] relation : relations)
                assertTrue(sequence.indexOf(relation[0]) < sequence.indexOf(relation[1]), "scene " + scene);
            for (int i = 1; i < sequence.size(); i++)
                assertTrue(classes[sequence.get(i - 1)] <= classes[sequence.get(i)], "classes in order");
        }
    }

    @Test
    void tagSlackSwitch() {
        assertEquals(0.5f, EntityBatching.slack(null), "default");
        assertEquals(0f, EntityBatching.slack("0"), "exact");
        assertEquals(0.25f, EntityBatching.slack(" 0.25 "));
        assertEquals(0.5f, EntityBatching.slack("abc"), "unreadable: default");
        assertEquals(0.5f, EntityBatching.slack("2"), "out of range: default");
        assertEquals(0.5f, EntityBatching.slack("-1"), "out of range: default");
    }

    @Test
    void classificationRule() {
        // noBlend, equalDepth, lequalDepth, colorDepthWrite, noLayering
        assertEquals(OPAQUE, EntityBatching.classOf(true, false, true, true, true), "entity solid / cutout");
        assertEquals(DECAL, EntityBatching.classOf(true, true, false, true, true), "equal depth decal");
        assertEquals(DECAL, EntityBatching.classOf(true, false, true, true, false), "armour (view offset layering)");
        assertEquals(TRANSLUCENT, EntityBatching.classOf(false, false, true, true, true), "entity translucent");
        assertEquals(TRANSLUCENT, EntityBatching.classOf(false, false, true, false, false), "shadow");
        assertEquals(EntityBatching.SEE_THROUGH, EntityBatching.classOf(false, false, false, false, true), "no depth test (see-through text)");
        assertEquals(EntityBatching.SEE_THROUGH, EntityBatching.classOf(true, false, false, true, true), "no depth test, opaque");
        assertEquals(TRANSLUCENT, EntityBatching.classOf(true, false, true, false, true), "opaque without depth write");
    }
}
