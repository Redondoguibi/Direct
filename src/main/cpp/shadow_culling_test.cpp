// Brute-force check of shadowCasterNeeded: every box it skips must be unable to change the image. A box matters when
// one of its points C lies inside the shadow map's volume (it writes a texel) and the light travelling from C reaches
// a point P = C + t d (t >= 0) inside the camera frustum (a visible receiver reads that texel). Matrices are built as
// the terrain renderer builds them.
#include "shadow_culling.h"

#include <DirectXMath.h>

#include <cstdio>
#include <random>

using namespace DirectX;

namespace {

bool insideLightVolume(const float* shadow, const float* p) {
    float clip[3];
    for (int column = 0; column < 3; ++column)
        clip[column] = p[0] * shadow[column] + p[1] * shadow[4 + column] + p[2] * shadow[8 + column] + shadow[12 + column];
    return clip[0] >= -1 && clip[0] <= 1 && clip[1] >= -1 && clip[1] <= 1 && clip[2] >= 0 && clip[2] <= 1;
}

bool insideFrustum(const Plane* planes, const float* p) {
    for (int i = 0; i < 6; ++i)
        if (planes[i].a * p[0] + planes[i].b * p[1] + planes[i].c * p[2] + planes[i].d < 0) return false;
    return true;
}

} // namespace

int main() {
    std::mt19937 random(20261124);
    std::uniform_real_distribution<float> unit(0.0f, 1.0f);
    long long boxes = 0, culled = 0, violations = 0;
    for (int config = 0; config < 300; ++config) {
        // Sun as the renderer sees it: (-sin a, cos a, 0); the shadow camera sits at sun * 128 looking at the origin.
        const float angle = unit(random) * 6.2831853f;
        const float sun[3] = {-std::sin(angle), std::cos(angle), 0.0f};
        const XMVECTOR eye = XMVectorSet(sun[0] * 128, sun[1] * 128, sun[2] * 128, 1);
        const XMMATRIX shadowMatrix = XMMatrixMultiply(XMMatrixLookAtLH(eye, XMVectorZero(), XMVectorSet(0, 0, 1, 0)),
                XMMatrixOrthographicLH(96, 96, 0.1f, 256));
        XMFLOAT4X4 shadow;
        XMStoreFloat4x4(&shadow, shadowMatrix);
        const float travel[3] = {-sun[0], -sun[1], -sun[2]};
        // Camera at the origin (camera-relative coordinates), random orientation, perspective D3D projection.
        const float yaw = unit(random) * 6.2831853f, pitch = (unit(random) - 0.5f) * 3.0f;
        const XMVECTOR forward = XMVectorSet(std::cos(pitch) * std::sin(yaw), std::sin(pitch), std::cos(pitch) * std::cos(yaw), 0);
        const XMMATRIX view = XMMatrixLookToLH(XMVectorZero(), forward, XMVectorSet(0, 1, 0, 0));
        const XMMATRIX projection = XMMatrixPerspectiveFovLH(1.2f + unit(random), 1.0f + unit(random), 0.05f, 400);
        XMFLOAT4X4 camera;
        XMStoreFloat4x4(&camera, XMMatrixMultiply(view, projection));
        Plane planes[6];
        extractFrustum(&camera.m[0][0], planes);
        for (int b = 0; b < 400; ++b) {
            const float center[3] = {(unit(random) - 0.5f) * 160, (unit(random) - 0.5f) * 160, (unit(random) - 0.5f) * 160};
            const float half[3] = {0.5f + unit(random) * 10, 0.5f + unit(random) * 10, 0.5f + unit(random) * 10};
            const float low[3] = {center[0] - half[0], center[1] - half[1], center[2] - half[2]};
            const float high[3] = {center[0] + half[0], center[1] + half[1], center[2] + half[2]};
            ++boxes;
            if (shadowCasterNeeded(&shadow.m[0][0], planes, travel, low, high)) continue;
            ++culled;
            bool matters = false;
            for (int i = 0; i <= 6 && !matters; ++i)
                for (int j = 0; j <= 6 && !matters; ++j)
                    for (int k = 0; k <= 6 && !matters; ++k) {
                        const float c[3] = {low[0] + (high[0] - low[0]) * i / 6, low[1] + (high[1] - low[1]) * j / 6,
                                low[2] + (high[2] - low[2]) * k / 6};
                        if (!insideLightVolume(&shadow.m[0][0], c)) continue;
                        for (float t = 0; t <= 400 && !matters; t += 0.5f) {
                            const float p[3] = {c[0] + travel[0] * t, c[1] + travel[1] * t, c[2] + travel[2] * t};
                            if (insideFrustum(planes, p)) matters = true;
                        }
                    }
            if (matters) ++violations;
        }
    }
    std::printf("boxes=%lld culled=%lld (%.1f%%) violations=%lld\n", boxes, culled, 100.0 * culled / boxes, violations);
    return violations == 0 && culled > 0 ? 0 : 1;
}
