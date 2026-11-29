// Links between the DX12 backend (dx12_backend.cpp) and the hybrid terrain renderer (dx12_gl_interop.cpp), which live
// in the same DLL. When the backend runs (-Ddirect.phase1.shadow), the terrain renderer is created on the backend's
// device, so the backend can composite the terrain image itself instead of going through OpenGL.
#pragma once
#include <d3d12.h>

/** The backend's device with a reference added for the caller, or nullptr when the backend is not running. */
ID3D12Device* directBackendDevice();

/** The terrain renderer's latest output; false when it is not initialized. No references are added. */
struct DirectTerrainOutput {
    ID3D12Resource* color;   // kColorFormat, top-down rows, RENDER_TARGET at rest
    ID3D12Resource* depth;   // R32_TYPELESS (D32_FLOAT), OpenGL window depth, DEPTH_WRITE at rest
    ID3D12Fence* fence;      // reaches the frame's ready value when its terrain is rendered
    ID3D12CommandQueue* queue;
    ID3D12Resource* depthBridge; // R32_FLOAT scene depth read by the pack passes, COMMON at rest; null without the bridge
    UINT width, height;
};
bool directTerrainOutput(DirectTerrainOutput* out);

/** Borrowed final world-pass texture for this exact submission, in PIXEL_SHADER_RESOURCE state. */
ID3D12Resource* directWorldColor(UINT64 readyValue);

/**
 * Before another queue writes the shared images (shadow mode): returns them from D3D11On12, which holds them after an
 * OpenGL lock, and signals fence to value on the terrain queue after that release.
 */
bool directTerrainHandOff(ID3D12Fence* fence, UINT64 value);

/**
 * DX12 alone renders (no OpenGL consumer): the renderer stops exporting its depth into the bridge after each frame and
 * stops handing its images to D3D11On12. The backend reads the renderer's color and depth targets directly.
 */
void directTerrainBackendOnly(bool enabled);

/**
 * DX12 alone, before a world frame: the backend's scene color (bottom-up rows, in state) may receive the last world
 * pass directly. Valid for the next world frame only; the renderer leaves it in RENDER_TARGET state when it uses it.
 */
void directOfferWorldScene(ID3D12Resource* color, D3D12_RESOURCE_STATES state);

/**
 * DX12 alone: whether every configured world pass can read the scene depth where it is (bottom-up rows), so the backend
 * does not have to copy it into the depth bridge. Compiles the variants on first use. intoScene: the last pass will
 * also be offered the scene color. See buildSceneDepthPasses.
 */
bool directCanReadSceneDepth(bool intoScene);

/**
 * After directCanReadSceneDepth returned true, before that world frame: the scene's D32 depth, in
 * PIXEL_SHADER_RESOURCE | NON_PIXEL_SHADER_RESOURCE, which the passes read instead of the bridge; null reads the
 * bridge. Valid for the next world frame only; the renderer leaves its state unchanged.
 */
void directOfferSceneDepth(ID3D12Resource* depth);

/** True when world frame readyValue drew its last pass into the offered scene (nothing to import). */
bool directWorldWroteScene(UINT64 readyValue);

/**
 * DX12 alone, right before a terrain frame: the backend submitted everything up to here (the sky) and signaled fence to
 * value; its scene color (RENDER_TARGET) and depth (DEPTH_WRITE) may receive the opaque terrain directly, with
 * mirrored rows. Valid for the next terrain frame only; the renderer leaves both in the same states.
 */
void directOfferTerrainScene(ID3D12Resource* color, ID3D12Resource* depth, ID3D12Fence* fence, UINT64 value);

/** True when terrain frame readyValue drew its opaque terrain into the offered scene (nothing to composite). */
bool directTerrainWroteScene(UINT64 readyValue);

/** True when the next translucent terrain submission can draw into the DX12-only backend's scene. */
bool directCanRenderTranslucentIntoScene();

/** Supplies matching RGBA8 and D32 views and the backend submission that produced the scene. */
void directOfferTranslucentScene(ID3D12Resource* color, ID3D12Resource* depth, ID3D12Fence* fence, UINT64 value);

/** True when this exact translucent submission wrote the offered attachments directly. */
bool directTranslucentWroteScene(UINT64 readyValue);
