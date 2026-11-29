// Frustum planes and shadow-caster culling shared by the terrain renderer and shadow_culling_test.cpp.
// No D3D12 dependency.
#pragma once

#include <cmath>

struct Plane {
    float a, b, c, d, length;
};

// Planes of a D3D clip-space view-projection (column-major float[16]); inside when a x + b y + c z + d >= 0.
// Order: x+, x-, y+, y-, near (z >= 0), far.
inline void extractFrustum(const float* m, Plane* planes) {
    auto at = [m](int row, int column) { return m[column * 4 + row]; };
    for (int index = 0; index < 6; ++index) {
        const int axis = index / 2;
        const float sign = index % 2 == 0 ? 1.0f : -1.0f;
        Plane plane = {};
        if (axis == 2 && sign > 0.0f) { // near: z >= 0 (clip D3D)
            plane = {at(2, 0), at(2, 1), at(2, 2), at(2, 3), 0.0f};
        } else {
            plane = {at(3, 0) + sign * at(axis, 0), at(3, 1) + sign * at(axis, 1),
                    at(3, 2) + sign * at(axis, 2), at(3, 3) + sign * at(axis, 3), 0.0f};
        }
        plane.length = std::sqrt(plane.a * plane.a + plane.b * plane.b + plane.c * plane.c);
        planes[index] = plane;
    }
}

/**
 * Shadow-caster culling (the technique of Iris's shadow culling, exact variant). A box of shadow-casting geometry is
 * skipped only when nothing it draws can change what is seen:
 * 1. it lies entirely outside the shadow map's orthographic volume on one side; with depth clipping on, such
 *    geometry writes no texel;
 * 2. or it lies entirely outside a camera frustum plane that travelling along the light moves further outside
 *    (n . d <= 0): a shadow reaching a visible point P = C + t d (t >= 0) implies n . C >= n . P for those planes, so C
 *    would be inside them. The near plane is not used (its outside holds points just in front of the eye).
 * shadow: row-vector view-projection (v * M, row-major) of the shadow camera; frustum: the camera's planes (see
 * extractFrustum); travel: light direction from the light towards the scene; low/high: the box. All in the same
 * camera-relative coordinates.
 */
inline bool shadowCasterNeeded(const float* shadow, const Plane* frustum, const float* travel, const float* low,
        const float* high) {
    int outside[6] = {};
    for (int corner = 0; corner < 8; ++corner) {
        const float p[3] = {(corner & 1) ? high[0] : low[0], (corner & 2) ? high[1] : low[1], (corner & 4) ? high[2] : low[2]};
        float clip[3];
        for (int column = 0; column < 3; ++column)
            clip[column] = p[0] * shadow[column] + p[1] * shadow[4 + column] + p[2] * shadow[8 + column] + shadow[12 + column];
        outside[0] += clip[0] < -1.0f; outside[1] += clip[0] > 1.0f;
        outside[2] += clip[1] < -1.0f; outside[3] += clip[1] > 1.0f;
        outside[4] += clip[2] < 0.0f;  outside[5] += clip[2] > 1.0f;
    }
    for (int side = 0; side < 6; ++side) if (outside[side] == 8) return false;
    for (int index = 0; index < 6; ++index) {
        if (index == 4) continue; // near plane
        const Plane& plane = frustum[index];
        if (plane.a * travel[0] + plane.b * travel[1] + plane.c * travel[2] > 0.0f) continue;
        const float px = plane.a >= 0 ? high[0] : low[0], py = plane.b >= 0 ? high[1] : low[1], pz = plane.c >= 0 ? high[2] : low[2];
        if (plane.a * px + plane.b * py + plane.c * pz + plane.d < 0.0f) return false;
    }
    return true;
}
