package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Random;

import org.junit.jupiter.api.Test;

import net.minecraft.core.Direction;

/**
 * The angle test may only refuse straight paths that no line of sight can take. Checked by
 * construction: random cameras and random entry points, extended to the opposite face; whenever the
 * extended ray really leaves through that face, the test must allow the path, also for any camera
 * still inside the same 8-block cell (vanilla's graph reuse window).
 */
class GraphAngleCullingTest {
    @Test
    void neverRefusesARealisableStraightCrossing() {
        Random random = new Random(1234);
        int realisable = 0;
        for (int trial = 0; trial < 400_000; trial++) {
            int axis = random.nextInt(3);
            // Section occupies [0,16)^3, centre (8,8,8). Camera anywhere within 120 blocks, outside the box.
            double[] camera = {random.nextDouble() * 240 - 120, random.nextDouble() * 240 - 120, random.nextDouble() * 240 - 120};
            boolean entersLow = camera[axis] < 0;
            if (!entersLow && camera[axis] < 16) continue;
            double[] entry = {random.nextDouble() * 16, random.nextDouble() * 16, random.nextDouble() * 16};
            entry[axis] = entersLow ? 0 : 16;
            double exitPlane = entersLow ? 16 : 0;
            double t = (exitPlane - camera[axis]) / (entry[axis] - camera[axis]);
            boolean inside = true;
            for (int k = 0; k < 3; k++) {
                if (k == axis) continue;
                double coordinate = camera[k] + (entry[k] - camera[k]) * t;
                inside &= coordinate >= 0 && coordinate <= 16;
            }
            if (!inside) continue;
            realisable++;
            Direction exit = switch (axis) {
                case 0 -> entersLow ? Direction.EAST : Direction.WEST;
                case 1 -> entersLow ? Direction.UP : Direction.DOWN;
                default -> entersLow ? Direction.SOUTH : Direction.NORTH;
            };
            // The graph may have been built from any camera within 8 blocks on each axis of the current one.
            for (int drift = 0; drift < 4; drift++) {
                double ox = drift == 0 ? 0 : random.nextDouble() * 16 - 8;
                double oy = drift == 0 ? 0 : random.nextDouble() * 16 - 8;
                double oz = drift == 0 ? 0 : random.nextDouble() * 16 - 8;
                assertFalse(GraphAngleCulling.straightThroughImpossible(exit,
                        camera[0] + ox - 8, camera[1] + oy - 8, camera[2] + oz - 8),
                        () -> "refused a visible crossing from camera " + java.util.Arrays.toString(camera));
            }
        }
        assertTrue(realisable > 10_000, "the property must be exercised: " + realisable);
    }

    @Test
    void refusesDistantShallowCrossings() {
        // A cave shaft 80 blocks away horizontally and 10 below: no straight vertical sight line.
        assertTrue(GraphAngleCulling.straightThroughImpossible(Direction.DOWN, 80, 10, 0));
        assertTrue(GraphAngleCulling.straightThroughImpossible(Direction.UP, -5, -3, 60));
        // A tunnel seen end-on keeps its straight path.
        assertFalse(GraphAngleCulling.straightThroughImpossible(Direction.EAST, 80, 10, 0));
        // Near the camera nothing is refused.
        assertFalse(GraphAngleCulling.straightThroughImpossible(Direction.DOWN, 20, 0, 20));
        assertFalse(GraphAngleCulling.straightThroughImpossible(Direction.NORTH, 0, 0, 0));
    }
}
