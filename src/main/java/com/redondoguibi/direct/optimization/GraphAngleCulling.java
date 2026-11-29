package com.redondoguibi.direct.optimization;

import net.minecraft.core.Direction;

/**
 * Sodium's angle occlusion in OcclusionCuller, made strictly conservative for vanilla's section graph.
 *
 * <p>A sight line can cross a 16-block section straight from one face to the opposite one (say top
 * to bottom) only if its displacement along that axis dominates: entering anywhere on the top face
 * and leaving anywhere on the bottom face moves at most 16 blocks sideways while moving 16 down, so
 * {@code |ry| >= |rx|} and {@code |ry| >= |rz|}. Every point of the section is within 8 blocks of its
 * centre on each axis. When {@code |dx| - 8 > |dy| + 8} for the camera-to-centre offset, every ray from
 * the camera into the section has {@code |rx| > |ry|}, so no line of sight goes straight through
 * vertically, and the graph may drop that edge without hiding anything vanilla's graph would show.
 * Vanilla also keeps a graph while the camera stays in the same 8-block cell (it rebuilds when the
 * camera crosses one), so the camera may be up to 8 blocks from where the test ran on each axis;
 * that shifts the difference by less than 16 more, hence a 32-block margin.
 *
 * <p>Sodium tests the centres alone ({@code |dx| > |dy|}); the margin trades some of its pruning
 * for exactness, which matters near the camera. Edges that turn (top to side) are never touched, so
 * every path a real sight line takes stays in the graph.
 */
public final class GraphAngleCulling {
    /** 16 for the two 8-block centre offsets, plus 16 for the camera drifting inside its 8-block cell. */
    static final double MARGIN = 32.0;

    private GraphAngleCulling() {}

    /**
     * Whether a straight-through traversal leaving the section through {@code exit} is impossible.
     * {@code dx, dy, dz} is the camera position minus the section centre.
     */
    public static boolean straightThroughImpossible(Direction exit, double dx, double dy, double dz) {
        double ax = Math.abs(dx), ay = Math.abs(dy), az = Math.abs(dz);
        return switch (exit.getAxis()) {
            case X -> Math.max(ay, az) - ax > MARGIN;
            case Y -> Math.max(ax, az) - ay > MARGIN;
            case Z -> Math.max(ax, ay) - az > MARGIN;
        };
    }
}
