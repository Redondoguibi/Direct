#include "shadow_culling.h"
#include <jni.h>
#include <windows.h>
#include <d3d11.h>
#include <d3d11on12.h>
#include <d3d12.h>
#include <d3dcompiler.h>
#include <d3d12shader.h>
#include <dxgi1_4.h>
#include <DirectXMath.h>
#include <array>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <deque>
#include <fstream>
#include <future>
#include <limits>
#include <map>
#include <regex>
#include <iterator>
#include <mutex>
#include <string>
#include <system_error>
#include <thread>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include "direct_shared.h"

#include "bc7_encoder.h"

namespace {

constexpr UINT64 kFenceError = std::numeric_limits<UINT64>::max();
constexpr DWORD kFenceWaitTimeoutMs = 5000;
constexpr UINT kVertexStride = 20;
constexpr UINT kLayerCount = 4;
constexpr UINT kFramesInFlight = 3;
// World-pass GPU timers have their own ring: a frame can submit several stages (terrain, translucency, world), so
// indexing them by frame slot made the world timer of a pack with translucency land on the same slot every frame and
// be reset before it was read (Solaris always showed 0.00 ms).
constexpr UINT kWorldTimers = 6;
bool g_backendOnly = false; // directTerrainBackendOnly
// Java sets this before creating a renderer. False (DX12 alone presents the frame): no D3D11On12 device, no wrapped
// resources and no WGL sharing; the backend reads the renderer's D3D12 images directly.
bool g_openGlBridgeRequested = true;
bool g_exactWorldScene = false; // NativeDx12.setExactWorldScene
constexpr UINT kAtlasSlots = 64;
constexpr UINT kDrawConstantCount = 5;
constexpr UINT kMaxExtensionPasses = 8;
constexpr UINT kPassInputCount = 3;
constexpr UINT kLdrPassTargets = 2;
constexpr UINT kPassTargets = 4;
constexpr char kHdrPassDirective[] = "// direct:target=rgba16f\n";
constexpr UINT kPassUniformFloatCount = 252;
constexpr UINT kPassConstantCount = 256;
constexpr UINT kPackOptionCount = 32;
constexpr UINT kBuiltInGeometryConstants = 68;
constexpr UINT kGeometryConstantCount = kBuiltInGeometryConstants + kPackOptionCount;
constexpr UINT kGeometryConstantBytes = 512; // CBV allocation remains 256-byte aligned.
constexpr jsize kMaxAtlasLevels = 16;
constexpr float kSectionRadius = 13.8564f; // sqrt(3) * 8
constexpr float kClearColor[4] = {0.0f, 0.0f, 0.0f, 0.0f};
constexpr DXGI_FORMAT kColorFormat = DXGI_FORMAT_R8G8B8A8_UNORM;
constexpr DXGI_FORMAT kDepthFormat = DXGI_FORMAT_D32_FLOAT;
constexpr D3D12_RESOURCE_STATES kTerrainBufferState = D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER
        | D3D12_RESOURCE_STATE_INDEX_BUFFER;
// Slot 63 is sampled by the terrain vertex shader.
constexpr auto kLightmapReadState = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;

// Cutoffs verificados nos shaders vanilla 1.21.1 rendertype_cutout*.fsh.
constexpr float kLayerAlphaCutoff[kLayerCount] = {-1.0f, 0.5f, 0.1f, -1.0f};

constexpr char kExtensionVertexShader[] = R"(
struct VertexOutput { float4 position : SV_Position; };
VertexOutput vsMain(uint vertexId : SV_VertexID) {
    float2 position = float2((vertexId << 1) & 2, vertexId & 2);
    VertexOutput output;
    output.position = float4(position * float2(2.0, -2.0) + float2(-1.0, 1.0), 0.0, 1.0);
    return output;
}
)";

// V2, 20 bytes: posição/light/cor/UV (16), normal SNORM8 xyz e material/flag (4).
constexpr char kTerrainShader[] = R"(
cbuffer FrameConstants : register(b0) { float4x4 viewProjection; float4 fogColor; float4 fogParams; float4 colorModulator; };
cbuffer DrawConstants : register(b1) { float3 sectionOffset; float alphaCutoff; uint atlasIndex; };
Texture2D atlasTextures[ATLAS_SLOTS] : register(t0);
SamplerState atlasSampler : register(s0);
SamplerState lightSampler : register(s1);
cbuffer GeometryConstants : register(b2) {
    float4x4 shadowVP; float4 strengths; float4 sunTime; float4 geometryParams;
    float4x4 inverseVP; float4x4 worldVP; float4 cameraPhase; float4 materials; float4 PackOptions[8];
#ifdef DIRECT_TRANSLUCENCY_INTO_SCENE
    float directTranslucentSceneHeight;
#endif
};
Texture2D SceneColor : register(t64);
Texture2D<float> SceneDepth : register(t65);
Texture2D<float> ShadowMap : register(t66);
SamplerComparisonState shadowSampler : register(s2);
// Integer spatial harmonics keep the camera's 4096-block phase wrap continuous.
static const float phaseUnit=6.28318530718/4096.0;
struct VertexInput { uint4 position : POSITION; float4 color : COLOR; float2 uv : TEXCOORD0;
#if DIRECT_GEOMETRY
    float4 normal:NORMAL; uint material:MATERIAL;
#endif
};
struct VertexOutput { float4 position : SV_Position; float4 color : COLOR; float2 uv : TEXCOORD0; float distance : TEXCOORD1;
#if DIRECT_GEOMETRY
    float3 world:TEXCOORD2; float3 normal:TEXCOORD3; nointerpolation uint material:TEXCOORD4; float4 surface:TEXCOORD5;
#endif
};
#ifdef DIRECT_PACK
VertexOutput packVertex(VertexInput input, VertexOutput vanilla);
float4 packOpaque(VertexOutput input, float4 vanilla);
float4 packCutout(VertexOutput input, float4 vanilla);
float4 packTranslucent(VertexOutput input, float4 vanilla);
void packShadow(VertexOutput input, float alpha);
#endif

VertexOutput vsMain(VertexInput input) {
    VertexOutput output;
    float3 local = float3(input.position.xyz) * (1.0 / 1024.0) - 16.0;
    float3 world=local+sectionOffset;
#if DIRECT_GEOMETRY
    uint material=input.material&127;
#ifndef DIRECT_LEAN
    if(material==5 && strengths.y>0 && (input.material&128)!=0)
        world.y+=sin(((world.x+cameraPhase.x)*847+(world.z+cameraPhase.z)*587)*phaseUnit+sunTime.w*1.4)*strengths.y*.015;
    if(strengths.w>0 && (material==3 || material==8 || material==9)){
        float weight=material==8?((input.material&128)!=0?1.0:0.0):1.0;
        float wave=sin(((world.x+cameraPhase.x)*359+(world.z+cameraPhase.z)*254)*phaseUnit+sunTime.w*1.8);
        world.xz+=float2(wave,sin(wave+sunTime.w))*strengths.w*.06*weight;
    }
#endif
    output.world=world;output.normal=input.normal.xyz;output.material=material;
    output.surface=float4(input.color.rgb,saturate(float(input.position.w >> 8)/240.0));
#endif
    output.position = mul(viewProjection, float4(world, 1.0));
    float2 lightUv = float2(input.position.w & 255, input.position.w >> 8) / 256.0;
    output.color = input.color * atlasTextures[63].SampleLevel(lightSampler, clamp(lightUv, 0.5 / 16.0, 15.5 / 16.0), 0);
    float3 pos = local + sectionOffset;
    output.distance = fogParams.z == 0 ? length(pos) : max(length(pos.xz), abs(pos.y));
    // glGetTexImage's first (bottom) row is uploaded as D3D12 row 0, so vanilla atlas UVs
    // address the same texels without a vertical flip.
    output.uv = input.uv;
#ifdef DIRECT_PACK
    output = packVertex(input, output);
#endif
    // The DX12-only backend keeps OpenGL's bottom-up rows.
#ifdef DIRECT_TRANSLUCENCY_INTO_SCENE
    output.position.y = -output.position.y;
#else
    // For opaque/cutout terrain, fogParams.w is otherwise always 0 (Java leaves it unused).
    if (fogParams.w > 0.5) output.position.y = -output.position.y;
#endif
    return output;
}
#if DIRECT_GEOMETRY
float3 materialColor(VertexOutput input,float3 color,float3 albedo,float sunVisibility){
    float3 n=input.normal/max(length(input.normal),.00001);
    float sky=smoothstep(.5,1,input.surface.w);
    float wet=materials.y*geometryParams.z*sky*saturate(n.y);
    if(input.material==4||input.material==5||input.material==6)wet=0;
    color*=1-wet*.22;
    float gloss=materials.x*(input.material==7?.65:input.material==4?.45:input.material==5?.5:.04)+wet*.35;
    if(gloss>0 && geometryParams.y>.02){
        float3 view=-input.world/max(length(input.world),.00001);
        float3 light=sunTime.xyz/max(length(sunTime.xyz),.00001);
        float3 halfVector=view+light;halfVector/=max(length(halfVector),.00001);
        float exponent=input.material==7?48:input.material==4||input.material==5?96:24;
        float highlight=pow(saturate(dot(n,halfVector)),exponent)*saturate(dot(n,light));
        color+=float3(1,.94,.82)*highlight*gloss*sky*geometryParams.y*(1-geometryParams.z*.85)*sunVisibility;
    }
    if(input.material==6 && materials.z>0)color=lerp(color,max(color,albedo),materials.z);
    return color;
}
#endif
struct PixelOutput { float4 color : SV_Target0; };
PixelOutput psMain(VertexOutput input) {
    float4 texel;
    // The vanilla cutout layer (0.1 alpha cutoff) does not use mipmaps.
    if (alphaCutoff > 0.05 && alphaCutoff < 0.2) {
        texel = atlasTextures[atlasIndex].SampleLevel(atlasSampler, input.uv, 0);
    } else {
        texel = atlasTextures[atlasIndex].Sample(atlasSampler, input.uv);
    }
    float4 result = texel * input.color * colorModulator;
#if defined(DIRECT_CUTOUT) && !defined(DIRECT_PACK)
    clip(result.a - alphaCutoff);
#endif
#if DIRECT_GEOMETRY && !defined(DIRECT_LEAN)
    float sunVisibility=1;
    if(strengths.x>0 && geometryParams.x>.5 && geometryParams.y>.02){
        float4 lightClip=mul(shadowVP,float4(input.world,1));float3 q=lightClip.xyz/lightClip.w;
        float2 uv=q.xy*float2(.5,-.5)+.5;
        if(all(uv>0)&&all(uv<1)&&q.z>0&&q.z<1){
            float visibility=ShadowMap.SampleCmpLevelZero(shadowSampler,uv,q.z-.0012);
            float edge=saturate(min(min(uv.x,uv.y),min(1-uv.x,1-uv.y))*12);
            sunVisibility=1-(1-visibility)*edge;
            result.rgb*=1-(1-visibility)*strengths.x*.65*geometryParams.y*(1-geometryParams.z*.7)*edge;
        }
    }
    if(any(materials.xyz>0))result.rgb=materialColor(input,result.rgb,texel.rgb*input.surface.rgb*colorModulator.rgb,sunVisibility);
#endif
    if (input.distance > fogParams.x) {
        float fog = input.distance < fogParams.y ? smoothstep(fogParams.x, fogParams.y, input.distance) : 1.0;
        result.rgb = lerp(result.rgb, fogColor.rgb, fog * fogColor.a);
    }
    PixelOutput output;
    output.color = float4(result.rgb, 1.0);
#ifdef DIRECT_PACK
#ifdef DIRECT_CUTOUT
    output.color = packCutout(input, result);
#else
    output.color = packOpaque(input, output.color);
#endif
#endif
    return output;
}
void shadowMain(VertexOutput input) {
#ifdef DIRECT_PACK
    packShadow(input, atlasTextures[atlasIndex].Sample(atlasSampler, input.uv).a);
#else
    if(alphaCutoff>0)clip(atlasTextures[atlasIndex].Sample(atlasSampler,input.uv).a-alphaCutoff);
#endif
}
#if DIRECT_GEOMETRY
float3 worldFromDepth(float2 uv,float d){float4 p=mul(inverseVP,float4(uv*float2(2,-2)+float2(-1,1),d,1));return p.xyz/max(abs(p.w),.00001)*sign(p.w);}
float4 psTranslucent(VertexOutput input):SV_Target0 {
#ifdef DIRECT_TRANSLUCENCY_INTO_SCENE
    input.position.y = directTranslucentSceneHeight - input.position.y;
#endif
    float4 base=atlasTextures[atlasIndex].Sample(atlasSampler,input.uv)*input.color*colorModulator;
#ifndef DIRECT_PACK
    clip(base.a-.001);
#endif
#ifndef DIRECT_LEAN
    if(any(materials.xyz>0))base.rgb=materialColor(input,base.rgb,base.rgb,1);
    if(input.material==5 && (strengths.y>0 || strengths.z>0 || materials.w>0)){
        uint width,height;SceneDepth.GetDimensions(width,height);float2 uv=input.position.xy/float2(width,height);
        float3 normal=normalize(cross(ddx(input.world),ddy(input.world)));
        if(dot(normal,-input.world)<0)normal=-normal;
        float2 wave=float2(sin((input.world.x+cameraPhase.x)*1304*phaseUnit+sunTime.w),cos((input.world.z+cameraPhase.z)*1499*phaseUnit+sunTime.w*1.2));
        normal=normalize(normal+float3(wave.x,0,wave.y)*strengths.y*.12);
        float3 view=normalize(input.world);float fresnel=.02+.98*pow(1-saturate(dot(-view,normal)),5);
        if(strengths.y>0){
            float2 refracted=saturate(uv+wave*strengths.y*.004);
            float sceneD=SceneDepth.Load(int3(clamp(int2(refracted*float2(width,height)),int2(0,0),int2(width-1,height-1)),0));
            if(sceneD<input.position.z)refracted=uv;
            base.rgb=lerp(base.rgb,SceneColor.SampleLevel(atlasSampler,refracted,0).rgb,strengths.y*.4);
        }
        if(materials.w>0){
            int2 pixel=clamp(int2(input.position.xy),int2(0,0),int2(width-1,height-1));
            float sceneD=SceneDepth.Load(int3(pixel,0));
            float thickness=sceneD>=1?32:sceneD>input.position.z?min(length(worldFromDepth(uv,sceneD)-input.world),64):0;
            float3 transmission=exp(-float3(.22,.08,.035)*thickness*materials.w);
            base.rgb*=transmission;
            base.a=1-(1-base.a)*dot(transmission,float3(.333333,.333333,.333334));
        }
        if(strengths.z>0){
            float3 reflected=fogColor.rgb;float3 direction=reflect(view,normal);bool hit=false;
            int steps=geometryParams.w<.5?6:geometryParams.w<1.5?10:16;
            for(int i=1;i<=16;i++){
                if(i>steps)break;float distance=.2+float(i)*float(i)*.08;
                float3 ray=input.world+normal*.04+direction*distance;float4 clipP=mul(worldVP,float4(ray,1));if(clipP.w<=0)break;
                float3 projected=clipP.xyz/clipP.w;float2 hitUV=projected.xy*float2(.5,-.5)+.5;
                if(any(hitUV<0)||any(hitUV>1))break;
                int2 pixel=clamp(int2(hitUV*float2(width,height)),int2(0,0),int2(width-1,height-1));float d=SceneDepth.Load(int3(pixel,0));
                if(d<1 && projected.z>d && length(worldFromDepth(hitUV,d)-ray)<.6){reflected=SceneColor.SampleLevel(atlasSampler,hitUV,0).rgb;hit=true;break;}
            }
            base.rgb=lerp(base.rgb,reflected,saturate(fresnel*strengths.z*(hit?1:.5)));
        }
    }
#endif
    if(input.distance>fogParams.x){float fog=input.distance<fogParams.y?smoothstep(fogParams.x,fogParams.y,input.distance):1;base.rgb=lerp(base.rgb,fogColor.rgb,fog*fogColor.a);}
    #ifdef DIRECT_PACK
    return packTranslucent(input, base);
#else
    return base;
#endif
}
#endif

)";

struct ArenaPage {
    ID3D12Resource* resource;
    UINT64 capacity;
    D3D12_RESOURCE_STATES state;
    bool uploadQueued;
    std::map<UINT64, UINT64> freeRanges;
};

template<class Index>
void copySortedQuadIndices(uint8_t* destination, const std::vector<std::array<Index, 6>>& quads,
        const std::vector<UINT>& order) {
    for (UINT quad : order) {
        std::memcpy(destination, quads[quad].data(), 6 * sizeof(Index));
        destination += 6 * sizeof(Index);
    }
}

// Face-direction groups (technique of Sodium's block-face culling): opaque/cutout quads of a
// section are stably partitioned by their exact geometric facing at upload. Per frame, groups
// whose every quad is back-facing are not submitted at all, instead of being vertex-shaded and
// then rejected by the rasterizer.
constexpr UINT kCulledLayers = 3;   // solid, cutoutMipped, cutout; translucency has its own order
constexpr UINT kFaceCount = 7;
// Order +X +Z unaligned +Y -Y -Z -X. A camera sees one side per axis of most sections; with this
// order two of the four above-ground combinations leave every back-facing group at the ends of
// the layer, where trimming them costs no extra draw.
constexpr UINT kUnalignedFace = 2;
constexpr int kFaceAxis[kFaceCount] = {0, 2, -1, 1, 1, 2, 0};
constexpr int kFaceSign[kFaceCount] = {1, 1, 0, 1, -1, -1, -1};
constexpr UINT kPositiveFace[3] = {0, 3, 1};
constexpr UINT kNegativeFace[3] = {6, 4, 5};
constexpr UINT8 kAllFaces = (1u << kFaceCount) - 1;
// A back-facing group BETWEEN two submitted ones only becomes a separate draw when it is large;
// smaller gaps are submitted (and rasterizer-culled) to avoid paying per-draw overhead for them.
constexpr UINT kMaxMergedGapIndices = 256 * 6;

struct FaceGroup {
    UINT start;
    UINT count;
    float minPlane; // section-local plane coordinate range of the group's quads
    float maxPlane;
};

struct TerrainSection {
    jlong key;
    int x;
    int y;
    int z;
    UINT layerIndexCounts[kLayerCount];
    UINT layerStart[kLayerCount];
    FaceGroup faces[kCulledLayers][kFaceCount];
    // Layers containing vertex-animated materials (wind foliage / water waves): facing can change
    // in the vertex shader, so their groups are only culled while that animation is disabled.
    bool windAnimated[kCulledLayers];
    bool waveAnimated[kCulledLayers];
    // Section-local range of every vertex position (blocks), for shadow-caster culling.
    float boundsMin[3];
    float boundsMax[3];
    ArenaPage* page;
    UINT64 allocationOffset;
    UINT64 allocationSize;
    D3D12_VERTEX_BUFFER_VIEW vertexView;
    D3D12_INDEX_BUFFER_VIEW indexView;
    std::vector<std::array<float, 3>> transparentCenters;
    // Only the array matching indexView.Format is populated at mesh upload.
    std::vector<std::array<UINT16, 6>> transparent16;
    std::vector<std::array<UINT, 6>> transparent32;
    mutable std::vector<UINT> transparentOrder;
    mutable double sortCamera[3];
    mutable bool transparentOrderValid=false;
};

struct VisibleSection {
    const TerrainSection* section;
    float offset[3];
    float sortDepth;
    size_t ordinal;
    UINT8 faceMask[kCulledLayers]; // potentially front-facing groups per culled layer
};

/**
 * Emits one (startIndex, indexCount) range per submitted run of face groups. Back-facing groups
 * at either end are always dropped; one between two front-facing runs splits them only when it
 * exceeds kMaxMergedGapIndices. Empty groups never split a run (groups are contiguous).
 */
template <class Emit>
void forEachFaceRun(const TerrainSection* section, UINT layer, UINT8 mask, Emit&& emit) {
    if (mask == kAllFaces) {
        if (section->layerIndexCounts[layer]) emit(section->layerStart[layer], section->layerIndexCounts[layer]);
        return;
    }
    UINT start = 0, end = 0, gap = 0;
    bool open = false;
    for (UINT face = 0; face < kFaceCount; ++face) {
        const FaceGroup& group = section->faces[layer][face];
        if (group.count == 0) continue;
        if ((mask & (1u << face)) == 0) {
            if (open) gap += group.count;
            continue;
        }
        if (open && gap > kMaxMergedGapIndices) {
            emit(start, end - start);
            open = false;
        }
        if (!open) { start = group.start; open = true; }
        end = group.start + group.count;
        gap = 0;
    }
    if (open) emit(start, end - start);
}


/**
 * Exact facing of a 6-index quad from its quantized positions (integer cross products, no
 * tolerance): both triangles must have the same axis-aligned normal, otherwise the quad stays in
 * the unaligned group. Writes the quad's plane-coordinate range along that axis (section-local
 * blocks). The vertex normal attribute is not trusted: models may carry a face direction that
 * differs from their geometry.
 */
UINT quadFacing(const uint8_t* vertices, const UINT* quad, float* low, float* high) {
    auto position = [vertices](UINT index, int64_t out[3]) {
        uint16_t raw[3];
        std::memcpy(raw, vertices + static_cast<size_t>(index) * kVertexStride, sizeof(raw));
        out[0] = raw[0]; out[1] = raw[1]; out[2] = raw[2];
    };
    int axis = -1;
    auto triangle = [&](UINT a, UINT b, UINT c) -> UINT {
        int64_t p0[3], p1[3], p2[3];
        position(a, p0); position(b, p1); position(c, p2);
        const int64_t e1[3] = {p1[0] - p0[0], p1[1] - p0[1], p1[2] - p0[2]};
        const int64_t e2[3] = {p2[0] - p0[0], p2[1] - p0[1], p2[2] - p0[2]};
        const int64_t n[3] = {e1[1] * e2[2] - e1[2] * e2[1], e1[2] * e2[0] - e1[0] * e2[2],
                e1[0] * e2[1] - e1[1] * e2[0]};
        int nonZero = 0;
        for (int k = 0; k < 3; ++k) if (n[k] != 0) { ++nonZero; axis = k; }
        if (nonZero != 1) return kUnalignedFace;
        return n[axis] > 0 ? kPositiveFace[axis] : kNegativeFace[axis];
    };
    const UINT face = triangle(quad[0], quad[1], quad[2]);
    if (face == kUnalignedFace || triangle(quad[3], quad[4], quad[5]) != face) return kUnalignedFace;
    int64_t minimum = std::numeric_limits<int64_t>::max(), maximum = std::numeric_limits<int64_t>::min();
    for (int i = 0; i < 6; ++i) {
        int64_t p[3];
        position(quad[i], p);
        minimum = (std::min)(minimum, p[axis]);
        maximum = (std::max)(maximum, p[axis]);
    }
    *low = static_cast<float>(minimum) / 1024.0f - 16.0f;
    *high = static_cast<float>(maximum) / 1024.0f - 16.0f;
    return face;
}

/**
 * Copies {@code indices} into {@code ordered}, stably grouping each opaque/cutout layer's quads
 * by facing (translucency is copied unchanged). Relative order inside a group is preserved, so
 * coplanar ties keep vanilla's draw order. Also flags layers with vertex-animated materials.
 * Indices must already be validated against the vertex count.
 */
void partitionFaceGroups(const uint8_t* vertices, const UINT* indices, const jint* counts, UINT* ordered,
        FaceGroup (&faces)[kCulledLayers][kFaceCount], bool (&windAnimated)[kCulledLayers],
        bool (&waveAnimated)[kCulledLayers]) {
    UINT layerStart = 0;
    std::vector<UINT8> classes;
    for (UINT layer = 0; layer < kLayerCount; ++layer) {
        const UINT count = static_cast<UINT>(counts[layer]);
        const UINT* source = indices + layerStart;
        if (layer >= kCulledLayers) {
            std::memcpy(ordered + layerStart, source, static_cast<size_t>(count) * sizeof(UINT));
            layerStart += count;
            continue;
        }
        for (UINT i = 0; i < count; ++i) {
            const UINT8 material = vertices[static_cast<size_t>(source[i]) * kVertexStride + 19];
            const UINT8 kind = material & 127;
            windAnimated[layer] |= kind == 3 || kind == 8 || kind == 9;
            waveAnimated[layer] |= kind == 5 && (material & 128) != 0;
        }
        for (UINT face = 0; face < kFaceCount; ++face) {
            faces[layer][face] = {layerStart, 0, std::numeric_limits<float>::max(), -std::numeric_limits<float>::max()};
        }
        if (count % 6 != 0) { // not quads: keep the layer intact and always submitted
            for (UINT face = 0; face < kFaceCount; ++face) faces[layer][face].start = layerStart;
            faces[layer][kUnalignedFace].count = count;
            std::memcpy(ordered + layerStart, source, static_cast<size_t>(count) * sizeof(UINT));
            layerStart += count;
            continue;
        }
        const UINT quads = count / 6;
        classes.resize(quads);
        UINT quadCounts[kFaceCount] = {};
        for (UINT q = 0; q < quads; ++q) {
            float low = 0, high = 0;
            const UINT face = quadFacing(vertices, source + q * 6, &low, &high);
            classes[q] = static_cast<UINT8>(face);
            ++quadCounts[face];
            if (face != kUnalignedFace) {
                faces[layer][face].minPlane = (std::min)(faces[layer][face].minPlane, low);
                faces[layer][face].maxPlane = (std::max)(faces[layer][face].maxPlane, high);
            }
        }
        UINT cursor[kFaceCount];
        UINT next = layerStart;
        for (UINT face = 0; face < kFaceCount; ++face) {
            faces[layer][face].start = next;
            faces[layer][face].count = quadCounts[face] * 6;
            cursor[face] = next;
            next += quadCounts[face] * 6;
        }
        for (UINT q = 0; q < quads; ++q) {
            std::memcpy(ordered + cursor[classes[q]], source + q * 6, 6 * sizeof(UINT));
            cursor[classes[q]] += 6;
        }
        layerStart += count;
    }
}

struct TerrainIndirectCommand {
    D3D12_VERTEX_BUFFER_VIEW vertexView;
    D3D12_INDEX_BUFFER_VIEW indexView;
    UINT constants[kDrawConstantCount];
    D3D12_DRAW_INDEXED_ARGUMENTS draw;
};
static_assert(sizeof(TerrainIndirectCommand) == 72);

struct RetiredResource {
    UINT64 fenceValue;
    ID3D12Resource* resource;
};

struct RetiredAllocation {
    UINT64 fenceValue;
    ArenaPage* page;
    UINT64 offset;
    UINT64 bytes;
};

struct FrameSlot {
    ID3D12CommandAllocator* upload;
    ID3D12CommandAllocator* opaque;
    ID3D12CommandAllocator* cutout;
    ID3D12CommandAllocator* extension;
    ID3D12CommandAllocator* finish;
    ID3D12CommandAllocator* shadow;
    ID3D12CommandAllocator* translucent;
    // Direct bridge: state hand-offs before and after a submission that GL shares images with.
    ID3D12CommandAllocator* bridgeBegin;
    ID3D12CommandAllocator* bridgeEnd;
    ID3D12CommandAllocator* graph; // terrain-depth snapshot for the world graph
    ID3D12Resource* uploadBuffer;
    uint8_t* uploadMapped;
    ID3D12Resource* passConstants;
    uint8_t* passConstantsMapped;
    UINT64 uploadCapacity;
    UINT64 uploadOffset;
    UINT64 opaqueIndirectOffset;
    UINT64 cutoutIndirectOffset;
    UINT opaqueIndirectCount;
    UINT cutoutIndirectCount;
    bool indirectReady;
    bool timestampValid;
    UINT drawCount;
    UINT64 fenceValue;
};

struct ExtensionPass {
    std::string source;
    ID3D12PipelineState* pipeline;
    bool hdr;
    // World graph only (see "World graph" below); terrain passes keep the single chain output.
    bool compute = false;
    UINT groupX = 8, groupY = 8;
    int outputs[4] = {-1, -1, -1, -1}; // -1 the chain color, 0..7 a pack buffer
    UINT outputCount = 1;
    bool writesColor = true;
    bool readsDepth = false; // a stage binds t1 (reflection)
};

// World graph: up to eight pack buffers with their own format and scale, optional previous-frame
// history and per-frame clearing, written by graphics passes (up to four render targets) or compute
// passes, plus an optional terrain-only depth snapshot. Declared by "// direct:" directives in the
// world pass sources; a pass without directives keeps the original chain contract exactly.
constexpr UINT kPackBuffers = 8;
constexpr UINT kMaxWorldPasses = 16;
constexpr UINT kGraphSrvs = 20;          // t0..t19
constexpr UINT kGraphUavs = 8;           // u0..u7
constexpr UINT kGraphTable = kGraphSrvs + kGraphUavs;
constexpr UINT kGraphRootConstants = 36; // b1: DirectTarget + DirectBufferSize[8]
constexpr D3D12_RESOURCE_STATES kGraphRead =
        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE | D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;

struct PackBufferSpec {
    bool declared = false;
    DXGI_FORMAT format = DXGI_FORMAT_UNKNOWN;
    float scale = 1.0f;
    bool history = false;
    bool clear = false;
    bool operator==(const PackBufferSpec& o) const {
        return declared == o.declared && format == o.format && scale == o.scale && history == o.history && clear == o.clear;
    }
};

struct WorldGraph {
    PackBufferSpec specs[kPackBuffers];
    ID3D12Resource* buffers[kPackBuffers][2] = {};
    UINT width[kPackBuffers] = {}, height[kPackBuffers] = {};
    bool uav[kPackBuffers] = {};
    bool terrainDepth = false;
    UINT parity = 0;
    ID3D12Resource* terrainDepthSnapshot = nullptr;
    ID3D12RootSignature* rootSignature = nullptr;
    ID3D12DescriptorHeap* srvHeap = nullptr; // shader-visible; one table per pass per frame slot
    ID3D12DescriptorHeap* rtvHeap = nullptr; // two per buffer
    UINT srvIncrement = 0, rtvIncrement = 0;
    ID3D12Resource* constants[kFramesInFlight] = {};
    uint8_t* constantsMapped[kFramesInFlight] = {};
    bool needsInitialClear = false;
    // A slot's shader-visible tables remain immutable until its fence completes.
    // Zero means missing. The other values encode the depth source and history parity.
    std::array<UINT8, kFramesInFlight> descriptorKeys{};
    ID3D12Resource* backendColor = nullptr; // owned by extensionTargets
    UINT64 backendColorFence = 0;
};

enum class PassRole { ClearOnly, Opaque, Cutout };

// Thread persistente que grava uma command list enquanto a thread de render grava outra.
struct RecordWorker {
    std::thread thread;
    std::mutex mutex;
    std::condition_variable condition;
    // mutex protects every cross-thread field below, including the published result.
    FrameSlot* slot;
    bool pending;
    bool stop;
    bool result;
};

struct InteropRenderer {
    UINT width;
    UINT height;
    // An isolated D3D12-only replay never creates a D3D11On12 device or shares a surface.
    bool phase0Replay;
    // DX12 alone: created without D3D11On12 or any OpenGL sharing (g_openGlBridgeRequested was false).
    bool nativeOnly;
    ID3D12PipelineState* phase0Gui;
    ID3D12QueryHeap* phase0Queries;
    ID3D12Resource* phase0Times;
    UINT64 lastSignaledValue;
    UINT64 lastQueuedGlDoneValue;
    ID3D12Device* device;
    ID3D12CommandQueue* queue;
    ID3D12Fence* fence;
    ID3D12Fence* glDoneFence;
    HANDLE fenceEvent;
    HANDLE watchdogEvent;
    HANDLE sharedFenceHandle;
    HANDLE sharedGlDoneFenceHandle;
    ID3D12Resource* directMemoryProbe;
    HANDLE directMemoryProbeHandle;
    std::mutex watchdogMutex;
    std::condition_variable watchdogCondition;
    std::thread watchdogThread;
    UINT64 watchedFenceValue;
    bool stopWatchdog;
    std::atomic<bool> gpuSyncFault;
    std::string adapterName;
    UINT featureFlags;
    ID3D12Device1* device1;
    ID3D12PipelineLibrary* pipelineLibrary;
    // Disk cache root (empty = disabled). The library blob must outlive pipelineLibrary.
    std::wstring cacheDirectory;
    std::vector<uint8_t> pipelineLibraryBlob;
    bool pipelineLibraryDirty;
    // D3D11On12 só faz a ponte para o WGL: uma cópia por frame para a textura importada.
    ID3D11Device* d3d11Device;
    ID3D11DeviceContext* d3d11Context;
    ID3D11On12Device* d3d11On12;
    ID3D11Texture2D* interopTexture;
    ID3D11Texture2D* wrappedColor;
    bool colorAlias;
    bool colorAcquired;
    ID3D11Texture2D* interopDepth;
    ID3D11Resource* wrappedDepth;
    // Depth bridge: an R32F D3D12 image registered with WGL beside the aliased color. It replaces the
    // D3D11 depth copies (terrain export, translucent and world import) with D3D12 copies or direct
    // sampling; ownership still moves through D3D11On12, whose WGL lock transfers the image.
    ID3D12Resource* depthBridge;
    ID3D11Resource* wrappedDepthBridge;
    bool depthBridgeAcquired;
    // World output (hybrid): the last world pass draws here and OpenGL presents this image, so the graph needs no
    // full-screen copy into colorTarget, which the passes read as the scene. Wrapped like colorTarget; optional.
    ID3D12Resource* worldOutput;
    ID3D11Resource* wrappedWorldOutput;
    ID3D12DescriptorHeap* worldOutputRtv;
    bool worldOutputAcquired;
    bool worldOutputShared; // registered with WGL by Java
    bool worldOutputUsed;   // the last world frame drew into worldOutput
    bool directBridge;
    // DX12 alone: the backend offers its scene color (bottom-up rows) before a world frame, and the last pass may draw
    // straight into it through a row-flipped variant (buildFlippedWorldPass), instead of the backend importing the
    // pass output with a full-screen copy. offeredScene is valid for the next world frame only.
    ID3D12Resource* offeredScene;
    D3D12_RESOURCE_STATES offeredSceneState;
    ID3D12DescriptorHeap* sceneRtvHeap;
    ID3D12PipelineState* flippedWorldPass;
    UINT flippedWidth, flippedHeight;
    bool flippedTried;
    bool lastWorldWroteScene;
    UINT64 sceneWrittenFence;
    std::string flippedStatus;
    // DX12 alone: the world passes may read the backend's scene depth in place, through variants whose depth Load
    // mirrors the row (buildSceneDepthPasses). offeredDepth is valid for the next world frame only.
    ID3D12Resource* offeredDepth;
    std::vector<ID3D12PipelineState*> sceneDepthPasses; // one per world pass; null: no depth read, keeps its pipeline
    bool sceneDepthFlipsLast; // the last variant is also row-flipped: it draws into offeredScene
    bool sceneDepthTried, sceneDepthReady, sceneDepthIntoScene;
    UINT sceneDepthWidth, sceneDepthHeight;
    std::string sceneDepthStatus;

    ID3D12GraphicsCommandList* bridgeBeginList;
    ID3D12GraphicsCommandList* bridgeEndList;
    ID3D12GraphicsCommandList* graphList;
    ID3D12Resource* lightmap;
    std::vector<jlong> visibleKeys;
    std::vector<jlong> incomingVisibleKeys;
    double sortedCamera[3];
    float sortedMatrix[16];
    float sortedDistance;
    bool sortedExact;
    UINT sortedCullingState;
    bool visibleOrderValid;
    UINT visibleOpaqueDraws;   // submitted opaque ranges (face runs), not sections
    UINT visibleCutoutDraws;
    // Value-initialized false: culling is on unless Java disables it (Compatibility profile).
    bool faceCullingDisabled;
    bool shadowCullingDisabled;
    UINT shadowCulledCount; // sections in range skipped by shadow-caster culling, last shadow pass
    UINT64 visibleCulledLayerIndices;   // all opaque/cutout indices of the visible sections
    UINT64 submittedCulledLayerIndices; // of those, the ones actually submitted
    std::unordered_set<jlong> shadowKeys;
    bool useShadowKeys;
    bool useVisibleKeys;
    bool exactVisibleCoverage;
    // Pipeline de terreno D3D12 nativo.
    ID3D12Resource* colorTarget;
    ID3D12Resource* depthTarget;
    ID3D12DescriptorHeap* rtvHeap;
    ID3D12DescriptorHeap* dsvHeap;
    ID3D12DescriptorHeap* srvHeap;
    UINT srvIncrement;
    ID3D12RootSignature* rootSignature;
    ID3D12CommandSignature* terrainCommandSignature;
    ID3D12RootSignature* extensionRootSignature;
    ID3D12PipelineState* opaquePipeline;
    ID3D12PipelineState* cutoutPipeline;
    ID3D12PipelineState* packTerrainPipelines[4];
    // The same pack programs without Direct's built-in terrain effects (DIRECT_LEAN). Selected per frame
    // only while those effects cannot change a pixel, so the image is identical and the shader lighter.
    ID3D12PipelineState* packLeanPipelines[4];
    bool packLeanOpaque, packLeanTranslucent;
    ID3DBlob* standardVertexCode;
    bool packChangesVertices;
    float packOptions[kPackOptionCount];
    bool packSceneInputs, packShadows;
    // Full and lean geometry shaders may have different shadow-map bindings.
    bool packReadsShadow[2][3];
    ID3D12PipelineState* fastOpaquePipeline;
    ID3D12PipelineState* fastCutoutPipeline;
    // Mirrored-winding variants for terrain drawn into the backend's scene (nativeOnly): [0] opaque, [1] cutout,
    // [2] fast opaque, [3] fast cutout; packFlipped[variant][entry] for the pack programs (full, lean x opaque, cutout).
    ID3D12PipelineState* flippedPipelines[4];
    ID3D12PipelineState* packFlipped[2][2];
    ID3D12PipelineState* packFlippedTranslucent[2]; // full, lean
    // Offered by the backend for this frame (directOfferTerrainScene) and used while recording it.
    bool intoScene;
    ID3D12DescriptorHeap* sceneTargetRtv;
    ID3D12DescriptorHeap* sceneTargetDsv;
    UINT64 sceneTerrainFence; // frame value whose opaque terrain was drawn into the backend's scene
    UINT64 sceneTranslucentFence;
    bool terrainEffectsActive;
    std::vector<ExtensionPass> extensionPasses;
    std::vector<ExtensionPass> worldPasses;
    WorldGraph graph;
    ID3D12DescriptorHeap* extensionRtvHeap;
    ID3D12DescriptorHeap* extensionSrvHeap;
    UINT extensionSrvIncrement;
    UINT extensionRtvIncrement;
    ID3D12Resource* extensionTargets[kPassTargets];
    FrameSlot slots[kFramesInFlight];
    UINT slotIndex;
    ID3D12GraphicsCommandList* uploadList;
    ID3D12GraphicsCommandList* opaqueList;
    ID3D12GraphicsCommandList* cutoutList;
    ID3D12GraphicsCommandList* extensionList;
    ID3D12GraphicsCommandList* finishList;
    ID3D12QueryHeap* timestampHeap;
    ID3D12Resource* timestampReadback;
    UINT64 timestampFrequency;
    bool profiling;
    // World post: {before scene import, passes start, passes end} per frame slot.
    ID3D12QueryHeap* worldTimestampHeap;
    ID3D12Resource* worldTimestampReadback;
    bool worldTimestampValid[kWorldTimers];
    UINT64 worldTimestampFence[kWorldTimers];
    UINT worldTimerNext;
    float geometrySettings[10];
    float geometryConstants[kGeometryConstantCount];
    float materialSettings[4];
    float cameraOffset[3];
    ID3D12Resource* shadowMap;
    ID3D12DescriptorHeap* shadowDsv;
    UINT shadowSize;
    ID3D12PipelineState* shadowPipeline;
    ID3D12PipelineState* translucentPipeline;
    ID3D12GraphicsCommandList* shadowList;
    ID3D12GraphicsCommandList* translucentList;
    ID3D12Resource* sceneColor;
    ID3D12Resource* sceneDepth;
    bool shadowRecorded;
    UINT shadowDrawCount;

    // Set when a section upload did not fit the arena. Not an error: the section stays on vanilla rendering.
    bool arenaRejected;
    bool uploadOpen;
    // Render/JNI-thread-owned upload bookkeeping. RecordWorker only records command lists
    // from the immutable visible-section snapshot and must never mutate these containers.
    std::vector<D3D12_RESOURCE_BARRIER> uploadBarriers;
    std::vector<ArenaPage*> uploadPages;
    std::vector<ID3D12Resource*> pendingRetire;
    std::vector<RetiredAllocation> pendingRetireAllocations;
    std::deque<RetiredResource> retired;
    std::deque<RetiredAllocation> retiredAllocations;
    std::vector<ArenaPage*> arenaPages;
    UINT64 terrainArenaBytes;
    UINT64 terrainArenaPageBytes;
    UINT64 maxTerrainArenaBytes;
    ID3D12Resource* atlas;
    UINT atlasIndex;
    UINT nextAtlasSlot;
    std::vector<VisibleSection> visible;
    struct TransparentSection {
        const TerrainSection* section;
        double distanceSquared;
    };
    std::vector<TransparentSection> transparentSections;
    bool transparentSectionsSorted;
    std::vector<double> transparentDistances;
    UINT64 translucentIndexBytes;
    float viewProjection[28];
    RecordWorker worker;
    bool workerRunning;
    std::unordered_map<jlong, TerrainSection*> sections;
    std::unordered_map<jlong, size_t> sectionIndices;
    std::vector<TerrainSection*> sectionList;
};

bool recordTerrainList(InteropRenderer* renderer, ID3D12CommandAllocator* allocator,
        ID3D12GraphicsCommandList* list, PassRole role);
void releaseGraphBuffers(InteropRenderer* r);
void releaseGraph(InteropRenderer* r);
void resetFlippedWorldPass(InteropRenderer* r);
void releaseSceneDepthPasses(InteropRenderer* r);
bool allocateGraphBuffers(InteropRenderer* r, std::string& error);

InteropRenderer* g_interopRenderer;

void throwJava(JNIEnv* env, const char* message) {
    if (env->ExceptionCheck()) {
        return;
    }
    jclass exceptionClass = env->FindClass("java/lang/IllegalStateException");
    if (exceptionClass != nullptr) {
        env->ThrowNew(exceptionClass, message);
    }
}

template <typename T>
void release(T*& object) {
    if (object != nullptr) {
        object->Release();
        object = nullptr;
    }
}

void closeHandle(HANDLE& handle) {
    if (handle != nullptr) {
        CloseHandle(handle);
        handle = nullptr;
    }
}

// Nothing reads this renderer's images through OpenGL: no D3D11On12 device exists, or DX12 alone presents.
inline bool backendOwnsImages(const InteropRenderer* r) { return r->nativeOnly || g_backendOnly; }

void releaseColorInterop(InteropRenderer* r){
    if(r->colorAcquired&&r->d3d11On12){
        ID3D11Resource* color=r->wrappedColor;r->d3d11On12->ReleaseWrappedResources(&color,1);
        r->d3d11Context->Flush();r->colorAcquired=false;
    }
}

void inspectAdapter(InteropRenderer* renderer) {
    renderer->adapterName = "unknown";
    renderer->featureFlags = renderer->pipelineLibrary != nullptr ? 8u : 0u;
    IDXGIFactory1* factory = nullptr;
    if (SUCCEEDED(CreateDXGIFactory1(IID_PPV_ARGS(&factory)))) {
        const LUID deviceLuid = renderer->device->GetAdapterLuid();
        for (UINT index = 0;; ++index) {
            IDXGIAdapter1* adapter = nullptr;
            if (factory->EnumAdapters1(index, &adapter) == DXGI_ERROR_NOT_FOUND) {
                break;
            }
            if (adapter == nullptr) {
                continue;
            }
            DXGI_ADAPTER_DESC1 description = {};
            if (SUCCEEDED(adapter->GetDesc1(&description))
                    && description.AdapterLuid.HighPart == deviceLuid.HighPart
                    && description.AdapterLuid.LowPart == deviceLuid.LowPart) {
                char name[256] = {};
                WideCharToMultiByte(CP_UTF8, 0, description.Description, -1, name,
                        static_cast<int>(sizeof(name)), nullptr, nullptr);
                renderer->adapterName = name;
                if ((description.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) == 0) {
                    renderer->featureFlags |= 1u;
                }
                adapter->Release();
                break;
            }
            adapter->Release();
        }
        factory->Release();
    }

    D3D12_FEATURE_DATA_D3D12_OPTIONS options = {};
    if (SUCCEEDED(renderer->device->CheckFeatureSupport(D3D12_FEATURE_D3D12_OPTIONS,
            &options, sizeof(options))) && options.ResourceBindingTier >= D3D12_RESOURCE_BINDING_TIER_2) {
        renderer->featureFlags |= 2u;
    }
    // Render passes are not used: opaque and cutout are recorded into separate command lists for
    // parallel recording, and a render pass may not span command lists.
}

// Creates a usable timeline fence. Exporting a Win32 handle is optional: if it fails,
// the local fence remains valid for CPU synchronization, but GPU semaphore interop is unavailable.
bool createFenceWithOptionalSharedHandle(ID3D12Device* device, ID3D12Fence** fence,
        HANDLE* sharedHandle, bool* sharedHandleAvailable) {
    *fence = nullptr;
    *sharedHandle = nullptr;
    *sharedHandleAvailable = false;

    HRESULT result = device->CreateFence(0, D3D12_FENCE_FLAG_SHARED, IID_PPV_ARGS(fence));
    if (FAILED(result)) {
        // Some drivers can create a local timeline fence even when a shareable fence is unsupported.
        result = device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(fence));
        return SUCCEEDED(result);
    }

    result = device->CreateSharedHandle(*fence, nullptr, GENERIC_ALL, nullptr, sharedHandle);
    if (FAILED(result)) {
        *sharedHandle = nullptr;
        OutputDebugStringA("Direct: shared fence handle export failed; retaining the local fence for CPU-sync fallback.\n");
        return true;
    }

    *sharedHandleAvailable = true;
    return true;
}

// Espera com timeout; timeout e device removal são propagados ao Java para voltar ao vanilla.
bool waitFence(InteropRenderer* renderer, ID3D12Fence* fence, UINT64 value) {
    UINT64 completed = fence->GetCompletedValue();
    if (completed == kFenceError) {
        return false;
    }
    if (value == 0 || completed >= value) {
        return true;
    }
    if (FAILED(fence->SetEventOnCompletion(value, renderer->fenceEvent))) {
        return false;
    }
    if (WaitForSingleObject(renderer->fenceEvent, kFenceWaitTimeoutMs) != WAIT_OBJECT_0) {
        renderer->gpuSyncFault.store(true);
        return false;
    }
    completed = fence->GetCompletedValue();
    return completed != kFenceError && completed >= value;
}

// GL polls this fence before sampling the shared output; a timeout never fabricates completion.
void fenceWatchdog(InteropRenderer* renderer) {
    std::unique_lock<std::mutex> lock(renderer->watchdogMutex);
    for (;;) {
        renderer->watchdogCondition.wait(lock, [renderer] {
            return renderer->stopWatchdog || renderer->watchedFenceValue != 0;
        });
        if (renderer->stopWatchdog) {
            return;
        }
        const UINT64 target = renderer->watchedFenceValue;
        const auto deadline = std::chrono::steady_clock::now()
                + std::chrono::milliseconds(kFenceWaitTimeoutMs);
        lock.unlock();

        bool completed = false;
        bool failed = FAILED(renderer->fence->SetEventOnCompletion(target, renderer->watchdogEvent));
        while (!failed) {
            const UINT64 value = renderer->fence->GetCompletedValue();
            if (value == kFenceError) {
                failed = true;
                break;
            }
            if (value >= target) {
                completed = true;
                break;
            }
            const auto now = std::chrono::steady_clock::now();
            if (now >= deadline) {
                break;
            }
            const auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now);
            if (WaitForSingleObject(renderer->watchdogEvent,
                    static_cast<DWORD>(remaining.count()) + 1) == WAIT_FAILED) {
                failed = true;
                break;
            }
            std::lock_guard<std::mutex> stopCheck(renderer->watchdogMutex);
            if (renderer->stopWatchdog) {
                return;
            }
        }

        lock.lock();
        if (renderer->stopWatchdog) {
            return;
        }
        if (!completed) {
            renderer->gpuSyncFault.store(true);
            OutputDebugStringA("Direct: D3D12 interop fence missed its deadline; "
                    "the current frame will be discarded and vanilla rendering restored.\n");
        }
        if (renderer->watchedFenceValue == target) {
            renderer->watchedFenceValue = 0;
        }
    }
}

void recordWorkerLoop(InteropRenderer* renderer) {
    RecordWorker* worker = &renderer->worker;
    std::unique_lock<std::mutex> lock(worker->mutex);
    for (;;) {
        worker->condition.wait(lock, [worker] { return worker->stop || worker->pending; });
        if (worker->stop) {
            return;
        }
        FrameSlot* slot = worker->slot;
        lock.unlock();
        const bool result = recordTerrainList(renderer, slot->cutout, renderer->cutoutList,
                PassRole::Cutout);
        lock.lock();
        worker->result = result;
        worker->pending = false;
        worker->condition.notify_all();
    }
}

void stopRecordWorker(InteropRenderer* renderer) {
    if (!renderer->workerRunning) {
        return;
    }
    {
        std::lock_guard<std::mutex> lock(renderer->worker.mutex);
        renderer->worker.stop = true;
    }
    renderer->worker.condition.notify_all();
    renderer->worker.thread.join();
    renderer->workerRunning = false;
}

D3D12_RESOURCE_BARRIER transition(ID3D12Resource* resource, D3D12_RESOURCE_STATES before,
        D3D12_RESOURCE_STATES after) {
    D3D12_RESOURCE_BARRIER barrier = {};
    barrier.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    barrier.Transition.pResource = resource;
    barrier.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    barrier.Transition.StateBefore = before;
    barrier.Transition.StateAfter = after;
    return barrier;
}

D3D12_RESOURCE_DESC bufferDescription(UINT64 bytes) {
    D3D12_RESOURCE_DESC description = {};
    description.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    description.Width = bytes;
    description.Height = 1;
    description.DepthOrArraySize = 1;
    description.MipLevels = 1;
    description.SampleDesc.Count = 1;
    description.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    return description;
}

bool createBuffer(InteropRenderer* renderer, D3D12_HEAP_TYPE heapType, UINT64 bytes,
        D3D12_RESOURCE_STATES state, ID3D12Resource** buffer) {
    D3D12_HEAP_PROPERTIES heap = {};
    heap.Type = heapType;
    const D3D12_RESOURCE_DESC description = bufferDescription(bytes);
    return SUCCEEDED(renderer->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &description,
            state, nullptr, IID_PPV_ARGS(buffer)));
}
UINT64 alignUp(UINT64 value, UINT64 alignment) {
    return (value + alignment - 1) & ~(alignment - 1);
}

bool tryAllocateArenaRange(ArenaPage* page, UINT64 bytes, UINT64* offset) {
    for (auto it = page->freeRanges.begin(); it != page->freeRanges.end(); ++it) {
        const UINT64 rangeStart = it->first;
        const UINT64 rangeBytes = it->second;
        const UINT64 alignedStart = alignUp(rangeStart, 256);
        const UINT64 prefixBytes = alignedStart - rangeStart;
        if (prefixBytes > rangeBytes || bytes > rangeBytes - prefixBytes) {
            continue;
        }
        const UINT64 suffixStart = alignedStart + bytes;
        const UINT64 suffixBytes = rangeBytes - prefixBytes - bytes;
        page->freeRanges.erase(it);
        if (prefixBytes != 0) {
            page->freeRanges.emplace(rangeStart, prefixBytes);
        }
        if (suffixBytes != 0) {
            page->freeRanges.emplace(suffixStart, suffixBytes);
        }
        *offset = alignedStart;
        return true;
    }
    return false;
}

// Dry run of allocateArenaRange: whether a section of this size would fit right now.
bool arenaCanFit(const InteropRenderer* renderer, UINT64 requestedBytes) {
    if (requestedBytes == 0 || requestedBytes > (std::numeric_limits<UINT64>::max() - 255)) return false;
    const UINT64 bytes = alignUp(requestedBytes, 256);
    for (const ArenaPage* page : renderer->arenaPages) {
        for (const auto& range : page->freeRanges) {
            const UINT64 aligned = alignUp(range.first, 256);
            const UINT64 prefix = aligned - range.first;
            if (prefix <= range.second && bytes <= range.second - prefix) return true;
        }
    }
    const UINT64 pageBytes = (std::max)(renderer->terrainArenaPageBytes, alignUp(bytes, 64 * 1024));
    return pageBytes <= renderer->maxTerrainArenaBytes
            && renderer->terrainArenaBytes <= renderer->maxTerrainArenaBytes - pageBytes;
}

bool allocateArenaRange(InteropRenderer* renderer, UINT64 requestedBytes, ArenaPage** pageOut,
        UINT64* offsetOut, UINT64* allocationBytesOut) {
    if (requestedBytes == 0 || requestedBytes > (std::numeric_limits<UINT64>::max() - 255)) {
        return false;
    }
    const UINT64 allocationBytes = alignUp(requestedBytes, 256);
    for (ArenaPage* page : renderer->arenaPages) {
        if (tryAllocateArenaRange(page, allocationBytes, offsetOut)) {
            *pageOut = page;
            *allocationBytesOut = allocationBytes;
            return true;
        }
    }

    const UINT64 pageBytes = (std::max)(renderer->terrainArenaPageBytes,
            alignUp(allocationBytes, 64 * 1024));
    if (pageBytes > renderer->maxTerrainArenaBytes
            || renderer->terrainArenaBytes > renderer->maxTerrainArenaBytes - pageBytes) {
        return false;
    }

    ArenaPage* page = new ArenaPage{};
    page->capacity = pageBytes;
    page->state = D3D12_RESOURCE_STATE_COMMON;
    if (!createBuffer(renderer, D3D12_HEAP_TYPE_DEFAULT, pageBytes, D3D12_RESOURCE_STATE_COMMON,
            &page->resource)) {
        delete page;
        return false;
    }
    page->freeRanges.emplace(0, pageBytes);
    renderer->arenaPages.push_back(page);
    renderer->terrainArenaBytes += pageBytes;
    if (!tryAllocateArenaRange(page, allocationBytes, offsetOut)) {
        return false;
    }
    *pageOut = page;
    *allocationBytesOut = allocationBytes;
    return true;
}

void freeArenaRange(ArenaPage* page, UINT64 offset, UINT64 bytes) {
    if (page == nullptr || bytes == 0) {
        return;
    }
    auto next = page->freeRanges.lower_bound(offset);
    if (next != page->freeRanges.begin()) {
        auto previous = std::prev(next);
        if (previous->first + previous->second == offset) {
            offset = previous->first;
            bytes += previous->second;
            page->freeRanges.erase(previous);
        }
    }
    next = page->freeRanges.lower_bound(offset);
    if (next != page->freeRanges.end() && offset + bytes == next->first) {
        bytes += next->second;
        page->freeRanges.erase(next);
    }
    page->freeRanges.emplace(offset, bytes);
}


// Recursos só são liberados depois que o frame que os submete por último termina na GPU.
void retire(InteropRenderer* renderer, ID3D12Resource* resource) {
    if (resource != nullptr) {
        renderer->pendingRetire.push_back(resource);
    }
}

void releaseCompleted(InteropRenderer* renderer) {
    const UINT64 completed = renderer->fence->GetCompletedValue();
    while (!renderer->retired.empty() && completed != kFenceError
            && renderer->retired.front().fenceValue <= completed) {
        renderer->retired.front().resource->Release();
        renderer->retired.pop_front();
    }
    while (!renderer->retiredAllocations.empty() && completed != kFenceError
            && renderer->retiredAllocations.front().fenceValue <= completed) {
        const RetiredAllocation allocation = renderer->retiredAllocations.front();
        freeArenaRange(allocation.page, allocation.offset, allocation.bytes);
        renderer->retiredAllocations.pop_front();
    }
}

bool currentFrameSlotReady(InteropRenderer* renderer, JNIEnv* env, bool* ready) {
    if (renderer->uploadOpen) {
        *ready = true;
        return true;
    }
    const UINT64 completed = renderer->fence->GetCompletedValue();
    if (completed == kFenceError) {
        throwJava(env, "DX12 device was removed while checking the current frame slot.");
        return false;
    }
    const UINT64 required = renderer->slots[renderer->slotIndex].fenceValue;
    *ready = required <= completed;
    if (!*ready && backendOwnsImages(renderer)) {
        // World and translucent passes consume slots too. Wait only for the
        // allocator being reused so that a busy GPU cannot drop a pack stage.
        if (!waitFence(renderer, renderer->fence, required)) {
            throwJava(env, "DX12 terrain frame slot timed out.");
            return false;
        }
        *ready = true;
    }
    return true;
}

// The terrain SRV table is shared by all in-flight terrain submissions.
bool waitForTerrainBindings(InteropRenderer* renderer, JNIEnv* env) {
    if (waitFence(renderer, renderer->fence, renderer->lastSignaledValue)) return true;
    throwJava(env, "DX12 terrain bindings are still in flight.");
    return false;
}

void releaseAllRetired(InteropRenderer* renderer) {
    for (RetiredResource& entry : renderer->retired) {
        entry.resource->Release();
    }
    renderer->retired.clear();
    for (ID3D12Resource* resource : renderer->pendingRetire) {
        resource->Release();
    }
    renderer->pendingRetire.clear();
    renderer->retiredAllocations.clear();
    renderer->pendingRetireAllocations.clear();
}

// Abre (uma vez por frame) a lista de upload usando o alocador do slot do próximo frame.
bool ensureUploadOpen(InteropRenderer* renderer) {
    if (renderer->uploadOpen) {
        return true;
    }
    FrameSlot& slot = renderer->slots[renderer->slotIndex];
    // Java polls the frame slot before queuing uploads. Never block the render thread here:
    // if a caller misses that readiness check, defer the upload instead of waiting on an event.
    const UINT64 completed = renderer->fence->GetCompletedValue();
    if (completed == kFenceError) {
        renderer->gpuSyncFault.store(true);
        return false;
    }
    if (slot.fenceValue > completed
            || FAILED(slot.upload->Reset())
            || FAILED(renderer->uploadList->Reset(slot.upload, nullptr))) {
        return false;
    }
    slot.uploadOffset = 0;
    renderer->uploadOpen = true;
    return true;
}

// Reserve mapped memory without opening a COPY command list. Translucent indices
// are read directly from this ring by the draw, not copied to a default heap.
bool reserveMappedRange(FrameSlot& slot, UINT64 bytes, UINT64 alignment, UINT64* offsetOut) {
    const UINT64 offset = alignUp(slot.uploadOffset, alignment);
    if (offset > slot.uploadCapacity || bytes > slot.uploadCapacity - offset) {
        return false;
    }
    slot.uploadOffset = offset + bytes;
    *offsetOut = offset;
    return true;
}

bool reserveUploadRange(InteropRenderer* renderer, UINT64 bytes, UINT64 alignment, UINT64* offsetOut) {
    if (!ensureUploadOpen(renderer)) return false;
    return reserveMappedRange(renderer->slots[renderer->slotIndex],bytes,alignment,offsetOut);
}

void deleteSection(TerrainSection* section) {
    delete section;
}

void retireSection(InteropRenderer* renderer, TerrainSection* section) {
    if (section->page != nullptr && section->allocationSize != 0) {
        // A fence value of 0 would be reclaimed by the next releaseCompleted() while the GPU may
        // still be reading this range. Tie the range to the last submitted frame instead.
        renderer->pendingRetireAllocations.push_back(
                {renderer->lastSignaledValue, section->page, section->allocationOffset, section->allocationSize});
    }
    section->page = nullptr;
    delete section;
}

void clearVisibleSections(InteropRenderer* renderer) {
    renderer->visibleOrderValid = false;
    renderer->visible.clear();
    renderer->transparentSectionsSorted = false;
    renderer->visibleOpaqueDraws = 0;
    renderer->visibleCutoutDraws = 0;
    renderer->visibleCulledLayerIndices = 0;
    renderer->submittedCulledLayerIndices = 0;
    renderer->translucentIndexBytes = 0;
}

void retireTerrainSections(InteropRenderer* renderer) {
    clearVisibleSections(renderer);
    for (auto& entry : renderer->sections) {
        retireSection(renderer, entry.second);
    }
    renderer->sections.clear();
    renderer->sectionIndices.clear();
    renderer->sectionList.clear();
}

void releaseExtensionResources(InteropRenderer* renderer) {
    renderer->graph.descriptorKeys.fill(0);
    renderer->graph.backendColor = nullptr;
    for (ID3D12Resource*& target : renderer->extensionTargets) {
        release(target);
    }
    release(renderer->extensionSrvHeap);
    release(renderer->extensionRtvHeap);
    renderer->extensionSrvIncrement = 0;
}

bool createExtensionResources(InteropRenderer* renderer, JNIEnv* env, bool force = false);

void releaseSizeResources(InteropRenderer* renderer) {
    releaseColorInterop(renderer);
    if (renderer->depthBridgeAcquired && renderer->d3d11On12) {
        renderer->d3d11On12->ReleaseWrappedResources(&renderer->wrappedDepthBridge, 1);
        renderer->depthBridgeAcquired = false;
    }
    release(renderer->wrappedDepthBridge);
    release(renderer->depthBridge);
    if (renderer->worldOutputAcquired && renderer->d3d11On12) {
        renderer->d3d11On12->ReleaseWrappedResources(&renderer->wrappedWorldOutput, 1);
        renderer->worldOutputAcquired = false;
    }
    release(renderer->wrappedWorldOutput);
    release(renderer->worldOutput);
    release(renderer->worldOutputRtv);
    renderer->worldOutputShared = renderer->worldOutputUsed = false;
    renderer->directBridge = false;
    releaseGraphBuffers(renderer);
    release(renderer->wrappedColor);
    release(renderer->wrappedDepth);
    if (renderer->d3d11Context != nullptr) {
        renderer->d3d11Context->Flush();
    }
    releaseExtensionResources(renderer);
    release(renderer->interopDepth);
    release(renderer->depthTarget);
    release(renderer->shadowMap);release(renderer->shadowDsv);release(renderer->sceneColor);release(renderer->sceneDepth);renderer->shadowSize=0;
    if(renderer->srvHeap){
        D3D12_SHADER_RESOURCE_VIEW_DESC view={};view.ViewDimension=D3D12_SRV_DIMENSION_TEXTURE2D;view.Shader4ComponentMapping=D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;view.Texture2D.MipLevels=1;
        auto handle=renderer->srvHeap->GetCPUDescriptorHandleForHeapStart();handle.ptr+=64*renderer->srvIncrement;
        for(UINT slot=64;slot<=66;slot++){view.Format=slot==64?kColorFormat:DXGI_FORMAT_R32_FLOAT;renderer->device->CreateShaderResourceView(nullptr,&view,handle);handle.ptr+=renderer->srvIncrement;}
    }
    release(renderer->colorTarget);
    release(renderer->interopTexture);
}

bool createInteropTextures(InteropRenderer* renderer, JNIEnv* env) {
    D3D11_TEXTURE2D_DESC color = {};
    color.Width = renderer->width;
    color.Height = renderer->height;
    color.MipLevels = 1;
    color.ArraySize = 1;
    color.Format = kColorFormat;
    color.SampleDesc.Count = 1;
    color.Usage = D3D11_USAGE_DEFAULT;
    color.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
    if (FAILED(renderer->d3d11Device->CreateTexture2D(&color, nullptr, &renderer->interopTexture))) {
        throwJava(env, "DX12/OpenGL interop could not create the shared color target.");
        return false;
    }

    color.Format = DXGI_FORMAT_R32_FLOAT;
    if (FAILED(renderer->d3d11Device->CreateTexture2D(&color, nullptr, &renderer->interopDepth))) {
        throwJava(env, "Could not create the shared terrain depth image.");
        return false;
    }
    return true;
}

bool wrapInteropTargets(InteropRenderer* renderer, const D3D12_HEAP_PROPERTIES& heap, const D3D12_RESOURCE_DESC& texture, JNIEnv* env) {
    D3D11_RESOURCE_FLAGS flags = {};
    flags.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
    if (FAILED(renderer->d3d11On12->CreateWrappedResource(renderer->colorTarget, &flags,
            D3D12_RESOURCE_STATE_RENDER_TARGET, D3D12_RESOURCE_STATE_RENDER_TARGET,
            IID_PPV_ARGS(&renderer->wrappedColor)))) {
        throwJava(env, "DX12 terrain target could not be wrapped for the OpenGL bridge.");
        return false;
    }
    flags.BindFlags = D3D11_BIND_DEPTH_STENCIL;
    if (FAILED(renderer->d3d11On12->CreateWrappedResource(renderer->depthTarget, &flags,
            D3D12_RESOURCE_STATE_DEPTH_WRITE, D3D12_RESOURCE_STATE_DEPTH_WRITE,
            IID_PPV_ARGS(&renderer->wrappedDepth)))) {
        throwJava(env, "Could not wrap the terrain depth image.");
        return false;
    }
    // Optional: a failed world output keeps the copy into colorTarget.
    D3D12_DESCRIPTOR_HEAP_DESC outputRtv = {D3D12_DESCRIPTOR_HEAP_TYPE_RTV, 1, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, 0};
    if (SUCCEEDED(renderer->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &texture,
                D3D12_RESOURCE_STATE_RENDER_TARGET, nullptr, IID_PPV_ARGS(&renderer->worldOutput)))
            && SUCCEEDED(renderer->device->CreateDescriptorHeap(&outputRtv, IID_PPV_ARGS(&renderer->worldOutputRtv)))) {
        renderer->device->CreateRenderTargetView(renderer->worldOutput, nullptr,
                renderer->worldOutputRtv->GetCPUDescriptorHandleForHeapStart());
        D3D11_RESOURCE_FLAGS outputFlags = {};
        outputFlags.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
        if (FAILED(renderer->d3d11On12->CreateWrappedResource(renderer->worldOutput, &outputFlags,
                D3D12_RESOURCE_STATE_RENDER_TARGET, D3D12_RESOURCE_STATE_RENDER_TARGET, IID_PPV_ARGS(&renderer->wrappedWorldOutput)))) {
            release(renderer->worldOutputRtv);
            release(renderer->worldOutput);
        }
    } else {
        release(renderer->worldOutput);
    }
    // Optional: a failed bridge only keeps the copied depth path.
    D3D12_RESOURCE_DESC bridge = texture;
    bridge.Format = DXGI_FORMAT_R32_FLOAT;
    if (SUCCEEDED(renderer->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &bridge,
                D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&renderer->depthBridge)))) {
        flags.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
        if (FAILED(renderer->d3d11On12->CreateWrappedResource(renderer->depthBridge, &flags,
                D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COMMON, IID_PPV_ARGS(&renderer->wrappedDepthBridge)))) {
            release(renderer->depthBridge);
        }
    }
    return true;
}

// DX12 alone: the R32F scene-depth bridge the backend writes for the pack passes, as a plain D3D12 image (no wrap,
// no WGL registration). Selected at once: there is no copied-depth path without D3D11.
bool createNativeDepthBridge(InteropRenderer* renderer, const D3D12_HEAP_PROPERTIES& heap,
        const D3D12_RESOURCE_DESC& texture, JNIEnv* env) {
    D3D12_RESOURCE_DESC bridge = texture;
    bridge.Format = DXGI_FORMAT_R32_FLOAT;
    if (FAILED(renderer->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &bridge,
            D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&renderer->depthBridge)))) {
        throwJava(env, "Direct could not create the native depth bridge.");
        return false;
    }
    renderer->colorAlias = true;
    renderer->directBridge = true;
    return true;
}

bool createSizeResources(InteropRenderer* renderer, JNIEnv* env) {
    if (!renderer->phase0Replay && !renderer->nativeOnly && !createInteropTextures(renderer, env)) return false;
    D3D12_HEAP_PROPERTIES heap = {};
    heap.Type = D3D12_HEAP_TYPE_DEFAULT;
    D3D12_RESOURCE_DESC texture = {};
    texture.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    texture.Width = renderer->width;
    texture.Height = renderer->height;
    texture.DepthOrArraySize = 1;
    texture.MipLevels = 1;
    texture.Format = kColorFormat;
    texture.SampleDesc.Count = 1;
    texture.Flags = D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET;
    D3D12_CLEAR_VALUE colorClear = {};
    colorClear.Format = kColorFormat;
    std::memcpy(colorClear.Color, kClearColor, sizeof(kClearColor));
    D3D12_RESOURCE_DESC depth = texture;
    depth.Format = DXGI_FORMAT_R32_TYPELESS;
    depth.Flags = D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL;
    D3D12_CLEAR_VALUE depthClear = {};
    depthClear.Format = kDepthFormat;
    depthClear.DepthStencil.Depth = 1.0f;
    if (FAILED(renderer->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &texture,
                D3D12_RESOURCE_STATE_RENDER_TARGET, &colorClear, IID_PPV_ARGS(&renderer->colorTarget)))
            || FAILED(renderer->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &depth,
                D3D12_RESOURCE_STATE_DEPTH_WRITE, &depthClear, IID_PPV_ARGS(&renderer->depthTarget)))) {
        throwJava(env, "DX12 terrain color/depth target creation failed.");
        return false;
    }
    renderer->device->CreateRenderTargetView(renderer->colorTarget, nullptr,
            renderer->rtvHeap->GetCPUDescriptorHandleForHeapStart());
    D3D12_DEPTH_STENCIL_VIEW_DESC depthView = {};
    depthView.Format = kDepthFormat;
    depthView.ViewDimension = D3D12_DSV_DIMENSION_TEXTURE2D;
    renderer->device->CreateDepthStencilView(renderer->depthTarget, &depthView,
            renderer->dsvHeap->GetCPUDescriptorHandleForHeapStart());

    // Create*View returns void; a failed descriptor creation surfaces as device removal.
    if (FAILED(renderer->device->GetDeviceRemovedReason())) {
        throwJava(env, "DX12 terrain color/depth descriptors could not be created.");
        return false;
    }

    if (renderer->nativeOnly) {
        if (!createNativeDepthBridge(renderer, heap, texture, env)) return false;
    } else if (!renderer->phase0Replay && !wrapInteropTargets(renderer, heap, texture, env)) return false;
    if (!createExtensionResources(renderer, env)) return false;
    std::string graphError;
    if (!allocateGraphBuffers(renderer, graphError)) {
        throwJava(env, graphError.c_str());
        return false;
    }
    return true;
}

void destroyInteropRenderer(InteropRenderer* renderer) {
    if (renderer == nullptr) {
        return;
    }
    stopRecordWorker(renderer);
    // Apenas no shutdown: o Java já chamou glFinish, então o GL nunca mais sinalizará.
    // Libera uma eventual Wait() pendente na fila para não travar o teardown.
    if (renderer->glDoneFence != nullptr && renderer->lastQueuedGlDoneValue > 0) {
        const UINT64 completed = renderer->glDoneFence->GetCompletedValue();
        if (completed != kFenceError && completed < renderer->lastQueuedGlDoneValue) {
            renderer->glDoneFence->Signal(renderer->lastQueuedGlDoneValue);
        }
    }
    {
        std::lock_guard<std::mutex> lock(renderer->watchdogMutex);
        renderer->stopWatchdog = true;
    }
    renderer->watchdogCondition.notify_all();
    if (renderer->watchdogEvent != nullptr) {
        SetEvent(renderer->watchdogEvent);
    }
    if (renderer->watchdogThread.joinable()) {
        renderer->watchdogThread.join();
    }
    if (renderer->d3d11Context != nullptr) {
        releaseColorInterop(renderer);
        renderer->d3d11Context->ClearState();
        renderer->d3d11Context->Flush();
    }
    if (renderer->queue != nullptr && renderer->fence != nullptr && renderer->fenceEvent != nullptr) {
        const UINT64 completed = renderer->fence->GetCompletedValue();
        if (completed != kFenceError) {
            const UINT64 value = (completed > renderer->lastSignaledValue
                    ? completed : renderer->lastSignaledValue) + 1;
            if (SUCCEEDED(renderer->queue->Signal(renderer->fence, value))
                    && SUCCEEDED(renderer->fence->SetEventOnCompletion(value, renderer->fenceEvent))) {
                WaitForSingleObject(renderer->fenceEvent, kFenceWaitTimeoutMs);
            }
        }
    }
    for (auto& entry : renderer->sections) {
        deleteSection(entry.second);
    }
    renderer->sections.clear();
    releaseAllRetired(renderer);
    releaseSizeResources(renderer);
    release(renderer->lightmap);
    release(renderer->atlas);
    release(renderer->extensionList);
    release(renderer->finishList);
    release(renderer->timestampHeap);
    release(renderer->timestampReadback);
    release(renderer->phase0Gui);
    release(renderer->phase0Queries);
    release(renderer->phase0Times);
    release(renderer->worldTimestampHeap);
    release(renderer->worldTimestampReadback);
    release(renderer->cutoutList);
    release(renderer->opaqueList);
    release(renderer->uploadList);
    for (FrameSlot& slot : renderer->slots) {
        if (slot.uploadBuffer != nullptr && slot.uploadMapped != nullptr) {
            const D3D12_RANGE writtenRange = {0, static_cast<SIZE_T>(slot.uploadCapacity)};
            slot.uploadBuffer->Unmap(0, &writtenRange);
            slot.uploadMapped = nullptr;
        }
        release(slot.uploadBuffer);
        if (slot.passConstants != nullptr && slot.passConstantsMapped != nullptr) {
            slot.passConstants->Unmap(0, nullptr);
            slot.passConstantsMapped = nullptr;
        }
        release(slot.passConstants);
        release(slot.extension);
        release(slot.finish);
        release(slot.cutout);
        release(slot.opaque);
        release(slot.upload);release(slot.shadow);release(slot.translucent);release(slot.bridgeBegin);release(slot.bridgeEnd);release(slot.graph);
    }
    for (ArenaPage* page : renderer->arenaPages) {
        release(page->resource);
        delete page;
    }
    renderer->arenaPages.clear();
    renderer->terrainArenaBytes = 0;
    for (ExtensionPass& pass : renderer->extensionPasses) {
        release(pass.pipeline);
    }
    renderer->extensionPasses.clear();
    for(auto& pass:renderer->worldPasses)release(pass.pipeline);
    renderer->worldPasses.clear();
    resetFlippedWorldPass(renderer);
    releaseSceneDepthPasses(renderer);
    release(renderer->sceneRtvHeap);
    releaseGraph(renderer);
    release(renderer->extensionRootSignature);
    release(renderer->terrainCommandSignature);
    release(renderer->cutoutPipeline);
    for (auto*& pipeline : renderer->packTerrainPipelines) release(pipeline);
    for (auto*& pipeline : renderer->packLeanPipelines) release(pipeline);
    release(renderer->standardVertexCode);
    release(renderer->opaquePipeline);
    release(renderer->fastOpaquePipeline);release(renderer->fastCutoutPipeline);
    for (auto*& pipeline : renderer->flippedPipelines) release(pipeline);
    for (auto& variant : renderer->packFlipped) for (auto*& pipeline : variant) release(pipeline);
    for (auto*& pipeline : renderer->packFlippedTranslucent) release(pipeline);
    release(renderer->sceneTargetRtv);release(renderer->sceneTargetDsv);
    release(renderer->shadowPipeline);release(renderer->translucentPipeline);release(renderer->shadowList);release(renderer->translucentList);release(renderer->bridgeBeginList);release(renderer->bridgeEndList);release(renderer->graphList);
    release(renderer->rootSignature);
    release(renderer->pipelineLibrary);
    release(renderer->device1);
    release(renderer->srvHeap);
    release(renderer->dsvHeap);
    release(renderer->rtvHeap);
    release(renderer->d3d11On12);
    release(renderer->d3d11Context);
    release(renderer->d3d11Device);
    closeHandle(renderer->sharedGlDoneFenceHandle);
    closeHandle(renderer->sharedFenceHandle);
    closeHandle(renderer->directMemoryProbeHandle);
    release(renderer->directMemoryProbe);
    release(renderer->glDoneFence);
    release(renderer->fence);
    release(renderer->queue);
    release(renderer->device);
    closeHandle(renderer->watchdogEvent);
    closeHandle(renderer->fenceEvent);
    delete renderer;
}

// ---- Disk cache for shader bytecode and the PSO library -------------------------------------
// Activation used to run eight optimized D3DCompile calls in series on the render thread.
constexpr uint32_t kShaderCacheMagic = 0x31435344u; // "DSC1"
constexpr UINT kTerrainCompileFlags = D3DCOMPILE_ENABLE_STRICTNESS | D3DCOMPILE_OPTIMIZATION_LEVEL3;
std::atomic<int> g_shaderCacheHits{0};
std::atomic<int> g_shadersCompiled{0};
bool g_pipelineLibraryLoaded = false;

uint64_t fnv1a(uint64_t hash, const void* data, size_t size) {
    const auto* bytes = static_cast<const uint8_t*>(data);
    for (size_t i = 0; i < size; ++i) {
        hash ^= bytes[i];
        hash *= 1099511628211ull;
    }
    return hash;
}

uint64_t fnv1a(uint64_t hash, const char* text) { return fnv1a(hash, text, std::strlen(text) + 1); }

std::wstring hex64(uint64_t value) {
    wchar_t buffer[17];
    for (int i = 15; i >= 0; --i, value >>= 4) buffer[i] = L"0123456789abcdef"[value & 15];
    buffer[16] = 0;
    return buffer;
}

bool readCacheFile(const std::wstring& path, std::vector<uint8_t>& out) {
    std::ifstream file(path, std::ios::binary | std::ios::ate);
    if (!file) return false;
    const std::streamoff size = file.tellg();
    if (size <= 0 || size > (64ll << 20)) return false;
    out.resize(static_cast<size_t>(size));
    file.seekg(0);
    return static_cast<bool>(file.read(reinterpret_cast<char*>(out.data()), size));
}

// Write-then-rename so a crash never leaves a truncated cache entry behind. Failures are ignored.
void writeCacheFile(const std::wstring& path, const void* first, size_t firstSize,
        const void* second = nullptr, size_t secondSize = 0) {
    const std::wstring temporary = path + L"." + std::to_wstring(GetCurrentThreadId()) + L".tmp";
    {
        std::ofstream file(temporary, std::ios::binary | std::ios::trunc);
        if (!file) return;
        file.write(static_cast<const char*>(first), static_cast<std::streamsize>(firstSize));
        if (second != nullptr) file.write(static_cast<const char*>(second), static_cast<std::streamsize>(secondSize));
        if (!file) { file.close(); DeleteFileW(temporary.c_str()); return; }
    }
    if (!MoveFileExW(temporary.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING)) DeleteFileW(temporary.c_str());
}

uint64_t terrainShaderSourceHash();

uint64_t shaderCacheKey(const char* entryPoint, const char* target, bool cutout, bool geometry) {
    uint64_t hash = terrainShaderSourceHash();
    hash = fnv1a(hash, entryPoint);
    hash = fnv1a(hash, target);
    const uint32_t options[] = {cutout ? 1u : 0u, geometry ? 1u : 0u, kAtlasSlots, kTerrainCompileFlags,
            static_cast<uint32_t>(D3D_COMPILER_VERSION)};
    return fnv1a(hash, options, sizeof(options));
}

bool compileShader(const char* entryPoint, const char* target, bool cutout, ID3DBlob** bytecode, bool geometry=true) {
    const D3D_SHADER_MACRO defines[] = {
        {"ATLAS_SLOTS", "64"},
        {"DIRECT_GEOMETRY",geometry?"1":"0"},
        {cutout ? "DIRECT_CUTOUT" : nullptr, "1"},
        {nullptr, nullptr}
    };
    static_assert(kAtlasSlots == 64, "ATLAS_SLOTS must match kAtlasSlots");
    ID3DBlob* errors = nullptr;
    const HRESULT result = D3DCompile(kTerrainShader, sizeof(kTerrainShader) - 1, nullptr, defines, nullptr,
            entryPoint, target, kTerrainCompileFlags, 0, bytecode, &errors);
    if (errors != nullptr) {
        OutputDebugStringA(static_cast<const char*>(errors->GetBufferPointer()));
    }
    release(errors);
    return SUCCEEDED(result);
}

uint64_t terrainShaderSourceHash() {
    static const uint64_t hash = fnv1a(14695981039346656037ull, kTerrainShader, sizeof(kTerrainShader) - 1);
    return hash;
}

// Cache entry layout: magic, payload size, payload FNV-1a, key, then the DXBC payload.
struct ShaderCacheHeader { uint32_t magic; uint32_t size; uint64_t payloadHash; uint64_t key; };

template<class Compile>
HRESULT cachedBytecode(const std::wstring& cacheDirectory, uint64_t key, ID3DBlob** bytecode,
        Compile compile, bool* hit = nullptr) {
    *bytecode = nullptr;
    if (hit) *hit = false;
    const std::wstring path = cacheDirectory.empty() ? std::wstring()
            : cacheDirectory + L"\\shaders\\" + hex64(key) + L".cso";
    std::vector<uint8_t> file;
    if (!path.empty() && readCacheFile(path, file) && file.size() > sizeof(ShaderCacheHeader)) {
        ShaderCacheHeader header;
        std::memcpy(&header, file.data(), sizeof(header));
        const uint8_t* payload = file.data() + sizeof(header);
        if (header.magic == kShaderCacheMagic && header.key == key
                && header.size == file.size() - sizeof(header)
                && header.payloadHash == fnv1a(14695981039346656037ull, payload, header.size)
                && SUCCEEDED(D3DCreateBlob(header.size, bytecode))) {
            std::memcpy((*bytecode)->GetBufferPointer(), payload, header.size);
            if (hit) *hit = true;
            return S_OK;
        }
    }
    HRESULT result = compile();
    if (FAILED(result)) return result;
    if (!path.empty()) {
        const auto size = static_cast<uint32_t>((*bytecode)->GetBufferSize());
        const ShaderCacheHeader header = {kShaderCacheMagic, size,
                fnv1a(14695981039346656037ull, (*bytecode)->GetBufferPointer(), size), key};
        writeCacheFile(path, &header, sizeof(header), (*bytecode)->GetBufferPointer(), size);
    }
    return S_OK;
}

bool compileShaderCached(const std::wstring& cacheDirectory, const char* entryPoint, const char* target,
        bool cutout, ID3DBlob** bytecode, bool geometry) {
    bool hit;
    HRESULT result = cachedBytecode(cacheDirectory, shaderCacheKey(entryPoint, target, cutout, geometry), bytecode,
            [&] { return compileShader(entryPoint, target, cutout, bytecode, geometry) ? S_OK : E_FAIL; }, &hit);
    if (FAILED(result)) return false;
    (hit ? g_shaderCacheHits : g_shadersCompiled).fetch_add(1);
    return true;
}

HRESULT compilePackStage(const InteropRenderer* renderer, const std::string& source, const D3D_SHADER_MACRO* macros,
        const char* entry, const char* profile, UINT flags, ID3DBlob** bytecode, ID3DBlob** log) {
    auto compile = [&] {
        return D3DCompile(source.data(), source.size(), nullptr, macros, nullptr, entry, profile, flags, 0, bytecode, log);
    };
    if (renderer->cacheDirectory.empty()) return compile();
    uint64_t key = fnv1a(14695981039346656037ull, "pack-dxbc-v1");
    key = fnv1a(key, source.data(), source.size());
    key = fnv1a(key, entry);
    key = fnv1a(key, profile);
    const UINT options[] = {flags, D3D_COMPILER_VERSION};
    key = fnv1a(key, options, sizeof(options));
    for (auto* macro = macros; macro && macro->Name; ++macro) {
        key = fnv1a(key, macro->Name);
        key = fnv1a(key, macro->Definition);
    }
    return cachedBytecode(renderer->cacheDirectory, key, bytecode, compile);
}

std::wstring pipelineLibraryPath(const InteropRenderer* renderer) {
    // Keyed by shader source: a changed shader never tries to load stale PSO descriptions.
    return renderer->cacheDirectory + L"\\pipelines-" + hex64(terrainShaderSourceHash()) + L".bin";
}

void loadPipelineLibrary(InteropRenderer* renderer) {
    g_pipelineLibraryLoaded = false;
    if (renderer->device1 == nullptr) return;
    if (!renderer->cacheDirectory.empty() && readCacheFile(pipelineLibraryPath(renderer), renderer->pipelineLibraryBlob)) {
        // Fails with D3D12_ERROR_DRIVER_VERSION_MISMATCH / ADAPTER_NOT_FOUND after driver changes.
        if (SUCCEEDED(renderer->device1->CreatePipelineLibrary(renderer->pipelineLibraryBlob.data(),
                renderer->pipelineLibraryBlob.size(), IID_PPV_ARGS(&renderer->pipelineLibrary)))) {
            g_pipelineLibraryLoaded = true;
            return;
        }
        renderer->pipelineLibrary = nullptr;
    }
    renderer->pipelineLibraryBlob.clear();
    renderer->pipelineLibraryBlob.shrink_to_fit();
    if (FAILED(renderer->device1->CreatePipelineLibrary(nullptr, 0, IID_PPV_ARGS(&renderer->pipelineLibrary)))) {
        renderer->pipelineLibrary = nullptr;
    }
}

void savePipelineLibrary(InteropRenderer* renderer) {
    if (!renderer->pipelineLibraryDirty || renderer->pipelineLibrary == nullptr || renderer->cacheDirectory.empty()) return;
    const SIZE_T size = renderer->pipelineLibrary->GetSerializedSize();
    if (size == 0) return;
    std::vector<uint8_t> data(size);
    if (SUCCEEDED(renderer->pipelineLibrary->Serialize(data.data(), size))) {
        writeCacheFile(pipelineLibraryPath(renderer), data.data(), data.size());
        renderer->pipelineLibraryDirty = false;
    }
}

bool createRootSignature(InteropRenderer* renderer) {
    D3D12_DESCRIPTOR_RANGE atlasRange = {};
    atlasRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    atlasRange.NumDescriptors = kAtlasSlots + 3;
    atlasRange.OffsetInDescriptorsFromTableStart = 0;
    D3D12_ROOT_PARAMETER parameters[4] = {};
    parameters[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    parameters[0].Constants.ShaderRegister = 0;
    parameters[0].Constants.Num32BitValues = 28;
    parameters[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
    parameters[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    parameters[1].Constants.ShaderRegister = 1;
    parameters[1].Constants.Num32BitValues = kDrawConstantCount;
    parameters[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
    parameters[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    parameters[2].DescriptorTable.NumDescriptorRanges = 1;
    parameters[2].DescriptorTable.pDescriptorRanges = &atlasRange;
    parameters[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
    parameters[3].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
    parameters[3].Descriptor.ShaderRegister = 2;
    parameters[3].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
    D3D12_STATIC_SAMPLER_DESC sampler = {};
    sampler.Filter = D3D12_FILTER_MIN_MAG_POINT_MIP_LINEAR;
    sampler.AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    sampler.AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    sampler.AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    sampler.ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    sampler.MaxLOD = D3D12_FLOAT32_MAX;
    sampler.ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;
    D3D12_ROOT_SIGNATURE_DESC description = {};
    description.NumParameters = ARRAYSIZE(parameters);
    description.pParameters = parameters;
    D3D12_STATIC_SAMPLER_DESC samplers[] = {sampler, sampler, sampler};
    samplers[2].ShaderRegister=2;samplers[2].Filter=D3D12_FILTER_COMPARISON_MIN_MAG_LINEAR_MIP_POINT;samplers[2].ComparisonFunc=D3D12_COMPARISON_FUNC_LESS_EQUAL;
    samplers[1].ShaderRegister = 1;
    samplers[1].Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    samplers[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_VERTEX;
    description.NumStaticSamplers = 3;
    description.pStaticSamplers = samplers;
    description.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT
            | D3D12_ROOT_SIGNATURE_FLAG_DENY_HULL_SHADER_ROOT_ACCESS
            | D3D12_ROOT_SIGNATURE_FLAG_DENY_DOMAIN_SHADER_ROOT_ACCESS
            | D3D12_ROOT_SIGNATURE_FLAG_DENY_GEOMETRY_SHADER_ROOT_ACCESS;
    ID3DBlob* serialized = nullptr;
    ID3DBlob* errors = nullptr;
    HRESULT result = D3D12SerializeRootSignature(&description, D3D_ROOT_SIGNATURE_VERSION_1,
            &serialized, &errors);
    if (SUCCEEDED(result)) {
        result = renderer->device->CreateRootSignature(0, serialized->GetBufferPointer(),
                serialized->GetBufferSize(), IID_PPV_ARGS(&renderer->rootSignature));
    }
    release(errors);
    release(serialized);
    return SUCCEEDED(result);
}

HRESULT createCachedPipeline(InteropRenderer* renderer, LPCWSTR name,
        const D3D12_GRAPHICS_PIPELINE_STATE_DESC& description, ID3D12PipelineState** pipeline) {
    if (renderer->pipelineLibrary != nullptr
            && SUCCEEDED(renderer->pipelineLibrary->LoadGraphicsPipeline(name, &description,
                    IID_PPV_ARGS(pipeline)))) {
        return S_OK;
    }
    const HRESULT result = renderer->device->CreateGraphicsPipelineState(
            &description, IID_PPV_ARGS(pipeline));
    if (SUCCEEDED(result) && renderer->pipelineLibrary != nullptr
            && SUCCEEDED(renderer->pipelineLibrary->StorePipeline(name, *pipeline))) {
        renderer->pipelineLibraryDirty = true;
    }
    return result;
}

// The eight terrain permutations are independent: compile (or load) them concurrently.
enum TerrainShader { kVs, kPsOpaque, kPsCutout, kPsShadow, kPsTranslucent, kVsFast, kPsFastOpaque, kPsFastCutout, kTerrainShaderCount };

bool compileTerrainShaders(const InteropRenderer* renderer, ID3DBlob* (&blobs)[kTerrainShaderCount]) {
    struct Job { const char* entry; const char* target; bool cutout; bool geometry; };
    static constexpr Job jobs[kTerrainShaderCount] = {
        {"vsMain", "vs_5_1", false, true}, {"psMain", "ps_5_1", false, true}, {"psMain", "ps_5_1", true, true},
        {"shadowMain", "ps_5_1", false, true}, {"psTranslucent", "ps_5_1", false, true},
        {"vsMain", "vs_5_1", false, false}, {"psMain", "ps_5_1", false, false}, {"psMain", "ps_5_1", true, false},
    };
    const std::wstring cacheDirectory = renderer->cacheDirectory;
    if (!cacheDirectory.empty()) CreateDirectoryW((cacheDirectory + L"\\shaders").c_str(), nullptr);
    bool results[kTerrainShaderCount] = {};
    std::vector<std::future<void>> tasks;
    for (int i = 1; i < kTerrainShaderCount; ++i) {
        auto task = [&, i] { results[i] = compileShaderCached(cacheDirectory, jobs[i].entry, jobs[i].target, jobs[i].cutout, &blobs[i], jobs[i].geometry); };
        try {
            tasks.push_back(std::async(std::launch::async, task));
        } catch (const std::system_error&) {
            task(); // no thread available: compile inline
        }
    }
    results[0] = compileShaderCached(cacheDirectory, jobs[0].entry, jobs[0].target, jobs[0].cutout, &blobs[0], jobs[0].geometry);
    for (auto& task : tasks) task.get();
    for (bool ok : results) if (!ok) return false;
    return true;
}

// PSOs criados uma única vez na inicialização: opaco (sem clip) e cutout (clip por root constant).
D3D12_GRAPHICS_PIPELINE_STATE_DESC terrainPipelineDescription(InteropRenderer* renderer) {
    static const D3D12_INPUT_ELEMENT_DESC elements[] = {
        {"POSITION", 0, DXGI_FORMAT_R16G16B16A16_UINT, 0, 0, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0},
        {"COLOR", 0, DXGI_FORMAT_R8G8B8A8_UNORM, 0, 8, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0},
        {"TEXCOORD", 0, DXGI_FORMAT_R16G16_UNORM, 0, 12, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0},
        {"NORMAL",0,DXGI_FORMAT_R8G8B8A8_SNORM,0,16,D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA,0},
        {"MATERIAL",0,DXGI_FORMAT_R8_UINT,0,19,D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA,0}
    };
    D3D12_GRAPHICS_PIPELINE_STATE_DESC description = {};
    description.pRootSignature = renderer->rootSignature;
    description.BlendState.RenderTarget[0].RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
    description.BlendState.RenderTarget[0].SrcBlend = D3D12_BLEND_ONE;
    description.BlendState.RenderTarget[0].DestBlend = D3D12_BLEND_ZERO;
    description.BlendState.RenderTarget[0].BlendOp = D3D12_BLEND_OP_ADD;
    description.BlendState.RenderTarget[0].SrcBlendAlpha = D3D12_BLEND_ONE;
    description.BlendState.RenderTarget[0].DestBlendAlpha = D3D12_BLEND_ZERO;
    description.BlendState.RenderTarget[0].BlendOpAlpha = D3D12_BLEND_OP_ADD;
    description.BlendState.RenderTarget[0].LogicOp = D3D12_LOGIC_OP_NOOP;
    description.SampleMask = UINT_MAX;
    // Match vanilla GL counter-clockwise block meshes; verified by the WGL regression.
    description.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
    description.RasterizerState.CullMode = D3D12_CULL_MODE_BACK;
    description.RasterizerState.FrontCounterClockwise = TRUE;
    description.RasterizerState.DepthClipEnable = TRUE;
    description.DepthStencilState.DepthEnable = TRUE;
    description.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ALL;
    description.DepthStencilState.DepthFunc = D3D12_COMPARISON_FUNC_LESS_EQUAL;
    description.InputLayout = {elements, ARRAYSIZE(elements)};
    description.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
    description.NumRenderTargets = 1;
    description.RTVFormats[0] = kColorFormat;
    description.DSVFormat = kDepthFormat;
    description.SampleDesc.Count = 1;
    return description;
}

void configureTranslucentState(D3D12_GRAPHICS_PIPELINE_STATE_DESC& description) {
    description.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
    auto& blend = description.BlendState.RenderTarget[0];
    blend.BlendEnable = TRUE;
    blend.SrcBlend = D3D12_BLEND_SRC_ALPHA;
    blend.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
    blend.SrcBlendAlpha = D3D12_BLEND_ONE;
    blend.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
}

// Compare the executable and its input/output signatures, ignoring compiler metadata.
ID3DBlob* comparableVertexCode(ID3DBlob* shader) {
    ID3DBlob* stripped = nullptr;
    constexpr UINT flags = D3DCOMPILER_STRIP_REFLECTION_DATA | D3DCOMPILER_STRIP_DEBUG_INFO
            | D3DCOMPILER_STRIP_TEST_BLOBS | D3DCOMPILER_STRIP_PRIVATE_DATA;
    if (FAILED(D3DStripShader(shader->GetBufferPointer(), shader->GetBufferSize(), flags, &stripped))) return nullptr;
    return stripped;
}

bool readsTerrainShadow(ID3DBlob* shader) {
    constexpr UINT shadowRegister = 66;
    ID3D12ShaderReflection* reflection = nullptr;
    if (FAILED(D3DReflect(shader->GetBufferPointer(), shader->GetBufferSize(), IID_PPV_ARGS(&reflection)))) return true;
    D3D12_SHADER_DESC description{};
    bool reads = FAILED(reflection->GetDesc(&description));
    for (UINT i = 0; i < description.BoundResources && !reads; ++i) {
        D3D12_SHADER_INPUT_BIND_DESC binding{};
        if (FAILED(reflection->GetResourceBindingDesc(i, &binding))) {
            reads = true;
            break;
        }
        const bool srv = binding.Type == D3D_SIT_TEXTURE || binding.Type == D3D_SIT_TBUFFER
                || binding.Type == D3D_SIT_STRUCTURED || binding.Type == D3D_SIT_BYTEADDRESS;
        reads = srv && binding.Space == 0 && binding.BindPoint <= shadowRegister
                && (binding.BindCount == 0 || shadowRegister - binding.BindPoint < binding.BindCount);
    }
    release(reflection);
    return reads;
}

bool createTerrainPipelines(InteropRenderer* renderer, JNIEnv* env) {
    if (!createRootSignature(renderer)) {
        throwJava(env, "DX12 terrain root signature creation failed.");
        return false;
    }
    ID3DBlob* shaders[kTerrainShaderCount] = {};
    struct Releaser { ID3DBlob* (&blobs)[kTerrainShaderCount]; ~Releaser() { for (auto*& blob : blobs) release(blob); } } releaser{shaders};
    if (!compileTerrainShaders(renderer, shaders)) {
        throwJava(env, "DX12 terrain shader compilation failed.");
        return false;
    }
    ID3DBlob* vertexBytecode = shaders[kVs];
    renderer->standardVertexCode = comparableVertexCode(vertexBytecode);
    ID3DBlob* opaqueBytecode = shaders[kPsOpaque];
    ID3DBlob* cutoutBytecode = shaders[kPsCutout];
    auto description = terrainPipelineDescription(renderer);
    description.VS = {vertexBytecode->GetBufferPointer(), vertexBytecode->GetBufferSize()};
    description.PS = {opaqueBytecode->GetBufferPointer(), opaqueBytecode->GetBufferSize()};
    HRESULT result = createCachedPipeline(renderer, L"direct.terrain.opaque.v7", description,
            &renderer->opaquePipeline);
    if (SUCCEEDED(result)) {
        description.PS = {cutoutBytecode->GetBufferPointer(), cutoutBytecode->GetBufferSize()};
        result = createCachedPipeline(renderer, L"direct.terrain.cutout.v7", description,
                &renderer->cutoutPipeline);
    }
    if(SUCCEEDED(result)){
        ID3DBlob* pixel=shaders[kPsShadow];
        auto shadow=description;shadow.NumRenderTargets=0;shadow.RTVFormats[0]=DXGI_FORMAT_UNKNOWN;shadow.PS={pixel->GetBufferPointer(),pixel->GetBufferSize()};
        shadow.RasterizerState.CullMode=D3D12_CULL_MODE_NONE;
        result=createCachedPipeline(renderer,L"direct.shadow.v2",shadow,&renderer->shadowPipeline);
        if(SUCCEEDED(result)){
            pixel=shaders[kPsTranslucent];
            auto transparent=description;transparent.PS={pixel->GetBufferPointer(),pixel->GetBufferSize()};transparent.DepthStencilState.DepthWriteMask=D3D12_DEPTH_WRITE_MASK_ALL;
            configureTranslucentState(transparent);
            result=createCachedPipeline(renderer,L"direct.translucent.v2",transparent,&renderer->translucentPipeline);
        }
    }
    if(SUCCEEDED(result)){
        ID3DBlob* fastVertex=shaders[kVsFast];ID3DBlob* fastOpaque=shaders[kPsFastOpaque];ID3DBlob* fastCutout=shaders[kPsFastCutout];
        auto fast=description;fast.InputLayout.NumElements=3;fast.VS={fastVertex->GetBufferPointer(),fastVertex->GetBufferSize()};
        fast.PS={fastOpaque->GetBufferPointer(),fastOpaque->GetBufferSize()};
        result=createCachedPipeline(renderer,L"direct.terrain.opaque.fast.v2",fast,&renderer->fastOpaquePipeline);
        if(SUCCEEDED(result)){fast.PS={fastCutout->GetBufferPointer(),fastCutout->GetBufferSize()};result=createCachedPipeline(renderer,L"direct.terrain.cutout.fast.v2",fast,&renderer->fastCutoutPipeline);}
        if(SUCCEEDED(result)&&renderer->nativeOnly){
            // Optional: without them the backend composites the terrain image as before.
            auto flipped=description;flipped.RasterizerState.FrontCounterClockwise=FALSE;
            flipped.PS={opaqueBytecode->GetBufferPointer(),opaqueBytecode->GetBufferSize()};
            createCachedPipeline(renderer,L"direct.terrain.opaque.flip.v1",flipped,&renderer->flippedPipelines[0]);
            flipped.PS={cutoutBytecode->GetBufferPointer(),cutoutBytecode->GetBufferSize()};
            createCachedPipeline(renderer,L"direct.terrain.cutout.flip.v1",flipped,&renderer->flippedPipelines[1]);
            auto fastFlipped=fast;fastFlipped.RasterizerState.FrontCounterClockwise=FALSE;
            fastFlipped.PS={fastOpaque->GetBufferPointer(),fastOpaque->GetBufferSize()};
            createCachedPipeline(renderer,L"direct.terrain.opaque.fast.flip.v1",fastFlipped,&renderer->flippedPipelines[2]);
            fastFlipped.PS={fastCutout->GetBufferPointer(),fastCutout->GetBufferSize()};
            createCachedPipeline(renderer,L"direct.terrain.cutout.fast.flip.v1",fastFlipped,&renderer->flippedPipelines[3]);
        }
    }
    if (FAILED(result)) {
        throwJava(env, "DX12 terrain pipeline state creation failed.");
        return false;
    }
    savePipelineLibrary(renderer);
    return true;
}

bool hasShaderDirective(const std::string& source, const std::string& marker) {
    for (auto pos = source.find(marker); pos != std::string::npos; pos = source.find(marker, pos + marker.size())) {
        const auto end = pos + marker.size();
        if ((pos == 0 || source[pos - 1] == '\n')
                && (end == source.size() || source[end] == '\n' || source.compare(end, 2, "\r\n") == 0)) return true;
    }
    return false;
}

bool compilePackGeometry(InteropRenderer* renderer, const std::string& hooks, std::string& failure) {
    constexpr const char* entries[] = {"psMain", "psMain", "psTranslucent", "shadowMain"};
    constexpr UINT kEntries = ARRAYSIZE(entries);
    // [variant][entry]: variant 0 is the complete program, variant 1 the lean one.
    ID3D12PipelineState* candidates[2][kEntries] = {};
    ID3D12PipelineState* flippedCandidates[2][2] = {};
    ID3D12PipelineState* flippedTranslucentCandidates[2] = {};
    bool readsShadow[2][3] = {};
    bool changesVertices = false;
    if (!hooks.empty()) {
        const std::string source = std::string(kTerrainShader) + "\n#line 1 \"pack-geometry.hlsl\"\n" + hooks;
        struct Compiled { ID3DBlob* code = nullptr; std::string error; };
        // The marker opts the pack into mirrored rasterization of its translucent pass. Its hooks must
        // preserve results if screen-space Y derivatives change sign and must not sample scene snapshots.
        const bool directTranslucency = renderer->nativeOnly
                && hasShaderDirective(hooks, "// direct:translucency-into-scene");
        auto compile = [&source, renderer](const char* entry, const char* target, bool cutout, bool lean, bool mirrored) {
            const char* variantMacro = cutout ? "DIRECT_CUTOUT" : mirrored ? "DIRECT_TRANSLUCENCY_INTO_SCENE" : nullptr;
            const D3D_SHADER_MACRO macros[] = {{"ATLAS_SLOTS", "64"}, {"DIRECT_GEOMETRY", "1"}, {"DIRECT_PACK", "1"},
                {lean ? "DIRECT_LEAN" : "DIRECT_FULL", "1"}, {variantMacro, variantMacro ? "1" : nullptr},
                {nullptr, nullptr}};
            Compiled result;
            ID3DBlob* errors = nullptr;
            if (FAILED(compilePackStage(renderer, source, macros, entry, target,
                    D3DCOMPILE_OPTIMIZATION_LEVEL3, &result.code, &errors))) {
                result.error = std::string(entry) + ": ";
                result.error += errors ? static_cast<const char*>(errors->GetBufferPointer()) : "HLSL compilation failed";
                release(result.code);
            }
            release(errors);
            return result;
        };
        // Compile independent stages concurrently, including the optional mirrored translucent programs.
        std::vector<std::future<Compiled>> jobs;
        for (UINT variant = 0; variant < 2; ++variant) {
            jobs.push_back(std::async(std::launch::async, compile, "vsMain", "vs_5_1", false, variant == 1, false));
            for (UINT index = 0; index < kEntries; ++index)
                jobs.push_back(std::async(std::launch::async, compile, entries[index], "ps_5_1", index == 1, variant == 1, false));
        }
        const size_t requiredStages = jobs.size();
        if (directTranslucency) for (UINT variant = 0; variant < 2; ++variant) {
            jobs.push_back(std::async(std::launch::async, compile, "vsMain", "vs_5_1", false, variant == 1, true));
            jobs.push_back(std::async(std::launch::async, compile, "psTranslucent", "ps_5_1", false, variant == 1, true));
        }
        std::vector<Compiled> compiled;
        for (auto& job : jobs) compiled.push_back(job.get());
        auto releaseCompiled = [&compiled]() { for (auto& item : compiled) release(item.code); };
        for (size_t index = 0; index < requiredStages; ++index) {
            const auto& item = compiled[index];
            if (!item.error.empty()) {
                failure = item.error;
                releaseCompiled();
                return false;
            }
        }
        ID3DBlob* comparable = comparableVertexCode(compiled[0].code);
        auto* standard = renderer->standardVertexCode;
        changesVertices = !comparable || !standard || comparable->GetBufferSize() != standard->GetBufferSize()
                || std::memcmp(comparable->GetBufferPointer(), standard->GetBufferPointer(), comparable->GetBufferSize()) != 0;
        release(comparable);
        bool success = true;
        for (UINT variant = 0; variant < 2 && success; ++variant) {
            ID3DBlob* vertex = compiled[variant * (kEntries + 1)].code;
            const bool vertexReadsShadow = readsTerrainShadow(vertex);
            for (UINT index = 0; index < kEntries && success; ++index) {
                ID3DBlob* pixel = compiled[variant * (kEntries + 1) + 1 + index].code;
                if (index < 3) readsShadow[variant][index] = vertexReadsShadow || readsTerrainShadow(pixel);
                auto desc = terrainPipelineDescription(renderer);
                desc.VS = {vertex->GetBufferPointer(), vertex->GetBufferSize()};
                desc.PS = {pixel->GetBufferPointer(), pixel->GetBufferSize()};
                if (index == 2) configureTranslucentState(desc);
                if (index == 3) {
                    desc.NumRenderTargets = 0;
                    desc.RTVFormats[0] = DXGI_FORMAT_UNKNOWN;
                    desc.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
                }
                success = SUCCEEDED(renderer->device->CreateGraphicsPipelineState(&desc, IID_PPV_ARGS(&candidates[variant][index])));
                if (!success) failure = std::string(entries[index]) + ": incompatible geometry pipeline";
                if (success && index < 2 && renderer->nativeOnly) {
                    // Optional mirrored-winding variant for terrain drawn into the backend's scene.
                    desc.RasterizerState.FrontCounterClockwise = FALSE;
                    if (FAILED(renderer->device->CreateGraphicsPipelineState(&desc, IID_PPV_ARGS(&flippedCandidates[variant][index]))))
                        flippedCandidates[variant][index] = nullptr;
                }
            }
        }
        if (success && directTranslucency) for (UINT variant = 0; variant < 2; ++variant) {
            auto* vertex = compiled[requiredStages + variant * 2].code;
            auto* pixel = compiled[requiredStages + variant * 2 + 1].code;
            if (!vertex || !pixel) continue; // the regular path remains available
            auto desc = terrainPipelineDescription(renderer);
            desc.VS = {vertex->GetBufferPointer(), vertex->GetBufferSize()};
            desc.PS = {pixel->GetBufferPointer(), pixel->GetBufferSize()};
            configureTranslucentState(desc);
            desc.RasterizerState.FrontCounterClockwise = FALSE;
            if (SUCCEEDED(renderer->device->CreateGraphicsPipelineState(&desc,
                    IID_PPV_ARGS(&flippedTranslucentCandidates[variant])))) {
                readsShadow[variant][2] |= readsTerrainShadow(vertex) || readsTerrainShadow(pixel);
            }
        }
        releaseCompiled();
        if (!success) {
            for (auto& variant : candidates) for (auto*& pipeline : variant) release(pipeline);
            for (auto& variant : flippedCandidates) for (auto*& pipeline : variant) release(pipeline);
            return false;
        }
    }
    for (UINT variant = 0; variant < 2; ++variant) for (UINT index = 0; index < 2; ++index) {
        release(renderer->packFlipped[variant][index]);
        renderer->packFlipped[variant][index] = flippedCandidates[variant][index];
    }
    for (UINT index = 0; index < kEntries; ++index) {
        release(renderer->packTerrainPipelines[index]);
        release(renderer->packLeanPipelines[index]);
        renderer->packTerrainPipelines[index] = candidates[0][index];
        renderer->packLeanPipelines[index] = candidates[1][index];
    }
    for (UINT variant = 0; variant < 2; ++variant) {
        release(renderer->packFlippedTranslucent[variant]);
        renderer->packFlippedTranslucent[variant] = flippedTranslucentCandidates[variant];
    }
    renderer->packChangesVertices = changesVertices;
    std::memcpy(renderer->packReadsShadow, readsShadow, sizeof(readsShadow));
    if (hooks.empty()) renderer->packSceneInputs = renderer->packShadows = false;
    renderer->visibleOrderValid = false;
    return true;
}

bool createTerrainCommandSignature(InteropRenderer* renderer) {
    D3D12_INDIRECT_ARGUMENT_DESC arguments[4] = {};
    arguments[0].Type = D3D12_INDIRECT_ARGUMENT_TYPE_VERTEX_BUFFER_VIEW;
    arguments[0].VertexBuffer.Slot = 0;
    arguments[1].Type = D3D12_INDIRECT_ARGUMENT_TYPE_INDEX_BUFFER_VIEW;
    arguments[2].Type = D3D12_INDIRECT_ARGUMENT_TYPE_CONSTANT;
    arguments[2].Constant.RootParameterIndex = 1;
    arguments[2].Constant.DestOffsetIn32BitValues = 0;
    arguments[2].Constant.Num32BitValuesToSet = kDrawConstantCount;
    arguments[3].Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW_INDEXED;

    D3D12_COMMAND_SIGNATURE_DESC description = {};
    description.ByteStride = sizeof(TerrainIndirectCommand);
    description.NumArgumentDescs = ARRAYSIZE(arguments);
    description.pArgumentDescs = arguments;
    const HRESULT result = renderer->device->CreateCommandSignature(&description, renderer->rootSignature,
            IID_PPV_ARGS(&renderer->terrainCommandSignature));
    if (FAILED(result)) {
        OutputDebugStringA("Direct: ExecuteIndirect command signature is unavailable; using direct draw recording.\n");
        release(renderer->terrainCommandSignature);
        return false;
    }
    return true;
}

bool createExtensionRootSignature(InteropRenderer* renderer) {
    D3D12_DESCRIPTOR_RANGE inputRange = {};
    inputRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    inputRange.NumDescriptors = kPassInputCount;
    inputRange.BaseShaderRegister = 0;
    inputRange.OffsetInDescriptorsFromTableStart = 0;
    D3D12_ROOT_PARAMETER parameters[2] = {};
    // A 64-float root constant block plus the SRV table exceeds the 64-DWORD root limit.
    parameters[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
    parameters[0].Descriptor.ShaderRegister = 0;
    parameters[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
    parameters[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    parameters[1].DescriptorTable.NumDescriptorRanges = 1;
    parameters[1].DescriptorTable.pDescriptorRanges = &inputRange;
    parameters[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;
    D3D12_STATIC_SAMPLER_DESC sampler = {};
    sampler.Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    sampler.AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    sampler.AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    sampler.AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    sampler.ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    sampler.MaxLOD = D3D12_FLOAT32_MAX;
    sampler.ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;
    D3D12_ROOT_SIGNATURE_DESC description = {};
    description.NumParameters = ARRAYSIZE(parameters);
    description.pParameters = parameters;
    description.NumStaticSamplers = 1;
    description.pStaticSamplers = &sampler;
    ID3DBlob* serialized = nullptr;
    ID3DBlob* errors = nullptr;
    HRESULT result = D3D12SerializeRootSignature(&description, D3D_ROOT_SIGNATURE_VERSION_1,
            &serialized, &errors);
    if (SUCCEEDED(result)) {
        result = renderer->device->CreateRootSignature(0, serialized->GetBufferPointer(),
                serialized->GetBufferSize(), IID_PPV_ARGS(&renderer->extensionRootSignature));
    }
    if (errors != nullptr) {
        OutputDebugStringA(static_cast<const char*>(errors->GetBufferPointer()));
    }
    release(errors);
    release(serialized);
    return SUCCEEDED(result);
}

bool usesHdr(const std::vector<ExtensionPass>& passes) {
    return std::any_of(passes.begin(), passes.end(), [](const ExtensionPass& pass) { return pass.hdr; });
}

// Bank 0 reads the native terrain depth; bank 1 (world passes on the direct bridge) reads the
// scene depth OpenGL wrote into the bridge, so the world stage needs no depth import copy.
constexpr UINT kPassInputBankSize = (kPassTargets + 1) * kPassInputCount;
void writePassInputs(InteropRenderer* renderer, UINT slot, ID3D12Resource* input, DXGI_FORMAT format) {
    for (UINT bank = 0; bank < 2; ++bank) {
        auto handle = renderer->extensionSrvHeap->GetCPUDescriptorHandleForHeapStart();
        handle.ptr += static_cast<SIZE_T>(bank * kPassInputBankSize + slot * kPassInputCount) * renderer->extensionSrvIncrement;
        D3D12_SHADER_RESOURCE_VIEW_DESC view = {};
        view.Format = format;
        view.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
        view.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        view.Texture2D.MipLevels = 1;
        renderer->device->CreateShaderResourceView(input, &view, handle);
        handle.ptr += renderer->extensionSrvIncrement;
        view.Format = DXGI_FORMAT_R32_FLOAT;
        ID3D12Resource* depth = bank == 1 && renderer->depthBridge ? renderer->depthBridge : renderer->depthTarget;
        renderer->device->CreateShaderResourceView(depth, &view, handle);
        handle.ptr += renderer->extensionSrvIncrement;
        view.Format = kColorFormat;
        renderer->device->CreateShaderResourceView(renderer->colorTarget, &view, handle);
    }
}

bool allocatePassTargets(InteropRenderer* renderer, UINT first, UINT end, DXGI_FORMAT format) {
    renderer->graph.descriptorKeys.fill(0);
    D3D12_RESOURCE_DESC description = {
        D3D12_RESOURCE_DIMENSION_TEXTURE2D, 0, renderer->width, renderer->height, 1, 1,
        format, {1, 0}, D3D12_TEXTURE_LAYOUT_UNKNOWN, D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET
    };
    D3D12_HEAP_PROPERTIES heap = {};
    heap.Type = D3D12_HEAP_TYPE_DEFAULT;
    D3D12_CLEAR_VALUE clear = {};
    clear.Format = format;
    for (UINT index = first; index < end; ++index) {
        if (FAILED(renderer->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &description,
                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE, &clear,
                IID_PPV_ARGS(&renderer->extensionTargets[index])))) {
            for (UINT allocated = first; allocated < index; ++allocated) release(renderer->extensionTargets[allocated]);
            return false;
        }
    }
    for (UINT index = first; index < end; ++index) {
        auto rtv = renderer->extensionRtvHeap->GetCPUDescriptorHandleForHeapStart();
        rtv.ptr += static_cast<SIZE_T>(index) * renderer->extensionRtvIncrement;
        renderer->device->CreateRenderTargetView(renderer->extensionTargets[index], nullptr, rtv);
        writePassInputs(renderer, index + 1, renderer->extensionTargets[index], format);
    }
    return true;
}

bool useHdrPassTargets(InteropRenderer* renderer, bool enable) {
    if (enable && !renderer->extensionTargets[kLdrPassTargets]) {
        return allocatePassTargets(renderer, kLdrPassTargets, kPassTargets, DXGI_FORMAT_R16G16B16A16_FLOAT);
    }
    if (!enable) {
        for (UINT index = kLdrPassTargets; index < kPassTargets; ++index) release(renderer->extensionTargets[index]);
    }
    return true;
}

bool createExtensionResources(InteropRenderer* renderer, JNIEnv* env, bool force) {
    if (renderer->extensionPasses.empty() && renderer->worldPasses.empty() && !force) return true;
    const D3D12_DESCRIPTOR_HEAP_DESC rtv = {
        D3D12_DESCRIPTOR_HEAP_TYPE_RTV, kPassTargets, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, 0
    };
    const D3D12_DESCRIPTOR_HEAP_DESC srv = {
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV, 2 * (kPassTargets + 1) * kPassInputCount,
        D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE, 0
    };
    if (FAILED(renderer->device->CreateDescriptorHeap(&rtv, IID_PPV_ARGS(&renderer->extensionRtvHeap)))
            || FAILED(renderer->device->CreateDescriptorHeap(&srv, IID_PPV_ARGS(&renderer->extensionSrvHeap)))) {
        throwJava(env, "Direct extension pass descriptor heaps could not be created.");
        return false;
    }
    renderer->extensionSrvIncrement = renderer->device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    renderer->extensionRtvIncrement = renderer->device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_RTV);
    writePassInputs(renderer, 0, renderer->colorTarget, kColorFormat);
    if (!allocatePassTargets(renderer, 0, kLdrPassTargets, kColorFormat)
            || !useHdrPassTargets(renderer, usesHdr(renderer->extensionPasses) || usesHdr(renderer->worldPasses))
            || FAILED(renderer->device->GetDeviceRemovedReason())) {
        throwJava(env, "Direct extension pass render targets could not be created.");
        return false;
    }
    return true;
}

bool hasFullscreenVertexDirective(const std::string& source) {
    return hasShaderDirective(source, "// direct:fullscreen-vertex");
}

bool configureExtensionPasses(InteropRenderer* renderer, const std::vector<std::string>& sources,
        JNIEnv* env) {
    if (sources.size() > kMaxExtensionPasses) {
        throwJava(env, "Direct supports at most eight extension render passes.");
        return false;
    }
    if (sources.empty()) {
        for (ExtensionPass& pass : renderer->extensionPasses) release(pass.pipeline);
        renderer->extensionPasses.clear();
        // The world chain shares these targets. Removing a terrain chain must not
        // destroy/recreate targets still owned by the other stage.
        if(renderer->worldPasses.empty())releaseExtensionResources(renderer);
        else useHdrPassTargets(renderer, usesHdr(renderer->worldPasses));
        return true;
    }
    if (sources.back().compare(0, sizeof(kHdrPassDirective) - 1, kHdrPassDirective) == 0) {
        jclass error = env->FindClass("java/lang/IllegalArgumentException");
        if (error) env->ThrowNew(error, "The final pass must write rgba8");
        return false;
    }
    if (renderer->extensionRootSignature == nullptr && !createExtensionRootSignature(renderer)) {
        throwJava(env, "Direct extension pass root signature creation failed.");
        return false;
    }
    // Keep the working chain alive until every replacement pipeline has compiled.
    std::vector<ExtensionPass> candidates;
    ID3DBlob* vertex = nullptr;
    ID3DBlob* errors = nullptr;
    const HRESULT vertexResult = D3DCompile(kExtensionVertexShader, sizeof(kExtensionVertexShader) - 1,
            nullptr, nullptr, nullptr, "vsMain", "vs_5_1",
            D3DCOMPILE_ENABLE_STRICTNESS | D3DCOMPILE_OPTIMIZATION_LEVEL3, 0, &vertex, &errors);
    if (errors != nullptr) {
        OutputDebugStringA(static_cast<const char*>(errors->GetBufferPointer()));
    }
    release(errors);
    if (FAILED(vertexResult)) {
        throwJava(env, "Direct extension pass vertex shader compilation failed.");
        return false;
    }

    D3D12_GRAPHICS_PIPELINE_STATE_DESC description = {};
    description.pRootSignature = renderer->extensionRootSignature;
    description.VS = {vertex->GetBufferPointer(), vertex->GetBufferSize()};
    description.BlendState.RenderTarget[0].RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
    description.BlendState.RenderTarget[0].SrcBlend = D3D12_BLEND_ONE;
    description.BlendState.RenderTarget[0].DestBlend = D3D12_BLEND_ZERO;
    description.BlendState.RenderTarget[0].BlendOp = D3D12_BLEND_OP_ADD;
    description.BlendState.RenderTarget[0].SrcBlendAlpha = D3D12_BLEND_ONE;
    description.BlendState.RenderTarget[0].DestBlendAlpha = D3D12_BLEND_ZERO;
    description.BlendState.RenderTarget[0].BlendOpAlpha = D3D12_BLEND_OP_ADD;
    description.BlendState.RenderTarget[0].LogicOp = D3D12_LOGIC_OP_NOOP;
    description.SampleMask = UINT_MAX;
    description.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
    description.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
    description.RasterizerState.DepthClipEnable = TRUE;
    description.DepthStencilState.DepthEnable = FALSE;
    description.DepthStencilState.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
    description.DepthStencilState.DepthFunc = D3D12_COMPARISON_FUNC_ALWAYS;
    description.InputLayout = {nullptr, 0};
    description.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
    description.NumRenderTargets = 1;
    description.RTVFormats[0] = kColorFormat;
    description.SampleDesc.Count = 1;

    for (const std::string& source : sources) {
        const bool hdr = source.compare(0, sizeof(kHdrPassDirective) - 1, kHdrPassDirective) == 0;
        description.RTVFormats[0] = hdr ? DXGI_FORMAT_R16G16B16A16_FLOAT : kColorFormat;
        const bool customVertex = hasFullscreenVertexDirective(source);
        const D3D_SHADER_MACRO passMacros[] = {{"DIRECT_FULLSCREEN_VERTEX", "1"}, {nullptr, nullptr}};
        auto compileStage = [&](const char* entry, const char* profile, ID3DBlob** blob) {
            ID3DBlob* log = nullptr;
            HRESULT hr = compilePackStage(renderer, source, customVertex ? passMacros : nullptr,
                    entry, profile, kTerrainCompileFlags, blob, &log);
            if (FAILED(hr)) {
                std::string message = "Direct extension pass " + std::to_string(candidates.size()) + " " + entry
                        + " compilation failed: " + (log ? static_cast<const char*>(log->GetBufferPointer()) : "");
                jclass type = env->FindClass("java/lang/IllegalArgumentException");
                if (type) { env->ThrowNew(type, message.c_str()); env->DeleteLocalRef(type); }
            }
            release(log);
            return SUCCEEDED(hr);
        };
        ID3DBlob* passVertex = nullptr;
        ID3DBlob* pixel = nullptr;
        if ((customVertex && !compileStage("passVertex", "vs_5_1", &passVertex)) || !compileStage("main", "ps_5_1", &pixel)) {
            release(passVertex);
            release(vertex);
            release(pixel);
            for (ExtensionPass& pass : candidates) release(pass.pipeline);
            return false;
        }
        auto* selectedVertex = customVertex ? passVertex : vertex;
        description.VS = {selectedVertex->GetBufferPointer(), selectedVertex->GetBufferSize()};
        description.PS = {pixel->GetBufferPointer(), pixel->GetBufferSize()};
        const std::wstring name = L"direct.extension."
                + std::to_wstring(std::hash<std::string>{}(source)) + L".v4";
        ID3D12PipelineState* pipeline = nullptr;
        const HRESULT pipelineResult = createCachedPipeline(renderer, name.c_str(), description, &pipeline);
        release(passVertex);
        release(pixel);
        if (FAILED(pipelineResult)) {
            release(vertex);
            for (ExtensionPass& pass : candidates) release(pass.pipeline);
            throwJava(env, "Direct extension pass pipeline state creation failed.");
            return false;
        }
        candidates.push_back({source, pipeline, hdr});
    }
    release(vertex);
    // Targets depend on window size, not shader source. Keep the working chain
    // intact until both compilation and the first resource allocation succeed.
    if(!renderer->extensionTargets[0]||!renderer->extensionTargets[1]
            ||!renderer->extensionRtvHeap||!renderer->extensionSrvHeap){
        releaseExtensionResources(renderer);
        if(!createExtensionResources(renderer,env,true)){
            releaseExtensionResources(renderer);
            for(auto& pass:candidates)release(pass.pipeline);
            return false;
        }
    }
    if (!useHdrPassTargets(renderer, usesHdr(candidates) || usesHdr(renderer->worldPasses))) {
        for (auto& pass : candidates) release(pass.pipeline);
        jclass error = env->FindClass("java/lang/IllegalArgumentException");
        if (error) env->ThrowNew(error, "Direct could not allocate HDR pass targets");
        return false;
    }
    for (ExtensionPass& pass : renderer->extensionPasses) release(pass.pipeline);
    renderer->extensionPasses = std::move(candidates);
    return true;
}

bool createDescriptorHeaps(InteropRenderer* renderer) {
    D3D12_DESCRIPTOR_HEAP_DESC rtv = {D3D12_DESCRIPTOR_HEAP_TYPE_RTV, 2, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, 0};
    D3D12_DESCRIPTOR_HEAP_DESC dsv = {D3D12_DESCRIPTOR_HEAP_TYPE_DSV, 1, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, 0};
    D3D12_DESCRIPTOR_HEAP_DESC srv = {D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV, kAtlasSlots + 3,
            D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE, 0};
    if (FAILED(renderer->device->CreateDescriptorHeap(&rtv, IID_PPV_ARGS(&renderer->rtvHeap)))
            || FAILED(renderer->device->CreateDescriptorHeap(&dsv, IID_PPV_ARGS(&renderer->dsvHeap)))
            || FAILED(renderer->device->CreateDescriptorHeap(&srv, IID_PPV_ARGS(&renderer->srvHeap)))) {
        return false;
    }
    renderer->srvIncrement = renderer->device->GetDescriptorHandleIncrementSize(
            D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    // Todos os slots começam com um SRV nulo válido (exigido em hardware de binding tier 1).
    D3D12_SHADER_RESOURCE_VIEW_DESC nullView = {};
    nullView.Format = kColorFormat;
    nullView.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    nullView.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    nullView.Texture2D.MipLevels = 1;
    D3D12_CPU_DESCRIPTOR_HANDLE handle = renderer->srvHeap->GetCPUDescriptorHandleForHeapStart();
    for (UINT slot = 0; slot < kAtlasSlots + 3; ++slot) {
        nullView.Format=slot>=65?DXGI_FORMAT_R32_FLOAT:kColorFormat;
        renderer->device->CreateShaderResourceView(nullptr, &nullView, handle);
        handle.ptr += renderer->srvIncrement;
    }
    return true;
}

bool createCommandObjects(InteropRenderer* renderer) {
    for (FrameSlot& slot : renderer->slots) {
        if (FAILED(renderer->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,
                    IID_PPV_ARGS(&slot.upload)))
                || FAILED(renderer->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,
                    IID_PPV_ARGS(&slot.opaque)))
                || FAILED(renderer->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,
                    IID_PPV_ARGS(&slot.cutout)))
                || FAILED(renderer->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,
                    IID_PPV_ARGS(&slot.extension)))
                || FAILED(renderer->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,
                    IID_PPV_ARGS(&slot.finish)))
                || FAILED(renderer->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,IID_PPV_ARGS(&slot.shadow)))
                || FAILED(renderer->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,IID_PPV_ARGS(&slot.translucent)))
                || FAILED(renderer->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,IID_PPV_ARGS(&slot.bridgeBegin)))
                || FAILED(renderer->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,IID_PPV_ARGS(&slot.bridgeEnd)))
                || FAILED(renderer->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,IID_PPV_ARGS(&slot.graph)))) {
            return false;
        }
    }
    FrameSlot& first = renderer->slots[0];
    if (FAILED(renderer->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, first.upload, nullptr,
                IID_PPV_ARGS(&renderer->uploadList)))
            || FAILED(renderer->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, first.opaque,
                nullptr, IID_PPV_ARGS(&renderer->opaqueList)))
            || FAILED(renderer->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, first.cutout,
                nullptr, IID_PPV_ARGS(&renderer->cutoutList)))
            || FAILED(renderer->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, first.extension,
                nullptr, IID_PPV_ARGS(&renderer->extensionList)))
            || FAILED(renderer->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, first.finish,
                nullptr, IID_PPV_ARGS(&renderer->finishList)))
            || FAILED(renderer->device->CreateCommandList(0,D3D12_COMMAND_LIST_TYPE_DIRECT,first.shadow,nullptr,IID_PPV_ARGS(&renderer->shadowList)))
            || FAILED(renderer->device->CreateCommandList(0,D3D12_COMMAND_LIST_TYPE_DIRECT,first.translucent,nullptr,IID_PPV_ARGS(&renderer->translucentList)))
            || FAILED(renderer->device->CreateCommandList(0,D3D12_COMMAND_LIST_TYPE_DIRECT,first.bridgeBegin,nullptr,IID_PPV_ARGS(&renderer->bridgeBeginList)))
            || FAILED(renderer->device->CreateCommandList(0,D3D12_COMMAND_LIST_TYPE_DIRECT,first.bridgeEnd,nullptr,IID_PPV_ARGS(&renderer->bridgeEndList)))
            || FAILED(renderer->device->CreateCommandList(0,D3D12_COMMAND_LIST_TYPE_DIRECT,first.graph,nullptr,IID_PPV_ARGS(&renderer->graphList)))
            || FAILED(renderer->bridgeBeginList->Close()) || FAILED(renderer->bridgeEndList->Close()) || FAILED(renderer->graphList->Close())
            || FAILED(renderer->shadowList->Close()) || FAILED(renderer->translucentList->Close())
            || FAILED(renderer->finishList->Close())
            || FAILED(renderer->uploadList->Close())
            || FAILED(renderer->opaqueList->Close())
            || FAILED(renderer->cutoutList->Close())
            || FAILED(renderer->extensionList->Close())) {
        return false;
    }
    return true;
}
bool createUploadRingBuffers(InteropRenderer* renderer, UINT64 capacity, JNIEnv* env) {
    const D3D12_RANGE noRead = {0, 0};
    for (FrameSlot& slot : renderer->slots) {
        if (!createBuffer(renderer, D3D12_HEAP_TYPE_UPLOAD, capacity,
                D3D12_RESOURCE_STATE_GENERIC_READ, &slot.uploadBuffer)) {
            throwJava(env, "Direct could not allocate a persistent D3D12 upload-ring buffer.");
            return false;
        }
        void* mapped = nullptr;
        if (FAILED(slot.uploadBuffer->Map(0, &noRead, &mapped))) {
            throwJava(env, "Direct could not map a persistent D3D12 upload-ring buffer.");
            return false;
        }
        slot.uploadMapped = static_cast<uint8_t*>(mapped);
        slot.uploadCapacity = capacity;
        slot.uploadOffset = 0;
        if (!createBuffer(renderer, D3D12_HEAP_TYPE_UPLOAD, kMaxExtensionPasses * 1024 + kGeometryConstantBytes,
                D3D12_RESOURCE_STATE_GENERIC_READ, &slot.passConstants)) {
            throwJava(env, "Direct could not allocate extension constant buffers.");
            return false;
        }
        mapped = nullptr;
        if (FAILED(slot.passConstants->Map(0, &noRead, &mapped))) {
            throwJava(env, "Direct could not map extension constant buffers.");
            return false;
        }
        slot.passConstantsMapped = static_cast<uint8_t*>(mapped);
    }
    return true;
}


void startRecordWorker(InteropRenderer* renderer) {
    try {
        renderer->worker.thread = std::thread(recordWorkerLoop, renderer);
        renderer->workerRunning = true;
    } catch (const std::system_error&) {
        renderer->workerRunning = false; // grava as duas listas na thread de render
    }
}

bool createInteropDevice(InteropRenderer* renderer, JNIEnv* env) {
    IUnknown* queues[] = {renderer->queue};
    D3D_FEATURE_LEVEL featureLevels[] = {D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0};
    if (FAILED(D3D11On12CreateDevice(renderer->device, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            featureLevels, ARRAYSIZE(featureLevels), queues, ARRAYSIZE(queues), 0,
            &renderer->d3d11Device, &renderer->d3d11Context, nullptr))
            || FAILED(renderer->d3d11Device->QueryInterface(IID_PPV_ARGS(&renderer->d3d11On12)))) {
        throwJava(env, "DX12/OpenGL interop could not create a D3D11On12 device.");
        return false;
    }
    return true;
}

bool initializeInteropRenderer(InteropRenderer* renderer, jint width, jint height,
        bool parallelSectionRecording, jint uploadRingBufferMiB, jint terrainArenaPageMiB,
        jint maxTerrainArenaMiB, JNIEnv* env) {
    if (width <= 0 || height <= 0) {
        throwJava(env, "DX12/OpenGL interop requires a non-zero framebuffer size.");
        return false;
    }
    renderer->width = static_cast<UINT>(width);
    renderer->height = static_cast<UINT>(height);
    const UINT64 mebibyte = 1024ULL * 1024ULL;
    renderer->maxTerrainArenaBytes = static_cast<UINT64>((std::clamp)(maxTerrainArenaMiB, 64, 4096)) * mebibyte;
    renderer->terrainArenaPageBytes = (std::min)(
            static_cast<UINT64>((std::clamp)(terrainArenaPageMiB, 8, 256)) * mebibyte,
            renderer->maxTerrainArenaBytes);
    const UINT64 uploadRingBytes = static_cast<UINT64>((std::clamp)(uploadRingBufferMiB, 16, 512)) * mebibyte;
    renderer->uploadBarriers.reserve(64);
    renderer->uploadPages.reserve(16);
    renderer->pendingRetireAllocations.reserve(256);
    renderer->visible.reserve(256);
    renderer->sectionList.reserve(256);
    renderer->sectionIndices.reserve(256);
    // With the DX12 backend running, share its device: the backend then composites the terrain image directly.
    renderer->device = directBackendDevice();
    if (renderer->device == nullptr
            && FAILED(D3D12CreateDevice(nullptr, D3D_FEATURE_LEVEL_11_0, IID_PPV_ARGS(&renderer->device)))) {
        throwJava(env, "DX12/OpenGL interop could not create a Direct3D 12 device.");
        return false;
    }
    if (SUCCEEDED(renderer->device->QueryInterface(IID_PPV_ARGS(&renderer->device1)))) {
        loadPipelineLibrary(renderer);
        if (renderer->pipelineLibrary != nullptr) {
            renderer->featureFlags |= 8u;
        }
    }
    D3D12_COMMAND_QUEUE_DESC queueDescription = {};
    queueDescription.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    if (FAILED(renderer->device->CreateCommandQueue(&queueDescription, IID_PPV_ARGS(&renderer->queue)))) {
        throwJava(env, "DX12/OpenGL interop could not create a Direct3D 12 command queue.");
        return false;
    }
    if (!renderer->phase0Replay && !renderer->nativeOnly && !createInteropDevice(renderer, env)) return false;
    if (!createDescriptorHeaps(renderer) || !createCommandObjects(renderer)
            || !createUploadRingBuffers(renderer, uploadRingBytes, env)) {
        if (!env->ExceptionCheck()) {
            throwJava(env, "DX12 terrain descriptor heaps, command lists, or upload rings could not be created.");
        }
        return false;
    }
    inspectAdapter(renderer);
    if (!createTerrainPipelines(renderer, env)) {
        return false;
    }
    createTerrainCommandSignature(renderer); // optional optimization; direct draws remain the fallback
    if (!createSizeResources(renderer, env)) {
        return false;
    }
    if (renderer->phase0Replay) {
        renderer->fenceEvent = CreateEvent(nullptr, FALSE, FALSE, nullptr);
        if (!renderer->fenceEvent || FAILED(renderer->device->CreateFence(0, D3D12_FENCE_FLAG_NONE,
                IID_PPV_ARGS(&renderer->fence)))) {
            throwJava(env, "D3D12 replay fence initialization failed.");
            return false;
        }
        return true;
    }
    bool sharedFenceAvailable = false;
    bool sharedGlDoneFenceAvailable = false;
    if (!createFenceWithOptionalSharedHandle(renderer->device, &renderer->fence,
                &renderer->sharedFenceHandle, &sharedFenceAvailable)
            || !createFenceWithOptionalSharedHandle(renderer->device, &renderer->glDoneFence,
                &renderer->sharedGlDoneFenceHandle, &sharedGlDoneFenceAvailable)) {
        throwJava(env, "DX12/OpenGL interop could not create its D3D12 timeline fences.");
        return false;
    }
    if (!sharedFenceAvailable) {
        OutputDebugStringA("Direct: optional output-fence handle was not exported; the output fence remains CPU-polled.\n");
    }
    if (!sharedGlDoneFenceAvailable) {
        OutputDebugStringA("Direct: OpenGL completion-fence handle was not exported; using polled GLsync CPU synchronization.\n");
    }
    renderer->fenceEvent = CreateEvent(nullptr, FALSE, FALSE, nullptr);
    renderer->watchdogEvent = CreateEvent(nullptr, FALSE, FALSE, nullptr);
    if (renderer->fenceEvent == nullptr || renderer->watchdogEvent == nullptr) {
        throwJava(env, "DX12/OpenGL interop could not create fence events.");
        return false;
    }
    try {
        renderer->watchdogThread = std::thread(fenceWatchdog, renderer);
    } catch (const std::system_error&) {
        OutputDebugStringA("Direct: fence watchdog thread could not start; native fence polling remains active.\n");
    }
    if (parallelSectionRecording) {
        startRecordWorker(renderer);
    }
    return true;
}

bool sphereVisible(const Plane* planes, float x, float y, float z, float radius) {
    for (int index = 0; index < 6; ++index) {
        const Plane& p = planes[index];
        if (p.a * x + p.b * y + p.c * z + p.d < -radius * p.length) {
            return false;
        }
    }
    return true;
}

// Facing of an axis-aligned plane family under ANY projective matrix (orthographic, mirrored
// and identity test matrices included). By 2D homogeneous rasterization, a triangle's facing is
// sign(det[(x,y,w)(p0), (x,y,w)(p1), (x,y,w)(p2)]); the PSO renders det > 0 as front-facing
// (checked by the WGL culling regression). For a triangle translated along the face normal to
// the camera-relative plane coordinate T, that determinant is affine: f(T) = alpha + beta*T.
// Over a group's [min, max] plane range its maximum is therefore at an endpoint.
struct FaceFacing { double alpha, beta; };

void computeFaceFacing(const float* m, FaceFacing (&facing)[kFaceCount]) {
    auto project = [m](const double p[3], double out[3]) {
        static constexpr int rows[3] = {0, 1, 3}; // x, y, w
        for (int k = 0; k < 3; ++k) {
            const int row = rows[k];
            out[k] = m[row] * p[0] + m[4 + row] * p[1] + m[8 + row] * p[2] + m[12 + row];
        }
    };
    auto determinant = [](const double a[3], const double b[3], const double c[3]) {
        return a[0] * (b[1] * c[2] - b[2] * c[1]) + a[1] * (b[2] * c[0] - b[0] * c[2])
                + a[2] * (b[0] * c[1] - b[1] * c[0]);
    };
    for (UINT face = 0; face < kFaceCount; ++face) {
        if (face == kUnalignedFace) { facing[face] = {1.0, 0.0}; continue; } // always submitted
        const int axis = kFaceAxis[face];
        // Tangents (u, v) with u x v = the face's outward normal.
        int uAxis = (axis + 1) % 3, vAxis = (axis + 2) % 3;
        if (kFaceSign[face] < 0) std::swap(uAxis, vAxis);
        double at[2];
        for (int sample = 0; sample < 2; ++sample) {
            double p0[3] = {}, p1[3] = {}, p2[3] = {};
            p0[axis] = p1[axis] = p2[axis] = sample;
            p1[uAxis] = 1.0;
            p2[vAxis] = 1.0;
            double c0[3], c1[3], c2[3];
            project(p0, c0); project(p1, c1); project(p2, c2);
            at[sample] = determinant(c0, c1, c2);
        }
        facing[face] = {at[0], at[1] - at[0]};
    }
}

// Section-local slack on each group's plane range: absorbs float rounding of the camera offset.
constexpr double kFacePlaneSlack = 1.0 / 32.0;

void collectVisibleSections(InteropRenderer* renderer, double cameraX, double cameraY, double cameraZ,
        float renderDistance) {
    const bool windActive = renderer->geometrySettings[3] > 0.0f;
    const bool waveActive = renderer->geometrySettings[1] > 0.0f;
    const bool cullFaces = !renderer->faceCullingDisabled && !renderer->packChangesVertices;
    const UINT cullingState = (cullFaces ? 1u : 0u) | (windActive ? 2u : 0u) | (waveActive ? 4u : 0u);
    // Geometry and visible-key mutations invalidate this snapshot explicitly. Check
    // before rebuilding it so an unchanged frame needs no section lookups or copies.
    if (renderer->visibleOrderValid
            && renderer->sortedCamera[0] == cameraX && renderer->sortedCamera[1] == cameraY
            && renderer->sortedCamera[2] == cameraZ && renderer->sortedDistance == renderDistance
            && renderer->sortedExact == renderer->exactVisibleCoverage
            && renderer->sortedCullingState == cullingState
            && std::memcmp(renderer->sortedMatrix, renderer->viewProjection,
                    sizeof(renderer->sortedMatrix)) == 0) {
        return;
    }
    clearVisibleSections(renderer);
    renderer->visible.reserve(renderer->useVisibleKeys?renderer->visibleKeys.size():renderer->sectionList.size());
    Plane frustum[6];
    if (!renderer->exactVisibleCoverage) extractFrustum(renderer->viewProjection, frustum);
    FaceFacing facing[kFaceCount];
    if (cullFaces) computeFaceFacing(renderer->viewProjection, facing);
    const double maxDistanceSquared = static_cast<double>(renderDistance) * renderDistance;
    auto append = [&](const TerrainSection* section) {
        const double ox=section->x-cameraX,oy=section->y-cameraY,oz=section->z-cameraZ;
        const double cx=ox+8,cy=oy+8,cz=oz+8;
        if(!renderer->exactVisibleCoverage&&(cx*cx+cy*cy+cz*cz>maxDistanceSquared
                ||!sphereVisible(frustum,static_cast<float>(cx),static_cast<float>(cy),static_cast<float>(cz),kSectionRadius)))return;
        const auto* m=renderer->viewProjection;
        double clipZ=m[2]*cx+m[6]*cy+m[10]*cz+m[14];
        double clipW=m[3]*cx+m[7]*cy+m[11]*cz+m[15];
        float depth=clipW>0?static_cast<float>(clipZ/clipW):-std::numeric_limits<float>::max();
        VisibleSection entry{section,{static_cast<float>(ox),static_cast<float>(oy),static_cast<float>(oz)},depth,renderer->visible.size(),{}};
        for (UINT layer = 0; layer < kCulledLayers; ++layer) {
            if (section->layerIndexCounts[layer] == 0) continue;
            UINT8 mask = kAllFaces;
            // Animated layers can change facing in the vertex shader; never cull those.
            if (cullFaces && !(windActive && section->windAnimated[layer])
                    && !(waveActive && section->waveAnimated[layer])) {
                mask = 1u << kUnalignedFace;
                // Same float offset the shader adds: world = local + sectionOffset.
                const double offset[3] = {entry.offset[0], entry.offset[1], entry.offset[2]};
                for (UINT face = 0; face < kFaceCount; ++face) {
                    const FaceGroup& group = section->faces[layer][face];
                    if (face == kUnalignedFace || group.count == 0) continue;
                    const double base = offset[kFaceAxis[face]];
                    const double low = base + group.minPlane - kFacePlaneSlack;
                    const double high = base + group.maxPlane + kFacePlaneSlack;
                    const FaceFacing& f = facing[face];
                    if ((std::max)(f.alpha + f.beta * low, f.alpha + f.beta * high) > 0.0) mask |= 1u << face;
                }
            }
            entry.faceMask[layer] = mask;
            UINT& draws = layer == 0 ? renderer->visibleOpaqueDraws : renderer->visibleCutoutDraws;
            renderer->visibleCulledLayerIndices += section->layerIndexCounts[layer];
            forEachFaceRun(section, layer, mask, [&](UINT, UINT count) {
                ++draws;
                renderer->submittedCulledLayerIndices += count;
            });
        }
        renderer->visible.push_back(entry);
        // Each quad is 12 or 24 bytes, so all section offsets stay 4-byte aligned in any sort order.
        renderer->translucentIndexBytes += section->transparent16.size() * 6 * sizeof(UINT16)
                + section->transparent32.size() * 6 * sizeof(UINT);
    };
    if(renderer->useVisibleKeys){
        for(jlong key:renderer->visibleKeys){auto it=renderer->sections.find(key);if(it!=renderer->sections.end())append(it->second);}
    }else for(const auto* section:renderer->sectionList)append(section);
    // Opaque/cutout only: early depth rejection avoids shading hidden distant surfaces.
    // Translucency retains its independent back-to-front ordering later in the frame.
    auto nearer=[](const VisibleSection& a,const VisibleSection& b){return a.sortDepth<b.sortDepth||(a.sortDepth==b.sortDepth&&a.ordinal<b.ordinal);};
    if(!std::is_sorted(renderer->visible.begin(),renderer->visible.end(),nearer))
        std::sort(renderer->visible.begin(),renderer->visible.end(),nearer);
    renderer->sortedCamera[0]=cameraX;renderer->sortedCamera[1]=cameraY;renderer->sortedCamera[2]=cameraZ;
    std::memcpy(renderer->sortedMatrix,renderer->viewProjection,sizeof(renderer->sortedMatrix));
    renderer->sortedDistance=renderDistance;renderer->sortedExact=renderer->exactVisibleCoverage;
    renderer->sortedCullingState=cullingState;renderer->visibleOrderValid=true;
}

// Opaco limpa o alvo; cutout preserva cor e depth.
// Um render pass não pode atravessar command lists (o runtime descarta a lista), e opaco/cutout
// são gravados em listas distintas para paralelismo. Por isso o alvo é ligado com OMSetRenderTargets.
// Pack program for an entry (0 opaque, 1 cutout, 2 translucent, 3 shadow), lean when allowed this frame.
ID3D12PipelineState* packPipeline(const InteropRenderer* r, UINT entry) {
    ID3D12PipelineState* full = r->packTerrainPipelines[entry];
    ID3D12PipelineState* lean = r->packLeanPipelines[entry];
    const bool allowed = entry == 2 ? r->packLeanTranslucent : r->packLeanOpaque;
    return full && lean && allowed ? lean : full;
}

// Mirrored-winding pipeline for terrain drawn into the backend's scene; null when one is missing.
ID3D12PipelineState* flippedTerrainPipeline(const InteropRenderer* r, bool opaque) {
    ID3D12PipelineState* custom = packPipeline(r, opaque ? 0 : 1);
    if (custom) {
        const bool lean = custom == r->packLeanPipelines[opaque ? 0 : 1];
        return r->packFlipped[lean ? 1 : 0][opaque ? 0 : 1];
    }
    return r->terrainEffectsActive ? r->flippedPipelines[opaque ? 0 : 1] : r->flippedPipelines[opaque ? 2 : 3];
}

void beginTerrainPass(InteropRenderer* renderer, ID3D12GraphicsCommandList* list, PassRole role) {
    const bool scene = renderer->intoScene;
    const D3D12_CPU_DESCRIPTOR_HANDLE rtv = (scene ? renderer->sceneTargetRtv : renderer->rtvHeap)->GetCPUDescriptorHandleForHeapStart();
    const D3D12_CPU_DESCRIPTOR_HANDLE dsv = (scene ? renderer->sceneTargetDsv : renderer->dsvHeap)->GetCPUDescriptorHandleForHeapStart();
    // The scene already holds the sky and OpenGL's cleared depth: draw over it.
    const bool clear = role != PassRole::Cutout && !scene;
    list->OMSetRenderTargets(1, &rtv, TRUE, &dsv);
    if (clear) {
        list->ClearRenderTargetView(rtv, renderer->phase0Replay ? renderer->viewProjection + 16 : kClearColor, 0, nullptr);
        list->ClearDepthStencilView(dsv, D3D12_CLEAR_FLAG_DEPTH, 1.0f, 0, 0, nullptr);
    }
    if (role == PassRole::ClearOnly) {
        return;
    }
    ID3D12DescriptorHeap* heaps[] = {renderer->srvHeap};
    list->SetDescriptorHeaps(1, heaps);
    list->SetGraphicsRootSignature(renderer->rootSignature);
    ID3D12PipelineState* custom = packPipeline(renderer, role == PassRole::Opaque ? 0 : 1);
    if (scene) list->SetPipelineState(flippedTerrainPipeline(renderer, role == PassRole::Opaque));
    else list->SetPipelineState(custom ? custom : renderer->terrainEffectsActive
            ?(role==PassRole::Opaque?renderer->opaquePipeline:renderer->cutoutPipeline)
            :(role==PassRole::Opaque?renderer->fastOpaquePipeline:renderer->fastCutoutPipeline));
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    const D3D12_VIEWPORT viewport = {0.0f, 0.0f, static_cast<float>(renderer->width),
            static_cast<float>(renderer->height), 0.0f, 1.0f};
    const D3D12_RECT scissor = {0, 0, static_cast<LONG>(renderer->width), static_cast<LONG>(renderer->height)};
    list->RSSetViewports(1, &viewport);
    list->RSSetScissorRects(1, &scissor);
    float frame[28];
    std::memcpy(frame, renderer->viewProjection, sizeof(frame));
    if (scene) frame[23] = 1.0f; // fogParams.w: mirror clip-space Y in vsMain
    list->SetGraphicsRoot32BitConstants(0, 28, frame, 0);
    list->SetGraphicsRootConstantBufferView(3,renderer->slots[renderer->slotIndex].passConstants->GetGPUVirtualAddress()+kMaxExtensionPasses*1024);
    list->SetGraphicsRootDescriptorTable(2, renderer->srvHeap->GetGPUDescriptorHandleForHeapStart());
}

bool prepareTerrainIndirectCommands(InteropRenderer* renderer, FrameSlot& slot, bool drawTerrain,
        bool useExecuteIndirect) {
    slot.indirectReady = false;
    slot.opaqueIndirectCount = 0;
    slot.cutoutIndirectCount = 0;
    slot.opaqueIndirectOffset = 0;
    slot.cutoutIndirectOffset = 0;
    if (!useExecuteIndirect || renderer->terrainCommandSignature == nullptr
            || slot.uploadBuffer == nullptr || slot.uploadMapped == nullptr) {
        return false;
    }

    if (!drawTerrain) {
        slot.indirectReady = true;
        return true;
    }

    const UINT opaqueCount = renderer->visibleOpaqueDraws;
    const UINT cutoutCount = renderer->visibleCutoutDraws;

    const UINT64 commandCount = static_cast<UINT64>(opaqueCount) + cutoutCount;
    if (commandCount == 0) {
        slot.indirectReady = true;
        return true;
    }
    if (commandCount > (std::numeric_limits<UINT64>::max() / sizeof(TerrainIndirectCommand))) {
        return false;
    }

    const UINT64 commandBytes = commandCount * sizeof(TerrainIndirectCommand);
    const UINT64 startOffset = alignUp(slot.uploadOffset, 256);
    if (startOffset > slot.uploadCapacity || commandBytes > slot.uploadCapacity - startOffset) {
        return false;
    }

    slot.opaqueIndirectOffset = startOffset;
    slot.cutoutIndirectOffset = startOffset + static_cast<UINT64>(opaqueCount) * sizeof(TerrainIndirectCommand);
    slot.opaqueIndirectCount = opaqueCount;
    slot.cutoutIndirectCount = cutoutCount;

    auto* commands = reinterpret_cast<TerrainIndirectCommand*>(slot.uploadMapped + startOffset);
    const UINT atlasIndex = renderer->atlasIndex;
    UINT opaqueIndex = 0;
    UINT cutoutIndex = opaqueCount;
    auto writeCommand = [&](TerrainIndirectCommand& command, const VisibleSection& entry,
            const TerrainSection* section, UINT layer, UINT start, UINT count) {
        command = {};
        command.vertexView = section->vertexView;
        command.indexView = section->indexView;
        std::memcpy(&command.constants[0], &entry.offset[0], sizeof(float));
        std::memcpy(&command.constants[1], &entry.offset[1], sizeof(float));
        std::memcpy(&command.constants[2], &entry.offset[2], sizeof(float));
        std::memcpy(&command.constants[3], &kLayerAlphaCutoff[layer], sizeof(float));
        command.constants[4] = atlasIndex;
        command.draw.IndexCountPerInstance = count;
        command.draw.InstanceCount = 1;
        command.draw.StartIndexLocation = start;
        command.draw.BaseVertexLocation = 0;
        command.draw.StartInstanceLocation = 0;
    };

    for (const VisibleSection& entry : renderer->visible) {
        const TerrainSection* section = entry.section;
        for (UINT layer = 0; layer < kCulledLayers; ++layer) {
            if (section->layerIndexCounts[layer] == 0) continue;
            UINT& next = layer == 0 ? opaqueIndex : cutoutIndex;
            forEachFaceRun(section, layer, entry.faceMask[layer], [&](UINT start, UINT count) {
                writeCommand(commands[next++], entry, section, layer, start, count);
            });
        }
    }

    slot.uploadOffset = startOffset + commandBytes;
    slot.indirectReady = true;
    return true;
}

bool recordTerrainList(InteropRenderer* renderer, ID3D12CommandAllocator* allocator,
        ID3D12GraphicsCommandList* list, PassRole role) {
    if (FAILED(allocator->Reset()) || FAILED(list->Reset(allocator, nullptr))) {
        return false;
    }
    if (renderer->profiling && role != PassRole::Cutout && !renderer->shadowRecorded)
        list->EndQuery(renderer->timestampHeap, D3D12_QUERY_TYPE_TIMESTAMP, renderer->slotIndex * 2);
    beginTerrainPass(renderer, list, role);
    const UINT firstLayer = role == PassRole::Opaque ? 0 : 1;
    const UINT lastLayer = role == PassRole::Opaque ? 1 : 3;
    if (role != PassRole::ClearOnly) {
        FrameSlot& slot = renderer->slots[renderer->slotIndex];
        const UINT indirectCount = role == PassRole::Opaque
                ? slot.opaqueIndirectCount : slot.cutoutIndirectCount;
        const UINT64 indirectOffset = role == PassRole::Opaque
                ? slot.opaqueIndirectOffset : slot.cutoutIndirectOffset;
        if (slot.indirectReady && renderer->terrainCommandSignature != nullptr) {
            if (indirectCount > 0) {
                list->ExecuteIndirect(renderer->terrainCommandSignature, indirectCount,
                        slot.uploadBuffer, indirectOffset, nullptr, 0);
            }
        } else {
            const UINT atlasIndex = renderer->atlasIndex;
            list->SetGraphicsRoot32BitConstants(1, 1, &atlasIndex, 4);
            for (const VisibleSection& entry : renderer->visible) {
                const TerrainSection* section = entry.section;
                bool bound = false;
                for (UINT layer = firstLayer; layer < lastLayer; ++layer) {
                    if (section->layerIndexCounts[layer] == 0) {
                        continue;
                    }
                    if (!bound) {
                        list->IASetVertexBuffers(0, 1, &section->vertexView);
                        list->IASetIndexBuffer(&section->indexView);
                        list->SetGraphicsRoot32BitConstants(1, 3, entry.offset, 0);
                        bound = true;
                    }
                    list->SetGraphicsRoot32BitConstants(1, 1, &kLayerAlphaCutoff[layer], 3);
                    forEachFaceRun(section, layer, entry.faceMask[layer], [&](UINT start, UINT count) {
                        list->DrawIndexedInstanced(count, 1, start, 0, 0);
                    });
                }
            }
        }
    }
    return SUCCEEDED(list->Close());
}

// Grava opaco na thread de render e cutout em paralelo na thread de gravação.
bool recordTerrain(InteropRenderer* renderer, FrameSlot& slot) {
    const PassRole baseRole = renderer->visibleOpaqueDraws ? PassRole::Opaque : PassRole::ClearOnly;
    if (!renderer->visibleCutoutDraws) {
        return recordTerrainList(renderer, slot.opaque, renderer->opaqueList, baseRole);
    }
    if (!renderer->workerRunning || slot.indirectReady || baseRole == PassRole::ClearOnly) {
        // Two ExecuteIndirect calls do not justify waking and joining a recording worker.
        return recordTerrainList(renderer, slot.opaque, renderer->opaqueList, baseRole)
                && recordTerrainList(renderer, slot.cutout, renderer->cutoutList, PassRole::Cutout);
    }
    RecordWorker& worker = renderer->worker;
    {
        std::lock_guard<std::mutex> lock(worker.mutex);
        worker.slot = &slot;
        worker.pending = true;
    }
    worker.condition.notify_all();
    const bool opaque = recordTerrainList(renderer, slot.opaque, renderer->opaqueList, PassRole::Opaque);
    std::unique_lock<std::mutex> lock(worker.mutex);
    worker.condition.wait(lock, [&worker] { return !worker.pending; });
    return opaque && worker.result;
}

bool submitUploads(InteropRenderer* renderer) {
    if (!renderer->uploadOpen) {
        return true;
    }
    if (!renderer->uploadBarriers.empty()) {
        renderer->uploadList->ResourceBarrier(static_cast<UINT>(renderer->uploadBarriers.size()),
                renderer->uploadBarriers.data());
        renderer->uploadBarriers.clear();
    }
    for (ArenaPage* page : renderer->uploadPages) {
        const D3D12_RESOURCE_BARRIER barrier = transition(page->resource,
                D3D12_RESOURCE_STATE_COPY_DEST, kTerrainBufferState);
        renderer->uploadList->ResourceBarrier(1, &barrier);
        page->state = kTerrainBufferState;
        page->uploadQueued = false;
    }
    renderer->uploadPages.clear();
    renderer->uploadOpen = false;
    if (FAILED(renderer->uploadList->Close())) {
        return false;
    }
    // Submissão separada: os buffers decaem para COMMON antes de serem lidos pelas listas de terreno.
    ID3D12CommandList* lists[] = {renderer->uploadList};
    renderer->queue->ExecuteCommandLists(1, lists);
    return true;
}

bool copyToInteropTexture(InteropRenderer* renderer, bool exportDepth = true) {
    if (renderer->d3d11On12 == nullptr) return false; // DX12 alone always selects the native bridge
    // Both APIs submit to the same queue. Acquire/release plus Flush preserve GPU order;
    // a CPU wait before this copy serializes the renderer unnecessarily.
    ID3D11Resource* wrapped[] = {renderer->wrappedColor, renderer->wrappedDepth};
    const UINT count = exportDepth ? 2 : 1;
    renderer->d3d11On12->AcquireWrappedResources(wrapped, count);
    if(!renderer->colorAlias)renderer->d3d11Context->CopyResource(renderer->interopTexture, renderer->wrappedColor);
    if (exportDepth) renderer->d3d11Context->CopyResource(renderer->interopDepth, renderer->wrappedDepth);
    if (renderer->colorAlias) {
        if (exportDepth) renderer->d3d11On12->ReleaseWrappedResources(wrapped + 1, 1);
        renderer->colorAcquired = true;
    } else {
        renderer->d3d11On12->ReleaseWrappedResources(wrapped, count);
    }
    renderer->d3d11Context->Flush();
    return SUCCEEDED(renderer->d3d11Device->GetDeviceRemovedReason());
}

// GL has completed its writes and released the WGL lock. An aliased color target
// normally remains acquired from the preceding export; only depth needs acquiring then.
bool importScene(InteropRenderer* renderer) {
    if (renderer->d3d11On12 == nullptr) return false;
    ID3D11Resource* wrapped[] = {renderer->wrappedColor, renderer->wrappedDepth};
    const UINT first = renderer->colorAcquired ? 1u : 0u;
    renderer->d3d11On12->AcquireWrappedResources(wrapped + first, 2 - first);
    if (!renderer->colorAlias)
        renderer->d3d11Context->CopyResource(renderer->wrappedColor, renderer->interopTexture);
    renderer->d3d11Context->CopyResource(renderer->wrappedDepth, renderer->interopDepth);
    renderer->d3d11On12->ReleaseWrappedResources(wrapped, 2);
    renderer->colorAcquired = false;
    renderer->d3d11Context->Flush();
    return SUCCEEDED(renderer->d3d11Device->GetDeviceRemovedReason());
}

// Depth bridge ownership. On this path WGL still synchronizes through D3D11On12 (its lock is what
// transfers the image between the APIs), but depth moves without D3D11 copies: D3D12 copies or
// samples the R32F bridge directly. The bridge, like the aliased color, is acquired by D3D11On12
// whenever OpenGL may lock it and released before D3D12 touches it; it rests in COMMON.
void releaseBridgeInterop(InteropRenderer* r) {
    ID3D11Resource* wrapped[3];
    UINT count = 0;
    if (r->colorAcquired) wrapped[count++] = r->wrappedColor;
    if (r->depthBridgeAcquired) wrapped[count++] = r->wrappedDepthBridge;
    if (r->worldOutputAcquired) wrapped[count++] = r->wrappedWorldOutput;
    if (count == 0 || r->d3d11On12 == nullptr) return;
    r->d3d11On12->ReleaseWrappedResources(wrapped, count);
    r->d3d11Context->Flush();
    r->colorAcquired = r->depthBridgeAcquired = r->worldOutputAcquired = false;
}

bool acquireBridgeInterop(InteropRenderer* r) {
    if (r->d3d11On12 == nullptr) return true; // no OpenGL consumer to hand the images to
    ID3D11Resource* wrapped[3];
    UINT count = 0;
    if (!r->colorAcquired) wrapped[count++] = r->wrappedColor;
    if (!r->depthBridgeAcquired) wrapped[count++] = r->wrappedDepthBridge;
    if (!r->worldOutputAcquired && r->wrappedWorldOutput) wrapped[count++] = r->wrappedWorldOutput;
    if (count > 0) {
        r->d3d11On12->AcquireWrappedResources(wrapped, count);
        r->d3d11Context->Flush();
        r->colorAcquired = r->depthBridgeAcquired = true;
        r->worldOutputAcquired = r->wrappedWorldOutput != nullptr;
    }
    return SUCCEEDED(r->d3d11Device->GetDeviceRemovedReason());
}

// Translucency depth-tests against the imported scene. World passes only sample the bridge.
bool importTranslucentDepth(InteropRenderer* r, FrameSlot& slot) {
    releaseBridgeInterop(r);
    auto* list = r->bridgeBeginList;
    if (FAILED(slot.bridgeBegin->Reset()) || FAILED(list->Reset(slot.bridgeBegin, nullptr))) return false;
    D3D12_RESOURCE_BARRIER copy[] = {
        transition(r->depthBridge, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_SOURCE),
        transition(r->depthTarget, D3D12_RESOURCE_STATE_DEPTH_WRITE, D3D12_RESOURCE_STATE_COPY_DEST)
    };
    list->ResourceBarrier(ARRAYSIZE(copy), copy);
    list->CopyResource(r->depthTarget, r->depthBridge);
    for (auto& barrier : copy) std::swap(barrier.Transition.StateBefore, barrier.Transition.StateAfter);
    list->ResourceBarrier(ARRAYSIZE(copy), copy);
    if (FAILED(list->Close())) return false;
    ID3D12CommandList* lists[] = {list};
    r->queue->ExecuteCommandLists(1, lists);
    return true;
}

// Epilogue: optionally exports the native depth into the bridge (a D3D12 copy instead of a D3D11
// one), returns the bridge to COMMON and hands both images to D3D11On12 for the next WGL lock.
bool bridgeEnd(InteropRenderer* r, FrameSlot& slot, bool exportDepth) {
    if (!r->directBridge) return true;
    if (backendOwnsImages(r)) exportDepth = false; // nobody samples the bridge after this frame
    if (exportDepth) {
        auto* list = r->bridgeEndList;
        if (FAILED(slot.bridgeEnd->Reset()) || FAILED(list->Reset(slot.bridgeEnd, nullptr))) return false;
        D3D12_RESOURCE_BARRIER copy[] = {
            transition(r->depthTarget, D3D12_RESOURCE_STATE_DEPTH_WRITE, D3D12_RESOURCE_STATE_COPY_SOURCE),
            transition(r->depthBridge, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_DEST)
        };
        list->ResourceBarrier(ARRAYSIZE(copy), copy);
        list->CopyResource(r->depthBridge, r->depthTarget);
        for (auto& barrier : copy) std::swap(barrier.Transition.StateBefore, barrier.Transition.StateAfter);
        list->ResourceBarrier(ARRAYSIZE(copy), copy);
        if (FAILED(list->Close())) return false;
        ID3D12CommandList* lists[] = {list};
        r->queue->ExecuteCommandLists(1, lists);

    }
    return backendOwnsImages(r) ? true : acquireBridgeInterop(r);
}

bool recordExtensionPasses(InteropRenderer* renderer, FrameSlot& slot, UINT64 frameIndex,
        float elapsedSeconds, const float* uniforms, ID3D12QueryHeap* timestamps = nullptr, UINT firstQuery = 0,
        bool bridgeDepth = false) {
    if (renderer->extensionPasses.empty()) {
        return true;
    }
    if (FAILED(slot.extension->Reset()) || FAILED(renderer->extensionList->Reset(slot.extension, nullptr))) {
        return false;
    }
    ID3D12GraphicsCommandList* list = renderer->extensionList;
    if (timestamps) list->EndQuery(timestamps, D3D12_QUERY_TYPE_TIMESTAMP, firstQuery + 1);
    ID3D12DescriptorHeap* heaps[] = {renderer->extensionSrvHeap};
    list->SetDescriptorHeaps(1, heaps);
    list->SetGraphicsRootSignature(renderer->extensionRootSignature);
    const D3D12_VIEWPORT viewport = {0.0f, 0.0f, static_cast<float>(renderer->width),
            static_cast<float>(renderer->height), 0.0f, 1.0f};
    const D3D12_RECT scissor = {0, 0, static_cast<LONG>(renderer->width), static_cast<LONG>(renderer->height)};
    list->RSSetViewports(1, &viewport);
    list->RSSetScissorRects(1, &scissor);
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    const D3D12_RESOURCE_BARRIER forSampling[] = {
        transition(renderer->colorTarget,D3D12_RESOURCE_STATE_RENDER_TARGET,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE),
        transition(renderer->depthTarget,D3D12_RESOURCE_STATE_DEPTH_WRITE,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE)
    };
    list->ResourceBarrier(ARRAYSIZE(forSampling),forSampling);

    const D3D12_CPU_DESCRIPTOR_HANDLE rtvBase =
            renderer->extensionRtvHeap->GetCPUDescriptorHandleForHeapStart();
    const D3D12_GPU_DESCRIPTOR_HANDLE srvBase =
            renderer->extensionSrvHeap->GetGPUDescriptorHandleForHeapStart();
    UINT inputDescriptorIndex = 0;
    UINT outputIndex = 0;
    for (UINT index = 0; index < renderer->extensionPasses.size(); ++index) {
        outputIndex = (index & 1u) + (renderer->extensionPasses[index].hdr ? kLdrPassTargets : 0u);
        ID3D12Resource* output = renderer->extensionTargets[outputIndex];
        D3D12_CPU_DESCRIPTOR_HANDLE outputRtv = rtvBase;
        outputRtv.ptr += static_cast<SIZE_T>(outputIndex) * renderer->extensionRtvIncrement;
        D3D12_GPU_DESCRIPTOR_HANDLE inputSrv = srvBase;
        inputSrv.ptr += (static_cast<UINT64>(inputDescriptorIndex) * kPassInputCount + (bridgeDepth ? kPassInputBankSize : 0u))
                * renderer->extensionSrvIncrement;

        const D3D12_RESOURCE_BARRIER toRenderTarget = transition(output,
                D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE, D3D12_RESOURCE_STATE_RENDER_TARGET);
        list->ResourceBarrier(1, &toRenderTarget);
        list->OMSetRenderTargets(1, &outputRtv, FALSE, nullptr);
        list->SetPipelineState(renderer->extensionPasses[index].pipeline);
        list->SetGraphicsRootDescriptorTable(1, inputSrv);
        float constants[kPassConstantCount] = {};
        constants[0] = elapsedSeconds;
        constants[1] = static_cast<float>(renderer->width);
        constants[2] = static_cast<float>(renderer->height);
        constants[3] = static_cast<float>(frameIndex);
        std::memcpy(constants + 4, uniforms + index * kPassUniformFloatCount,
                kPassUniformFloatCount * sizeof(float));
        const UINT64 constantOffset = static_cast<UINT64>(index) * 1024;
        std::memcpy(slot.passConstantsMapped + constantOffset, constants, sizeof(constants));
        list->SetGraphicsRootConstantBufferView(0, slot.passConstants->GetGPUVirtualAddress() + constantOffset);
        list->DrawInstanced(3, 1, 0, 0);
        const D3D12_RESOURCE_BARRIER toShaderResource = transition(output,
                D3D12_RESOURCE_STATE_RENDER_TARGET, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        list->ResourceBarrier(1, &toShaderResource);
        inputDescriptorIndex = outputIndex + 1;
    }

    ID3D12Resource* finalPass = renderer->extensionTargets[outputIndex];
    const D3D12_RESOURCE_BARRIER toCopy[] = {
        transition(renderer->colorTarget, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                D3D12_RESOURCE_STATE_COPY_DEST),
        transition(finalPass, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE, D3D12_RESOURCE_STATE_COPY_SOURCE)
    };
    list->ResourceBarrier(ARRAYSIZE(toCopy), toCopy);
    list->CopyResource(renderer->colorTarget, finalPass);
    const D3D12_RESOURCE_BARRIER restore[] = {
        transition(renderer->colorTarget, D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_STATE_RENDER_TARGET),
        transition(finalPass, D3D12_RESOURCE_STATE_COPY_SOURCE, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE),
        transition(renderer->depthTarget,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,D3D12_RESOURCE_STATE_DEPTH_WRITE)
    };
    list->ResourceBarrier(ARRAYSIZE(restore), restore);
    if (timestamps) {
        list->EndQuery(timestamps, D3D12_QUERY_TYPE_TIMESTAMP, firstQuery + 2);
        list->ResolveQueryData(timestamps, D3D12_QUERY_TYPE_TIMESTAMP, firstQuery, 3,
                renderer->worldTimestampReadback, firstQuery * sizeof(UINT64));
    }
    return SUCCEEDED(list->Close());
}



// ---- World graph -------------------------------------------------------------------------------
bool graphFormat(const std::string& name, DXGI_FORMAT* format) {
    static const std::pair<const char*, DXGI_FORMAT> formats[] = {
        {"rgba8", DXGI_FORMAT_R8G8B8A8_UNORM}, {"rgba16f", DXGI_FORMAT_R16G16B16A16_FLOAT},
        {"rgba32f", DXGI_FORMAT_R32G32B32A32_FLOAT}, {"r11g11b10f", DXGI_FORMAT_R11G11B10_FLOAT},
        {"rg16f", DXGI_FORMAT_R16G16_FLOAT}, {"r16f", DXGI_FORMAT_R16_FLOAT}, {"r32f", DXGI_FORMAT_R32_FLOAT},
        {"rgba16", DXGI_FORMAT_R16G16B16A16_UNORM}, {"rg8", DXGI_FORMAT_R8G8_UNORM}, {"r8", DXGI_FORMAT_R8_UNORM}};
    for (const auto& entry : formats) {
        if (name == entry.first) { *format = entry.second; return true; }
    }
    return false;
}

// "// direct:" lines as whitespace/comma separated tokens, the directive name first.
std::vector<std::vector<std::string>> graphDirectives(const std::string& source) {
    std::vector<std::vector<std::string>> result;
    constexpr char prefix[] = "// direct:";
    size_t position = 0;
    while (position < source.size()) {
        size_t end = source.find('\n', position);
        if (end == std::string::npos) end = source.size();
        if (source.compare(position, sizeof(prefix) - 1, prefix) == 0) {
            std::vector<std::string> tokens;
            std::string token;
            for (size_t i = position + sizeof(prefix) - 1; i <= end; ++i) {
                const char c = i < end ? source[i] : ' ';
                if (c == ' ' || c == '\t' || c == ',' || c == '\r') {
                    if (!token.empty()) { tokens.push_back(token); token.clear(); }
                } else {
                    token += c;
                }
            }
            if (!tokens.empty()) result.push_back(tokens);
        }
        position = end + 1;
    }
    return result;
}

bool parseIndex(const std::string& text, int limit, int* value) {
    if (text.empty() || text.size() > 2) return false;
    int result = 0;
    for (char c : text) {
        if (c < '0' || c > '9') return false;
        result = result * 10 + (c - '0');
    }
    if (result >= limit) return false;
    *value = result;
    return true;
}

bool parseWorldPass(const std::string& source, ExtensionPass& pass, PackBufferSpec (&specs)[kPackBuffers],
        bool& terrainDepth, std::string& error) {
    pass.hdr = source.compare(0, sizeof(kHdrPassDirective) - 1, kHdrPassDirective) == 0;
    bool outputsDeclared = false;
    for (const auto& directive : graphDirectives(source)) {
        const std::string& kind = directive[0];
        if (kind == "buffer") {
            int index = -1;
            if (directive.size() < 3 || !parseIndex(directive[1], kPackBuffers, &index)) {
                error = "buffer: expected an index 0-7 and a format";
                return false;
            }
            PackBufferSpec spec;
            spec.declared = true;
            if (!graphFormat(directive[2], &spec.format)) { error = "unknown buffer format " + directive[2]; return false; }
            for (size_t i = 3; i < directive.size(); ++i) {
                const std::string& option = directive[i];
                if (option == "history") spec.history = true;
                else if (option == "clear") spec.clear = true;
                else if (option.rfind("scale=", 0) == 0) {
                    char* end = nullptr;
                    spec.scale = std::strtof(option.c_str() + 6, &end);
                    if (end == option.c_str() + 6 || *end != 0 || !(spec.scale >= 0.125f && spec.scale <= 1.0f)) {
                        error = "buffer scale must be between 0.125 and 1";
                        return false;
                    }
                } else {
                    error = "unknown buffer option " + option;
                    return false;
                }
            }
            if (specs[index].declared && !(specs[index] == spec)) {
                error = "buffer " + directive[1] + " is declared differently by two passes";
                return false;
            }
            specs[index] = spec;
        } else if (kind == "outputs") {
            outputsDeclared = true;
            pass.outputCount = 0;
            pass.writesColor = false;
            for (size_t i = 1; i < directive.size(); ++i) {
                if (pass.outputCount == 4) { error = "a pass writes at most four targets"; return false; }
                int output = -1;
                if (directive[i] == "color") {
                    if (pass.outputCount != 0) { error = "color must be the first output"; return false; }
                    pass.writesColor = true;
                } else if (!parseIndex(directive[i], kPackBuffers, &output)) {
                    error = "unknown output " + directive[i];
                    return false;
                }
                for (UINT j = 0; j < pass.outputCount; ++j) {
                    if (pass.outputs[j] == output) { error = "duplicate output " + directive[i]; return false; }
                }
                pass.outputs[pass.outputCount++] = output;
            }
            if (pass.outputCount == 0) { error = "outputs: expected at least one target"; return false; }
        } else if (kind == "compute") {
            pass.compute = true;
        } else if (kind == "terrain-depth") {
            terrainDepth = true;
        } else if (kind != "fullscreen-vertex" && kind.rfind("target=", 0) != 0) {
            error = "unknown directive " + kind;
            return false;
        }
    }
    if (!outputsDeclared) {
        pass.outputCount = 1;
        pass.outputs[0] = -1;
        pass.writesColor = true;
    }
    if (pass.compute && pass.writesColor) { error = "compute passes write pack buffers only"; return false; }
    return true;
}

void releaseGraphBuffers(InteropRenderer* r) {
    auto& g = r->graph;
    g.descriptorKeys.fill(0);
    for (UINT i = 0; i < kPackBuffers; ++i) {
        release(g.buffers[i][0]);
        release(g.buffers[i][1]);
        g.width[i] = g.height[i] = 0;
        g.uav[i] = false;
    }
    release(g.terrainDepthSnapshot);
}

void releaseGraph(InteropRenderer* r) {
    auto& g = r->graph;
    releaseGraphBuffers(r);
    for (UINT slot = 0; slot < kFramesInFlight; ++slot) {
        if (g.constants[slot] && g.constantsMapped[slot]) g.constants[slot]->Unmap(0, nullptr);
        g.constantsMapped[slot] = nullptr;
        release(g.constants[slot]);
    }
    release(g.srvHeap);
    release(g.rtvHeap);
    release(g.rootSignature);
}

bool createGraphObjects(InteropRenderer* r) {
    auto& g = r->graph;
    if (!g.rootSignature) {
        D3D12_DESCRIPTOR_RANGE ranges[2] = {};
        ranges[0].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        ranges[0].NumDescriptors = kGraphSrvs;
        ranges[1].RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
        ranges[1].NumDescriptors = kGraphUavs;
        D3D12_ROOT_PARAMETER parameters[4] = {};
        parameters[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
        parameters[0].Descriptor.ShaderRegister = 0;
        parameters[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
        parameters[1].Constants.ShaderRegister = 1;
        parameters[1].Constants.Num32BitValues = kGraphRootConstants;
        for (UINT i = 0; i < 2; ++i) {
            parameters[2 + i].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
            parameters[2 + i].DescriptorTable.NumDescriptorRanges = 1;
            parameters[2 + i].DescriptorTable.pDescriptorRanges = &ranges[i];
        }
        for (auto& parameter : parameters) parameter.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        D3D12_STATIC_SAMPLER_DESC samplers[2] = {};
        for (UINT i = 0; i < 2; ++i) {
            samplers[i].Filter = i == 0 ? D3D12_FILTER_MIN_MAG_MIP_LINEAR : D3D12_FILTER_MIN_MAG_MIP_POINT;
            samplers[i].AddressU = samplers[i].AddressV = samplers[i].AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
            samplers[i].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
            samplers[i].MaxLOD = D3D12_FLOAT32_MAX;
            samplers[i].ShaderRegister = i;
            samplers[i].ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        }
        D3D12_ROOT_SIGNATURE_DESC description = {ARRAYSIZE(parameters), parameters, ARRAYSIZE(samplers), samplers,
                D3D12_ROOT_SIGNATURE_FLAG_NONE};
        ID3DBlob* serialized = nullptr;
        ID3DBlob* errors = nullptr;
        HRESULT result = D3D12SerializeRootSignature(&description, D3D_ROOT_SIGNATURE_VERSION_1, &serialized, &errors);
        if (SUCCEEDED(result)) {
            result = r->device->CreateRootSignature(0, serialized->GetBufferPointer(), serialized->GetBufferSize(),
                    IID_PPV_ARGS(&g.rootSignature));
        }
        release(errors);
        release(serialized);
        if (FAILED(result)) return false;
    }
    if (!g.srvHeap) {
        const D3D12_DESCRIPTOR_HEAP_DESC srv = {D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,
                kFramesInFlight * kMaxWorldPasses * kGraphTable, D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE, 0};
        const D3D12_DESCRIPTOR_HEAP_DESC rtv = {D3D12_DESCRIPTOR_HEAP_TYPE_RTV, kPackBuffers * 2, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, 0};
        if (FAILED(r->device->CreateDescriptorHeap(&srv, IID_PPV_ARGS(&g.srvHeap)))
                || FAILED(r->device->CreateDescriptorHeap(&rtv, IID_PPV_ARGS(&g.rtvHeap)))) {
            release(g.srvHeap);
            release(g.rtvHeap);
            return false;
        }
        g.srvIncrement = r->device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
        g.rtvIncrement = r->device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_RTV);
    }
    for (UINT slot = 0; slot < kFramesInFlight; ++slot) {
        if (g.constants[slot]) continue;
        void* mapped = nullptr;
        const D3D12_RANGE noRead = {0, 0};
        if (!createBuffer(r, D3D12_HEAP_TYPE_UPLOAD, kMaxWorldPasses * 1024, D3D12_RESOURCE_STATE_GENERIC_READ, &g.constants[slot])
                || FAILED(g.constants[slot]->Map(0, &noRead, &mapped))) {
            release(g.constants[slot]);
            return false;
        }
        g.constantsMapped[slot] = static_cast<uint8_t*>(mapped);
    }
    return true;
}

// Size-dependent resources of the configured graph (window size times each buffer's scale).
bool allocateGraphBuffers(InteropRenderer* r, std::string& error) {
    auto& g = r->graph;
    releaseGraphBuffers(r);
    if (!g.rtvHeap) return true; // no graph configured yet
    D3D12_HEAP_PROPERTIES heap = {};
    heap.Type = D3D12_HEAP_TYPE_DEFAULT;
    for (UINT i = 0; i < kPackBuffers; ++i) {
        const PackBufferSpec& spec = g.specs[i];
        if (!spec.declared) continue;
        const UINT width = (std::max)(1u, static_cast<UINT>(std::lround(r->width * spec.scale)));
        const UINT height = (std::max)(1u, static_cast<UINT>(std::lround(r->height * spec.scale)));
        D3D12_FEATURE_DATA_FORMAT_SUPPORT support = {spec.format};
        const bool uav = SUCCEEDED(r->device->CheckFeatureSupport(D3D12_FEATURE_FORMAT_SUPPORT, &support, sizeof(support)))
                && (support.Support2 & D3D12_FORMAT_SUPPORT2_UAV_TYPED_STORE) != 0;
        D3D12_RESOURCE_DESC description = {D3D12_RESOURCE_DIMENSION_TEXTURE2D, 0, width, height, 1, 1, spec.format, {1, 0},
                D3D12_TEXTURE_LAYOUT_UNKNOWN, D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET
                        | (uav ? D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS : D3D12_RESOURCE_FLAG_NONE)};
        D3D12_CLEAR_VALUE clear = {};
        clear.Format = spec.format;
        for (UINT copy = 0; copy < (spec.history ? 2u : 1u); ++copy) {
            if (FAILED(r->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &description, kGraphRead, &clear,
                    IID_PPV_ARGS(&g.buffers[i][copy])))) {
                error = "pack buffer " + std::to_string(i) + " could not be allocated";
                releaseGraphBuffers(r);
                return false;
            }
            auto rtv = g.rtvHeap->GetCPUDescriptorHandleForHeapStart();
            rtv.ptr += static_cast<SIZE_T>(i * 2 + copy) * g.rtvIncrement;
            r->device->CreateRenderTargetView(g.buffers[i][copy], nullptr, rtv);
        }
        g.width[i] = width;
        g.height[i] = height;
        g.uav[i] = uav;
    }
    if (g.terrainDepth) {
        D3D12_RESOURCE_DESC description = {D3D12_RESOURCE_DIMENSION_TEXTURE2D, 0, r->width, r->height, 1, 1, DXGI_FORMAT_R32_FLOAT,
                {1, 0}, D3D12_TEXTURE_LAYOUT_UNKNOWN, D3D12_RESOURCE_FLAG_NONE};
        if (FAILED(r->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &description, kGraphRead, nullptr,
                IID_PPV_ARGS(&g.terrainDepthSnapshot)))) {
            error = "terrain depth snapshot could not be allocated";
            releaseGraphBuffers(r);
            return false;
        }
    }
    g.parity = 0;
    g.needsInitialClear = true;
    return SUCCEEDED(r->device->GetDeviceRemovedReason());
}

void throwIllegalArgument(JNIEnv* env, const std::string& message) {
    if (env->ExceptionCheck()) return;
    jclass type = env->FindClass("java/lang/IllegalArgumentException");
    if (type) { env->ThrowNew(type, message.c_str()); env->DeleteLocalRef(type); }
}

// What a compiled world-pass stage binds at t1 (space 0), the scene depth. Failed reflection counts as Other.
constexpr char kSceneDepthRaw[] = "DirectSceneDepthRaw";
enum class DepthBinding { None, Wrapped, Other };
DepthBinding depthBinding(ID3DBlob* code) {
    ID3D12ShaderReflection* reflection = nullptr;
    if (FAILED(D3DReflect(code->GetBufferPointer(), code->GetBufferSize(), IID_PPV_ARGS(&reflection)))) return DepthBinding::Other;
    D3D12_SHADER_DESC description = {};
    DepthBinding result = FAILED(reflection->GetDesc(&description)) ? DepthBinding::Other : DepthBinding::None;
    for (UINT i = 0; i < description.BoundResources && result != DepthBinding::Other; ++i) {
        D3D12_SHADER_INPUT_BIND_DESC binding = {};
        if (FAILED(reflection->GetResourceBindingDesc(i, &binding))) { result = DepthBinding::Other; break; }
        const bool srv = binding.Type == D3D_SIT_TEXTURE || binding.Type == D3D_SIT_TBUFFER
                || binding.Type == D3D_SIT_STRUCTURED || binding.Type == D3D_SIT_BYTEADDRESS;
        // BindCount 0: an unbounded array.
        if (!srv || binding.Space != 0 || binding.BindPoint > 1
                || (binding.BindCount != 0 && binding.BindPoint + binding.BindCount <= 1)) continue;
        result = std::strcmp(binding.Name, kSceneDepthRaw) == 0 ? DepthBinding::Wrapped : DepthBinding::Other;
    }
    release(reflection);
    return result;
}

bool configureWorldGraph(InteropRenderer* r, const std::vector<std::string>& sources, JNIEnv* env) {
    if (sources.empty() || sources.size() > kMaxWorldPasses) {
        throwIllegalArgument(env, "Direct supports 1-16 world passes.");
        return false;
    }
    PackBufferSpec specs[kPackBuffers];
    bool terrainDepth = false;
    std::vector<ExtensionPass> candidates;
    for (size_t index = 0; index < sources.size(); ++index) {
        ExtensionPass pass{sources[index], nullptr, false};
        std::string error;
        if (!parseWorldPass(sources[index], pass, specs, terrainDepth, error)) {
            throwIllegalArgument(env, "World pass " + std::to_string(index) + ": " + error);
            return false;
        }
        candidates.push_back(pass);
    }
    for (size_t index = 0; index < candidates.size(); ++index) {
        const ExtensionPass& pass = candidates[index];
        float scale = pass.writesColor ? 1.0f : -1.0f;
        for (UINT j = 0; j < pass.outputCount; ++j) {
            const int output = pass.outputs[j];
            if (output < 0) continue;
            if (!specs[output].declared) {
                throwIllegalArgument(env, "World pass " + std::to_string(index) + " writes undeclared buffer " + std::to_string(output));
                return false;
            }
            if (scale < 0) scale = specs[output].scale;
            if (specs[output].scale != scale) {
                throwIllegalArgument(env, "World pass " + std::to_string(index) + ": all outputs of a pass must have the same size");
                return false;
            }
        }
    }
    for (size_t index = 0; index < candidates.size(); ++index) {
        const ExtensionPass& pass = candidates[index];
        for (UINT j = 0; pass.compute && j < pass.outputCount; ++j) {
            D3D12_FEATURE_DATA_FORMAT_SUPPORT support = {specs[pass.outputs[j]].format};
            if (FAILED(r->device->CheckFeatureSupport(D3D12_FEATURE_FORMAT_SUPPORT, &support, sizeof(support)))
                    || (support.Support2 & D3D12_FORMAT_SUPPORT2_UAV_TYPED_STORE) == 0) {
                throwIllegalArgument(env, "World compute pass " + std::to_string(index) + ": buffer "
                        + std::to_string(pass.outputs[j]) + " format has no typed UAV store on this GPU");
                return false;
            }
        }
    }
    const ExtensionPass& last = candidates.back();
    if (!last.writesColor || last.compute || last.hdr) {
        throwIllegalArgument(env, "The final world pass must write the chain color in rgba8");
        return false;
    }
    if (!createGraphObjects(r)) {
        throwJava(env, "Direct could not create the world graph objects.");
        return false;
    }
    ID3DBlob* vertex = nullptr;
    if (FAILED(D3DCompile(kExtensionVertexShader, sizeof(kExtensionVertexShader) - 1, nullptr, nullptr, nullptr, "vsMain",
            "vs_5_1", D3DCOMPILE_ENABLE_STRICTNESS | D3DCOMPILE_OPTIMIZATION_LEVEL3, 0, &vertex, nullptr))) {
        throwJava(env, "Direct world pass vertex shader compilation failed.");
        return false;
    }
    auto discard = [&]() {
        release(vertex);
        for (auto& pass : candidates) release(pass.pipeline);
    };
    for (size_t index = 0; index < candidates.size(); ++index) {
        ExtensionPass& pass = candidates[index];
        const std::string& source = pass.source;
        const bool customVertex = !pass.compute && hasFullscreenVertexDirective(source);
        const D3D_SHADER_MACRO macros[] = {{"DIRECT_WORLD_GRAPH", "1"}, {pass.compute ? "DIRECT_COMPUTE" : "DIRECT_GRAPHICS", "1"},
                {customVertex ? "DIRECT_FULLSCREEN_VERTEX" : nullptr, customVertex ? "1" : nullptr}, {nullptr, nullptr}};
        auto compileStage = [&](const char* entry, const char* profile, ID3DBlob** blob) {
            ID3DBlob* log = nullptr;
            const HRESULT result = compilePackStage(r, source, macros, entry, profile, kTerrainCompileFlags, blob, &log);
            if (FAILED(result)) {
                throwIllegalArgument(env, "Direct world pass " + std::to_string(index) + " " + entry + " compilation failed: "
                        + (log ? static_cast<const char*>(log->GetBufferPointer()) : ""));
            }
            release(log);
            return SUCCEEDED(result);
        };
        if (pass.compute) {
            ID3DBlob* code = nullptr;
            if (!compileStage("main", "cs_5_1", &code)) { discard(); return false; }
            pass.readsDepth = depthBinding(code) != DepthBinding::None;
            ID3D12ShaderReflection* reflection = nullptr;
            UINT x = 0, y = 0, z = 0;
            if (SUCCEEDED(D3DReflect(code->GetBufferPointer(), code->GetBufferSize(), IID_PPV_ARGS(&reflection)))) {
                reflection->GetThreadGroupSize(&x, &y, &z);
            }
            release(reflection);
            if (x == 0 || y == 0 || z != 1) {
                release(code);
                discard();
                throwIllegalArgument(env, "World compute pass " + std::to_string(index) + " needs [numthreads(x, y, 1)]");
                return false;
            }
            pass.groupX = x;
            pass.groupY = y;
            D3D12_COMPUTE_PIPELINE_STATE_DESC description = {};
            description.pRootSignature = r->graph.rootSignature;
            description.CS = {code->GetBufferPointer(), code->GetBufferSize()};
            const HRESULT result = r->device->CreateComputePipelineState(&description, IID_PPV_ARGS(&pass.pipeline));
            release(code);
            if (FAILED(result)) {
                discard();
                throwJava(env, "Direct world compute pipeline creation failed.");
                return false;
            }
            continue;
        }
        ID3DBlob* passVertex = nullptr;
        ID3DBlob* pixel = nullptr;
        if ((customVertex && !compileStage("passVertex", "vs_5_1", &passVertex)) || !compileStage("main", "ps_5_1", &pixel)) {
            release(passVertex);
            release(pixel);
            discard();
            return false;
        }
        pass.readsDepth = depthBinding(pixel) != DepthBinding::None
                || (passVertex && depthBinding(passVertex) != DepthBinding::None);
        D3D12_GRAPHICS_PIPELINE_STATE_DESC description = {};
        description.pRootSignature = r->graph.rootSignature;
        ID3DBlob* selected = customVertex ? passVertex : vertex;
        description.VS = {selected->GetBufferPointer(), selected->GetBufferSize()};
        description.PS = {pixel->GetBufferPointer(), pixel->GetBufferSize()};
        description.BlendState.RenderTarget[0].RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
        description.BlendState.RenderTarget[0].SrcBlend = D3D12_BLEND_ONE;
        description.BlendState.RenderTarget[0].DestBlend = D3D12_BLEND_ZERO;
        description.BlendState.RenderTarget[0].BlendOp = D3D12_BLEND_OP_ADD;
        description.BlendState.RenderTarget[0].SrcBlendAlpha = D3D12_BLEND_ONE;
        description.BlendState.RenderTarget[0].DestBlendAlpha = D3D12_BLEND_ZERO;
        description.BlendState.RenderTarget[0].BlendOpAlpha = D3D12_BLEND_OP_ADD;
        description.BlendState.RenderTarget[0].LogicOp = D3D12_LOGIC_OP_NOOP;
        description.SampleMask = UINT_MAX;
        description.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
        description.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
        description.RasterizerState.DepthClipEnable = TRUE;
        description.DepthStencilState.DepthEnable = FALSE;
        description.DepthStencilState.DepthFunc = D3D12_COMPARISON_FUNC_ALWAYS;
        description.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
        description.NumRenderTargets = pass.outputCount;
        for (UINT j = 0; j < pass.outputCount; ++j) {
            const int output = pass.outputs[j];
            description.RTVFormats[j] = output < 0 ? (pass.hdr ? DXGI_FORMAT_R16G16B16A16_FLOAT : kColorFormat) : specs[output].format;
        }
        description.SampleDesc.Count = 1;
        std::wstring name = L"direct.world." + std::to_wstring(std::hash<std::string>{}(source)) + L"." + std::to_wstring(pass.outputCount);
        for (UINT j = 0; j < pass.outputCount; ++j) name += L"." + std::to_wstring(static_cast<int>(description.RTVFormats[j]));
        name += L".v1";
        const HRESULT result = createCachedPipeline(r, name.c_str(), description, &pass.pipeline);
        release(passVertex);
        release(pixel);
        if (FAILED(result)) {
            discard();
            throwJava(env, "Direct world pass pipeline state creation failed.");
            return false;
        }
    }
    release(vertex);
    bool layoutChanged = terrainDepth != r->graph.terrainDepth;
    for (UINT i = 0; i < kPackBuffers; ++i) layoutChanged = layoutChanged || !(specs[i] == r->graph.specs[i]);
    if (layoutChanged) {
        for (UINT i = 0; i < kPackBuffers; ++i) r->graph.specs[i] = specs[i];
        r->graph.terrainDepth = terrainDepth;
        std::string error;
        if (!allocateGraphBuffers(r, error)) {
            for (auto& pass : candidates) release(pass.pipeline);
            throwJava(env, error.c_str());
            return false;
        }
    }
    for (auto& pass : r->worldPasses) release(pass.pipeline);
    r->worldPasses = std::move(candidates);
    resetFlippedWorldPass(r);
    releaseSceneDepthPasses(r);
    r->graph.descriptorKeys.fill(0);
    if (!r->extensionTargets[0] || !r->extensionTargets[1] || !r->extensionRtvHeap || !r->extensionSrvHeap) {
        releaseExtensionResources(r);
        if (!createExtensionResources(r, env, true)) return false;
    }
    if (!useHdrPassTargets(r, usesHdr(r->extensionPasses) || usesHdr(r->worldPasses))) {
        throwJava(env, "Direct could not allocate HDR world targets.");
        return false;
    }
    return true;
}

bool snapshotTerrainDepth(InteropRenderer* r, FrameSlot& slot) {
    auto& g = r->graph;
    if (!g.terrainDepth || !g.terrainDepthSnapshot || r->worldPasses.empty()) return true;
    auto* list = r->graphList;
    if (FAILED(slot.graph->Reset()) || FAILED(list->Reset(slot.graph, nullptr))) return false;
    const D3D12_RESOURCE_BARRIER copy[] = {
        transition(r->depthTarget, D3D12_RESOURCE_STATE_DEPTH_WRITE, D3D12_RESOURCE_STATE_COPY_SOURCE),
        transition(g.terrainDepthSnapshot, kGraphRead, D3D12_RESOURCE_STATE_COPY_DEST)
    };
    list->ResourceBarrier(ARRAYSIZE(copy), copy);
    list->CopyResource(g.terrainDepthSnapshot, r->depthTarget);
    const D3D12_RESOURCE_BARRIER restore[] = {
        transition(r->depthTarget, D3D12_RESOURCE_STATE_COPY_SOURCE, D3D12_RESOURCE_STATE_DEPTH_WRITE),
        transition(g.terrainDepthSnapshot, D3D12_RESOURCE_STATE_COPY_DEST, kGraphRead)
    };
    list->ResourceBarrier(ARRAYSIZE(restore), restore);
    if (FAILED(list->Close())) return false;
    ID3D12CommandList* lists[] = {list};
    r->queue->ExecuteCommandLists(1, lists);
    return true;
}

void resetFlippedWorldPass(InteropRenderer* r) {
    release(r->flippedWorldPass);
    r->flippedWidth = r->flippedHeight = 0;
    r->flippedTried = false;
    r->flippedStatus.clear();
    r->offeredScene = nullptr;
}

// Row-flipped variant of the last world pass, for DX12 alone: it draws into the backend's scene, whose rows are
// bottom-up (OpenGL order), while its pixel shader still sees the top-down pixel coordinates it was written for.
// SV_Position becomes an ordinary interpolator that the vertex shader fills with the logical pixel position, and ddy
// is negated: with an even height the 2x2 quads hold the same pixel pairs, upside down, so every derivative keeps its
// magnitude and ddy only changes sign. Anything this cannot prove keeps the copy: compute or multi-output passes,
// SV_Position spelled other ways, a custom vertex shader that is not a plain passVertex(uint : SV_VertexID).
// source: the pass's own, or its sceneDepthSource (wrappedDepth: then every depth read must go through the wrapper).
bool compileFlippedWorldPass(InteropRenderer* r, const ExtensionPass& pass, const std::string& source, bool wrappedDepth,
        UINT width, UINT height, ID3D12PipelineState** out, std::string& status) {
    auto refuse = [&](const std::string& why) { status = "copy (" + why + ")"; return false; };
    if (pass.compute || pass.hdr || pass.outputCount != 1 || pass.outputs[0] >= 0) return refuse("last pass is not a single rgba8 chain output");
    // With an odd height the flipped quads pair different rows: only a pass without derivatives stays exact.
    static const std::regex derivatives(R"(\bdd[xy](_fine|_coarse)?\s*\(|\bfwidth\s*\(|\.Sample(Bias|Cmp)?\s*\(|CalculateLevelOfDetail)");
    // Odd height with derivatives: the 2x2 quads pair each row with the one above instead of below, so a derivative is
    // a backward instead of a forward difference. That is a sub-pixel change in mip selection or fwidth, accepted
    // unless -Ddirect.dx12.exactWorldScene=true (g_exactWorldScene) asks for the copy.
    if (g_exactWorldScene && (height & 1u) != 0 && std::regex_search(source, derivatives)) return refuse("odd height and the pass uses derivatives");
    if (source.find("DIRECT_LOGICAL_POSITION") != std::string::npos) return refuse("reserved name in use");
    for (size_t at = 0; at + 11 <= source.size(); ++at) {
        if (_strnicmp(source.c_str() + at, "sv_position", 11) != 0) continue;
        if (source.compare(at, 11, "SV_Position") != 0 && source.compare(at, 11, "SV_POSITION") != 0)
            return refuse("unusual SV_Position spelling");
    }
    const bool customVertex = hasFullscreenVertexDirective(source);
    const std::string size = "float2(" + std::to_string(width) + ".0, " + std::to_string(height) + ".0)";
    static const char kRename[] =
            "#define SV_Position DIRECT_LOGICAL_POSITION\n#define SV_POSITION DIRECT_LOGICAL_POSITION\n"
            "#define ddy(x) (-ddy(x))\n#define ddy_fine(x) (-ddy_fine(x))\n#define ddy_coarse(x) (-ddy_coarse(x))\n";
    std::string pixelSource = kRename + source;
    std::string vertexSource;
    const char* vertexEntry = "vsMain";
    if (customVertex) {
        std::smatch match;
        static const std::regex signature(R"((\w+)\s+passVertex\s*\(\s*uint\s+\w+\s*:\s*SV_VertexID\s*\))");
        if (!std::regex_search(source, match, signature)) return refuse("custom vertex signature");
        const std::string type = match[1].str();
        const std::regex structHead("struct\\s+" + type + "\\s*\\{");
        if (!std::regex_search(source, match, structHead)) return refuse("custom vertex struct");
        const size_t open = static_cast<size_t>(match.position(0) + match.length(0));
        const size_t close = source.find('}', open);
        if (close == std::string::npos) return refuse("custom vertex struct");
        const std::string body = source.substr(open, close - open);
        static const std::regex member(R"(float4\s+(\w+)\s*:\s*SV_(?:Position|POSITION)\s*;)");
        if (!std::regex_search(body, match, member)) return refuse("custom vertex position member");
        const std::string field = match[1].str();
        // The real position is appended last, so the pixel shader's inputs keep their registers.
        vertexSource = pixelSource + "\nstruct DirectFlipVertexOut { " + type + " inner; float4 directClip : sV_pOSITION; };\n"
                "DirectFlipVertexOut directFlipVertex(uint directId : SV_VertexID) {\n"
                "    DirectFlipVertexOut o; o.inner = passVertex(directId);\n"
                "    float4 clip = o.inner." + field + ";\n"
                "    o.directClip = float4(clip.x, -clip.y, clip.z, clip.w);\n"
                "    float2 ndc = clip.xy / clip.w;\n"
                "    o.inner." + field + " = float4((ndc * float2(0.5, -0.5) + 0.5) * " + size + ", clip.z / clip.w, clip.w);\n"
                "    return o;\n}\n";
        vertexEntry = "directFlipVertex";
    } else {
        vertexSource = "struct DirectFlipOut { float4 logical : DIRECT_LOGICAL_POSITION; float4 position : SV_Position; };\n"
                "DirectFlipOut vsMain(uint vertexId : SV_VertexID) {\n"
                "    float2 corner = float2((vertexId << 1) & 2, vertexId & 2);\n"
                "    float2 ndc = corner * float2(2.0, -2.0) + float2(-1.0, 1.0);\n"
                "    DirectFlipOut o;\n"
                "    o.position = float4(ndc.x, -ndc.y, 0.0, 1.0);\n"
                "    o.logical = float4(corner * " + size + ", 0.0, 1.0);\n"
                "    return o;\n}\n";
    }
    const D3D_SHADER_MACRO macros[] = {{"DIRECT_WORLD_GRAPH", "1"}, {"DIRECT_GRAPHICS", "1"},
            {customVertex ? "DIRECT_FULLSCREEN_VERTEX" : nullptr, customVertex ? "1" : nullptr}, {nullptr, nullptr}};
    ID3DBlob* vertex = nullptr;
    ID3DBlob* pixel = nullptr;
    ID3DBlob* log = nullptr;
    HRESULT result = compilePackStage(r, vertexSource, customVertex ? macros : nullptr, vertexEntry, "vs_5_1",
            kTerrainCompileFlags, &vertex, &log);
    if (SUCCEEDED(result)) {
        release(log);
        result = compilePackStage(r, pixelSource, macros, "main", "ps_5_1", kTerrainCompileFlags, &pixel, &log);
    }
    if (FAILED(result)) {
        std::string error = log ? std::string(static_cast<const char*>(log->GetBufferPointer()), log->GetBufferSize()) : "";
        release(log);
        release(vertex);
        release(pixel);
        if (error.size() > 300) error.resize(300);
        return refuse("variant does not compile: " + error);
    }
    release(log);
    if (wrappedDepth && (depthBinding(vertex) == DepthBinding::Other || depthBinding(pixel) == DepthBinding::Other)) {
        release(vertex);
        release(pixel);
        return refuse("depth read outside the wrapper");
    }
    D3D12_GRAPHICS_PIPELINE_STATE_DESC description = {};
    description.pRootSignature = r->graph.rootSignature;
    description.VS = {vertex->GetBufferPointer(), vertex->GetBufferSize()};
    description.PS = {pixel->GetBufferPointer(), pixel->GetBufferSize()};
    auto& blend = description.BlendState.RenderTarget[0];
    blend.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
    blend.SrcBlend = blend.SrcBlendAlpha = D3D12_BLEND_ONE;
    blend.DestBlend = blend.DestBlendAlpha = D3D12_BLEND_ZERO;
    blend.BlendOp = blend.BlendOpAlpha = D3D12_BLEND_OP_ADD;
    blend.LogicOp = D3D12_LOGIC_OP_NOOP;
    description.SampleMask = UINT_MAX;
    description.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
    description.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
    description.RasterizerState.DepthClipEnable = TRUE;
    description.DepthStencilState.DepthEnable = FALSE;
    description.DepthStencilState.DepthFunc = D3D12_COMPARISON_FUNC_ALWAYS;
    description.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
    description.NumRenderTargets = 1;
    description.RTVFormats[0] = kColorFormat;
    description.SampleDesc.Count = 1;
    std::wstring name = L"direct.world.flipped." + std::to_wstring(std::hash<std::string>{}(source)) + L"."
            + std::to_wstring(width) + L"x" + std::to_wstring(height) + L".v1";
    result = createCachedPipeline(r, name.c_str(), description, out);
    release(vertex);
    release(pixel);
    if (FAILED(result)) {
        *out = nullptr;
        return refuse("variant pipeline creation failed");
    }
    if (!r->sceneRtvHeap) {
        D3D12_DESCRIPTOR_HEAP_DESC heap = {};
        heap.Type = D3D12_DESCRIPTOR_HEAP_TYPE_RTV;
        heap.NumDescriptors = 1;
        if (FAILED(r->device->CreateDescriptorHeap(&heap, IID_PPV_ARGS(&r->sceneRtvHeap)))) {
            release(*out);
            return refuse("no descriptor heap");
        }
    }
    status = customVertex ? "direct (custom vertex)" : "direct";
    return true;
}

bool buildFlippedWorldPass(InteropRenderer* r, UINT width, UINT height) {
    if (r->flippedTried && r->flippedWidth == width && r->flippedHeight == height) return r->flippedWorldPass != nullptr;
    release(r->flippedWorldPass);
    r->flippedTried = true;
    r->flippedWidth = width;
    r->flippedHeight = height;
    if (r->worldPasses.empty()) { r->flippedStatus = "copy (no world pass)"; return false; }
    const ExtensionPass& pass = r->worldPasses.back();
    return compileFlippedWorldPass(r, pass, pass.source, false, width, height, &r->flippedWorldPass, r->flippedStatus);
}

void releaseSceneDepthPasses(InteropRenderer* r) {
    for (auto*& pipeline : r->sceneDepthPasses) release(pipeline);
    r->sceneDepthPasses.clear();
    r->sceneDepthFlipsLast = r->sceneDepthTried = r->sceneDepthReady = false;
    r->sceneDepthStatus.clear();
    r->offeredDepth = nullptr;
}

// The pass source with its depth input (t1) replaced by an object whose only operation is Load(int3), reading row
// height - 1 - y of the backend's bottom-up depth: the texel the exported copy has at row y, bit for bit (no filtering
// is involved). Any other use of the input (Sample, Gather, operator[], GetDimensions, passing it to a function) no
// longer compiles, and depthBinding then proves that no other declaration reads t1. Both keep the exported copy.
// The replacement stays on one line, so a declaration inside a comment stays a comment.
bool sceneDepthSource(const std::string& source, UINT height, std::string& out) {
    if (source.find("DirectSceneDepth") != std::string::npos) return false;
    static const std::regex declaration(
            R"(\bTexture2D\s*(?:<\s*(\w+)\s*>)?\s+(\w+)\s*:\s*register\s*\(\s*t1\s*(?:,\s*space0\s*)?\)\s*;)");
    out.clear();
    auto at = source.cbegin();
    bool found = false;
    for (std::sregex_iterator match(source.begin(), source.end(), declaration), end; match != end; ++match) {
        const std::string type = (*match)[1].matched ? (*match)[1].str() : "float4";
        out.append(at, (*match)[0].first);
        out += "Texture2D<" + type + "> " + kSceneDepthRaw + " : register(t1); struct DirectSceneDepth { float directUnused; "
                + type + " Load(int3 at) { return " + kSceneDepthRaw + ".Load(int3(at.x, " + std::to_string(height - 1)
                + " - at.y, at.z)); } }; static DirectSceneDepth " + (*match)[2].str() + ";";
        at = (*match)[0].second;
        found = true;
    }
    out.append(at, source.cend());
    return found;
}

// The unflipped variant of a pass: the pass as configured, with the wrapped depth.
bool compileSceneDepthPass(InteropRenderer* r, const ExtensionPass& pass, const std::string& source,
        ID3D12PipelineState** out, std::string& why) {
    const bool customVertex = !pass.compute && hasFullscreenVertexDirective(source);
    const D3D_SHADER_MACRO macros[] = {{"DIRECT_WORLD_GRAPH", "1"}, {pass.compute ? "DIRECT_COMPUTE" : "DIRECT_GRAPHICS", "1"},
            {customVertex ? "DIRECT_FULLSCREEN_VERTEX" : nullptr, customVertex ? "1" : nullptr}, {nullptr, nullptr}};
    auto compileStage = [&](const char* entry, const char* profile, ID3DBlob** code) {
        ID3DBlob* log = nullptr;
        const HRESULT result = compilePackStage(r, source, macros, entry, profile, kTerrainCompileFlags, code, &log);
        if (FAILED(result)) {
            why = "variant does not compile: "
                    + (log ? std::string(static_cast<const char*>(log->GetBufferPointer()), log->GetBufferSize()) : std::string());
            if (why.size() > 300) why.resize(300);
        } else if (depthBinding(*code) == DepthBinding::Other) {
            why = "depth read outside the wrapper";
        }
        release(log);
        if (why.empty()) return true;
        release(*code);
        return false;
    };
    if (pass.compute) {
        ID3DBlob* code = nullptr;
        if (!compileStage("main", "cs_5_1", &code)) return false;
        D3D12_COMPUTE_PIPELINE_STATE_DESC description = {};
        description.pRootSignature = r->graph.rootSignature;
        description.CS = {code->GetBufferPointer(), code->GetBufferSize()};
        const HRESULT result = r->device->CreateComputePipelineState(&description, IID_PPV_ARGS(out));
        release(code);
        if (FAILED(result)) { *out = nullptr; why = "pipeline creation failed"; }
        return SUCCEEDED(result);
    }
    ID3DBlob* vertex = nullptr;
    ID3DBlob* pixel = nullptr;
    const bool compiled = (customVertex ? compileStage("passVertex", "vs_5_1", &vertex)
            : SUCCEEDED(D3DCompile(kExtensionVertexShader, sizeof(kExtensionVertexShader) - 1, nullptr, nullptr, nullptr,
                    "vsMain", "vs_5_1", kTerrainCompileFlags, 0, &vertex, nullptr)))
            && compileStage("main", "ps_5_1", &pixel);
    if (!compiled) {
        if (why.empty()) why = "vertex shader compilation failed";
        release(vertex);
        release(pixel);
        return false;
    }
    D3D12_GRAPHICS_PIPELINE_STATE_DESC description = {};
    description.pRootSignature = r->graph.rootSignature;
    description.VS = {vertex->GetBufferPointer(), vertex->GetBufferSize()};
    description.PS = {pixel->GetBufferPointer(), pixel->GetBufferSize()};
    auto& blend = description.BlendState.RenderTarget[0];
    blend.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
    blend.SrcBlend = blend.SrcBlendAlpha = D3D12_BLEND_ONE;
    blend.DestBlend = blend.DestBlendAlpha = D3D12_BLEND_ZERO;
    blend.BlendOp = blend.BlendOpAlpha = D3D12_BLEND_OP_ADD;
    blend.LogicOp = D3D12_LOGIC_OP_NOOP;
    description.SampleMask = UINT_MAX;
    description.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
    description.RasterizerState.CullMode = D3D12_CULL_MODE_NONE;
    description.RasterizerState.DepthClipEnable = TRUE;
    description.DepthStencilState.DepthEnable = FALSE;
    description.DepthStencilState.DepthFunc = D3D12_COMPARISON_FUNC_ALWAYS;
    description.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
    description.NumRenderTargets = pass.outputCount;
    for (UINT j = 0; j < pass.outputCount; ++j) {
        const int output = pass.outputs[j];
        description.RTVFormats[j] = output < 0 ? (pass.hdr ? DXGI_FORMAT_R16G16B16A16_FLOAT : kColorFormat)
                : r->graph.specs[output].format;
    }
    description.SampleDesc.Count = 1;
    std::wstring name = L"direct.world.depth." + std::to_wstring(std::hash<std::string>{}(source));
    for (UINT j = 0; j < pass.outputCount; ++j) name += L"." + std::to_wstring(static_cast<int>(description.RTVFormats[j]));
    name += L".v1";
    const HRESULT result = createCachedPipeline(r, name.c_str(), description, out);
    release(vertex);
    release(pixel);
    if (FAILED(result)) { *out = nullptr; why = "pipeline creation failed"; }
    return SUCCEEDED(result);
}

// All or nothing: the export leaves the bridge stale, so every pass that reads the depth needs its variant. The last
// pass also keeps drawing into the scene when it does without this (never trade that copy for this one).
bool buildSceneDepthPasses(InteropRenderer* r, bool intoScene) {
    if (r->sceneDepthTried && r->sceneDepthWidth == r->width && r->sceneDepthHeight == r->height
            && r->sceneDepthIntoScene == intoScene) return r->sceneDepthReady;
    releaseSceneDepthPasses(r);
    r->sceneDepthTried = true;
    r->sceneDepthWidth = r->width;
    r->sceneDepthHeight = r->height;
    r->sceneDepthIntoScene = intoScene;
    auto refuse = [&](const std::string& why) {
        for (auto*& pipeline : r->sceneDepthPasses) release(pipeline);
        r->sceneDepthPasses.clear();
        r->sceneDepthFlipsLast = false;
        r->sceneDepthStatus = "exported (" + why + ")";
        return false;
    };
    if (r->worldPasses.empty()) return refuse("no world pass");
    r->sceneDepthPasses.assign(r->worldPasses.size(), nullptr);
    for (size_t p = 0; p < r->worldPasses.size(); ++p) {
        const ExtensionPass& pass = r->worldPasses[p];
        if (!pass.readsDepth) continue;
        const std::string label = "pass " + std::to_string(p) + ": ";
        std::string source, why;
        if (!sceneDepthSource(pass.source, r->height, source)) return refuse(label + "unrecognized depth declaration");
        if (intoScene && p + 1 == r->worldPasses.size()) {
            std::string status;
            if (compileFlippedWorldPass(r, pass, source, true, r->width, r->height, &r->sceneDepthPasses[p], status)) {
                r->sceneDepthFlipsLast = true;
                r->flippedStatus = status;
                continue;
            }
            if (buildFlippedWorldPass(r, r->width, r->height)) return refuse(label + "no row-flipped variant, " + status);
        }
        if (!compileSceneDepthPass(r, pass, source, &r->sceneDepthPasses[p], why)) return refuse(label + why);
    }
    r->sceneDepthStatus = "read in place";
    return r->sceneDepthReady = true;
}

// Records the configured world passes. Bindings: t0 chain input, t1 scene depth, t2 original color,
// t3 terrain-only depth, t4-t11 pack buffers, t12-t19 their previous frame, u0-u7 compute outputs,
// b0 frame data and uniforms, b1 output and buffer sizes, s0 linear and s1 point clamp samplers.
bool recordWorldGraph(InteropRenderer* r, FrameSlot& slot, UINT64 frameIndex, const float* uniforms,
        ID3D12QueryHeap* timestamps, UINT firstQuery, bool bridgeDepth, ID3D12Resource** forwardColor = nullptr) {
    auto& g = r->graph;
    auto* list = r->extensionList;
    if (FAILED(slot.extension->Reset()) || FAILED(list->Reset(slot.extension, nullptr))) return false;
    if (timestamps) list->EndQuery(timestamps, D3D12_QUERY_TYPE_TIMESTAMP, firstQuery + 1);
    ID3D12DescriptorHeap* heaps[] = {g.srvHeap};
    list->SetDescriptorHeaps(1, heaps);
    list->SetGraphicsRootSignature(g.rootSignature);
    list->SetComputeRootSignature(g.rootSignature);
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    // DX12 alone: the scene's own depth, through the row-mirroring variants. The backend keeps it in kGraphRead.
    const bool sceneDepth = forwardColor && bridgeDepth && r->offeredDepth && r->sceneDepthReady
            && r->sceneDepthPasses.size() == r->worldPasses.size();
    ID3D12Resource* depth = sceneDepth ? r->offeredDepth : bridgeDepth ? r->depthBridge : r->depthTarget;
    std::vector<D3D12_RESOURCE_BARRIER> barriers;
    auto flush = [&]() {
        if (!barriers.empty()) list->ResourceBarrier(static_cast<UINT>(barriers.size()), barriers.data());
        barriers.clear();
    };
    barriers.push_back(transition(r->colorTarget, D3D12_RESOURCE_STATE_RENDER_TARGET, kGraphRead));
    const auto depthRest = bridgeDepth ? D3D12_RESOURCE_STATE_COMMON : D3D12_RESOURCE_STATE_DEPTH_WRITE;
    if (!sceneDepth) barriers.push_back(transition(depth, depthRest, kGraphRead));
    std::array<D3D12_RESOURCE_STATES, kPassTargets> chainStates;
    chainStates.fill(D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    // DX12 alone: the last pass draws into the backend's scene (see buildFlippedWorldPass).
    const bool lastReadsSceneDepth = sceneDepth && r->sceneDepthPasses.back() != nullptr;
    ID3D12Resource* scene = forwardColor && r->offeredScene
            && (lastReadsSceneDepth ? r->sceneDepthFlipsLast : buildFlippedWorldPass(r, r->width, r->height))
            ? r->offeredScene : nullptr;
    if (lastReadsSceneDepth && r->sceneDepthFlipsLast && !scene) return false; // the only variant draws into the scene
    bool wroteScene = false;
    const UINT8 descriptorKey = static_cast<UINT8>(1 + g.parity + (bridgeDepth ? 2 : 0));
    flush();
    auto current = [&](UINT i) { return g.specs[i].history ? g.parity : 0u; };
    auto rtvOf = [&](UINT i, UINT copy) {
        auto handle = g.rtvHeap->GetCPUDescriptorHandleForHeapStart();
        handle.ptr += static_cast<SIZE_T>(i * 2 + copy) * g.rtvIncrement;
        return handle;
    };
    const float zero[4] = {};
    for (UINT i = 0; i < kPackBuffers; ++i) {
        if (!g.specs[i].declared || !(g.needsInitialClear || g.specs[i].clear)) continue;
        const UINT copies = g.needsInitialClear && g.specs[i].history ? 2u : 1u;
        for (UINT k = 0; k < copies; ++k) {
            const UINT copy = copies == 2 ? k : current(i);
            auto toTarget = transition(g.buffers[i][copy], kGraphRead, D3D12_RESOURCE_STATE_RENDER_TARGET);
            list->ResourceBarrier(1, &toTarget);
            list->ClearRenderTargetView(rtvOf(i, copy), zero, 0, nullptr);
            auto back = transition(g.buffers[i][copy], D3D12_RESOURCE_STATE_RENDER_TARGET, kGraphRead);
            list->ResourceBarrier(1, &back);
        }
    }
    g.needsInitialClear = false;
    ID3D12Resource* chain = r->colorTarget;
    DXGI_FORMAT chainFormat = kColorFormat;
    UINT chainIndex = 0;
    // Hybrid: the last pass draws straight into the image OpenGL presents (no copy into colorTarget afterwards).
    const bool intoWorldOutput = !forwardColor && r->worldOutputShared && r->worldOutput && r->directBridge && !backendOwnsImages(r)
            && !r->worldPasses.empty() && !r->worldPasses.back().compute;
    bool wroteWorldOutput = false;
    const auto cpuBase = g.srvHeap->GetCPUDescriptorHandleForHeapStart();
    const auto gpuBase = g.srvHeap->GetGPUDescriptorHandleForHeapStart();
    const auto extensionRtvBase = r->extensionRtvHeap->GetCPUDescriptorHandleForHeapStart();
    for (UINT p = 0; p < r->worldPasses.size(); ++p) {
        const ExtensionPass& pass = r->worldPasses[p];
        ID3D12Resource* outputs[4] = {};
        D3D12_CPU_DESCRIPTOR_HANDLE rtvs[4] = {};
        UINT outW = r->width, outH = r->height;
        ID3D12Resource* chainOutput = nullptr;
        UINT outputTarget = 0;
        bool written[kPackBuffers] = {};
        for (UINT j = 0; j < pass.outputCount; ++j) {
            const int output = pass.outputs[j];
            if (output < 0 && scene && p + 1 == r->worldPasses.size()) {
                outputTarget = UINT_MAX; // the backend's scene: left as a render target for the backend
                chainOutput = outputs[j] = scene;
                D3D12_RENDER_TARGET_VIEW_DESC view = {};
                view.Format = kColorFormat;
                view.ViewDimension = D3D12_RTV_DIMENSION_TEXTURE2D;
                rtvs[j] = r->sceneRtvHeap->GetCPUDescriptorHandleForHeapStart();
                r->device->CreateRenderTargetView(scene, &view, rtvs[j]);
                wroteScene = true;
            } else if (output < 0 && intoWorldOutput && p + 1 == r->worldPasses.size() && !pass.hdr) {
                outputTarget = UINT_MAX; // worldOutput: RENDER_TARGET at rest, no chain state
                chainOutput = outputs[j] = r->worldOutput;
                rtvs[j] = r->worldOutputRtv->GetCPUDescriptorHandleForHeapStart();
                wroteWorldOutput = true;
            } else if (output < 0) {
                const UINT target = (chainIndex & 1u) + (pass.hdr ? kLdrPassTargets : 0u);
                outputTarget = target;
                chainOutput = outputs[j] = r->extensionTargets[target];
                rtvs[j] = extensionRtvBase;
                rtvs[j].ptr += static_cast<SIZE_T>(target) * r->extensionRtvIncrement;
            } else {
                written[output] = true;
                outputs[j] = g.buffers[output][current(output)];
                rtvs[j] = rtvOf(output, current(output));
                outW = g.width[output];
                outH = g.height[output];
            }
            if (!outputs[j]) return false;
        }
        const UINT table = (r->slotIndex * kMaxWorldPasses + p) * kGraphTable;
        // The scene depth belongs to the backend, which may replace it: its tables are written every frame.
        if (sceneDepth || g.descriptorKeys[r->slotIndex] != descriptorKey) {
            g.descriptorKeys[r->slotIndex] = 0; // a partially rewritten table must never be reused
            auto cpu = cpuBase;
            cpu.ptr += static_cast<SIZE_T>(table) * g.srvIncrement;
            auto srv = [&](ID3D12Resource* resource, DXGI_FORMAT format) {
                D3D12_SHADER_RESOURCE_VIEW_DESC view = {};
                view.Format = format;
                view.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
                view.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                view.Texture2D.MipLevels = 1;
                r->device->CreateShaderResourceView(resource, &view, cpu);
                cpu.ptr += g.srvIncrement;
            };
            srv(chain, chainFormat);
            srv(depth, DXGI_FORMAT_R32_FLOAT);
            srv(r->colorTarget, kColorFormat);
            srv(g.terrainDepth ? g.terrainDepthSnapshot : nullptr, DXGI_FORMAT_R32_FLOAT);
            for (UINT i = 0; i < kPackBuffers; ++i) {
                const bool declared = g.specs[i].declared;
                srv(declared && !written[i] ? g.buffers[i][current(i)] : nullptr, declared ? g.specs[i].format : kColorFormat);
            }
            for (UINT i = 0; i < kPackBuffers; ++i) {
                const bool declared = g.specs[i].declared;
                ID3D12Resource* previous = !declared ? nullptr
                        : g.specs[i].history ? g.buffers[i][current(i) ^ 1u] : written[i] ? nullptr : g.buffers[i][0];
                srv(previous, declared ? g.specs[i].format : kColorFormat);
            }
            for (UINT i = 0; i < kPackBuffers; ++i) {
                D3D12_UNORDERED_ACCESS_VIEW_DESC view = {};
                view.Format = g.specs[i].declared ? g.specs[i].format : kColorFormat;
                view.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
                ID3D12Resource* resource = pass.compute && written[i] ? g.buffers[i][current(i)] : nullptr;
                r->device->CreateUnorderedAccessView(resource, nullptr, &view, cpu);
                cpu.ptr += g.srvIncrement;
            }
        }
        const D3D12_RESOURCE_STATES writeState = pass.compute ? D3D12_RESOURCE_STATE_UNORDERED_ACCESS : D3D12_RESOURCE_STATE_RENDER_TARGET;
        for (UINT j = 0; j < pass.outputCount; ++j) {
            if (outputs[j] == r->worldOutput && pass.outputs[j] < 0) continue; // already a render target
            if (scene && outputs[j] == scene) {
                if (r->offeredSceneState != writeState) barriers.push_back(transition(scene, r->offeredSceneState, writeState));
                continue;
            }
            const auto before = pass.outputs[j] < 0 ? chainStates[outputTarget] : kGraphRead;
            barriers.push_back(transition(outputs[j], before, writeState));
        }
        flush();
        float constants[kPassConstantCount] = {};
        constants[1] = static_cast<float>(r->width);
        constants[2] = static_cast<float>(r->height);
        constants[3] = static_cast<float>(frameIndex);
        std::memcpy(constants + 4, uniforms + p * kPassUniformFloatCount, kPassUniformFloatCount * sizeof(float));
        std::memcpy(g.constantsMapped[r->slotIndex] + p * 1024, constants, sizeof(constants));
        const D3D12_GPU_VIRTUAL_ADDRESS cbv = g.constants[r->slotIndex]->GetGPUVirtualAddress() + p * 1024;
        float sizes[kGraphRootConstants] = {static_cast<float>(outW), static_cast<float>(outH), 1.0f / outW, 1.0f / outH};
        for (UINT i = 0; i < kPackBuffers; ++i) {
            if (!g.width[i]) continue;
            sizes[4 + i * 4] = static_cast<float>(g.width[i]);
            sizes[5 + i * 4] = static_cast<float>(g.height[i]);
            sizes[6 + i * 4] = 1.0f / g.width[i];
            sizes[7 + i * 4] = 1.0f / g.height[i];
        }
        auto srvTable = gpuBase;
        srvTable.ptr += static_cast<UINT64>(table) * g.srvIncrement;
        auto uavTable = srvTable;
        uavTable.ptr += static_cast<UINT64>(kGraphSrvs) * g.srvIncrement;
        list->SetPipelineState(sceneDepth && r->sceneDepthPasses[p] ? r->sceneDepthPasses[p]
                : scene && p + 1 == r->worldPasses.size() ? r->flippedWorldPass : pass.pipeline);
        if (pass.compute) {
            list->SetComputeRootConstantBufferView(0, cbv);
            list->SetComputeRoot32BitConstants(1, kGraphRootConstants, sizes, 0);
            list->SetComputeRootDescriptorTable(2, srvTable);
            list->SetComputeRootDescriptorTable(3, uavTable);
            list->Dispatch((outW + pass.groupX - 1) / pass.groupX, (outH + pass.groupY - 1) / pass.groupY, 1);
        } else {
            list->SetGraphicsRootConstantBufferView(0, cbv);
            list->SetGraphicsRoot32BitConstants(1, kGraphRootConstants, sizes, 0);
            list->SetGraphicsRootDescriptorTable(2, srvTable);
            list->SetGraphicsRootDescriptorTable(3, uavTable);
            list->OMSetRenderTargets(pass.outputCount, rtvs, FALSE, nullptr);
            const D3D12_VIEWPORT viewport = {0.0f, 0.0f, static_cast<float>(outW), static_cast<float>(outH), 0.0f, 1.0f};
            const D3D12_RECT scissor = {0, 0, static_cast<LONG>(outW), static_cast<LONG>(outH)};
            list->RSSetViewports(1, &viewport);
            list->RSSetScissorRects(1, &scissor);
            list->DrawInstanced(3, 1, 0, 0);
        }
        for (UINT j = 0; j < pass.outputCount; ++j) {
            if (outputs[j] == r->worldOutput && pass.outputs[j] < 0) continue; // stays a render target for OpenGL
            if (scene && outputs[j] == scene) continue; // the backend tracks it as a render target from here
            auto after = kGraphRead;
            if (pass.outputs[j] < 0) {
                if (p + 1 == r->worldPasses.size()) {
                    after = forwardColor ? D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE : D3D12_RESOURCE_STATE_COPY_SOURCE;
                }
                chainStates[outputTarget] = after;
            }
            barriers.push_back(transition(outputs[j], writeState, after));
        }
        flush();
        if (pass.writesColor) {
            chain = chainOutput;
            chainFormat = pass.hdr ? DXGI_FORMAT_R16G16B16A16_FLOAT : kColorFormat;
            ++chainIndex;
        }
    }
    r->worldOutputUsed = wroteWorldOutput;
    r->lastWorldWroteScene = wroteScene;
    if (forwardColor) {
        *forwardColor = wroteScene ? nullptr : chain;
        barriers.push_back(transition(r->colorTarget, kGraphRead, D3D12_RESOURCE_STATE_RENDER_TARGET));
    } else if (wroteWorldOutput) {
        barriers.push_back(transition(r->colorTarget, kGraphRead, D3D12_RESOURCE_STATE_RENDER_TARGET));
    } else {
        barriers.push_back(transition(r->colorTarget, kGraphRead, D3D12_RESOURCE_STATE_COPY_DEST));
        flush();
        list->CopyResource(r->colorTarget, chain);
        barriers.push_back(transition(r->colorTarget, D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_STATE_RENDER_TARGET));
    }
    for (UINT t = 0; t < kPassTargets; ++t) {
        if (chainStates[t] != D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE) {
            barriers.push_back(transition(r->extensionTargets[t], chainStates[t], D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE));
        }
    }
    if (!sceneDepth) barriers.push_back(transition(depth, kGraphRead, depthRest));
    flush();
    if (timestamps) {
        list->EndQuery(timestamps, D3D12_QUERY_TYPE_TIMESTAMP, firstQuery + 2);
        list->ResolveQueryData(timestamps, D3D12_QUERY_TYPE_TIMESTAMP, firstQuery, 3,
                r->worldTimestampReadback, firstQuery * sizeof(UINT64));
    }
    if (FAILED(list->Close())) return false;
    g.descriptorKeys[r->slotIndex] = sceneDepth ? 0 : descriptorKey;
    return true;
}

bool graphHasHistory(const InteropRenderer* r) {
    for (const auto& spec : r->graph.specs) if (spec.declared && spec.history) return true;
    return false;
}

D3D12_CPU_DESCRIPTOR_HANDLE materialSrv(InteropRenderer* r,UINT slot){auto handle=r->srvHeap->GetCPUDescriptorHandleForHeapStart();handle.ptr+=static_cast<SIZE_T>(slot)*r->srvIncrement;return handle;}
void setDepthSrv(InteropRenderer* r,ID3D12Resource* resource,UINT slot){D3D12_SHADER_RESOURCE_VIEW_DESC view={};view.Format=DXGI_FORMAT_R32_FLOAT;view.ViewDimension=D3D12_SRV_DIMENSION_TEXTURE2D;view.Shader4ComponentMapping=D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;view.Texture2D.MipLevels=1;r->device->CreateShaderResourceView(resource,&view,materialSrv(r,slot));}
void releaseSceneColorSnapshot(InteropRenderer* r){
    release(r->sceneColor);
    D3D12_SHADER_RESOURCE_VIEW_DESC srv={};srv.Format=kColorFormat;srv.ViewDimension=D3D12_SRV_DIMENSION_TEXTURE2D;srv.Shader4ComponentMapping=D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;srv.Texture2D.MipLevels=1;
    r->device->CreateShaderResourceView(nullptr,&srv,materialSrv(r,64));
}
void releaseSceneSnapshots(InteropRenderer* r){
    releaseSceneColorSnapshot(r);release(r->sceneDepth);setDepthSrv(r,nullptr,65);
}
/** A section's vertex bounds, grown by margin, in camera-relative coordinates, against shadowCasterNeeded. */
bool sectionShadowCasterNeeded(const float* shadow, const Plane* frustum, const float* travel, const TerrainSection* section,
        double x, double y, double z, float margin) {
    const float low[3] = {static_cast<float>(section->x - x) + section->boundsMin[0] - margin,
            static_cast<float>(section->y - y) + section->boundsMin[1] - margin,
            static_cast<float>(section->z - z) + section->boundsMin[2] - margin};
    const float high[3] = {static_cast<float>(section->x - x) + section->boundsMax[0] + margin,
            static_cast<float>(section->y - y) + section->boundsMax[1] + margin,
            static_cast<float>(section->z - z) + section->boundsMax[2] + margin};
    return shadowCasterNeeded(shadow, frustum, travel, low, high);
}

bool prepareGeometry(InteropRenderer* r,FrameSlot& slot,double x,double y,double z,JNIEnv* env){
    using namespace DirectX;
    auto* c=r->geometryConstants;std::fill(c,c+kGeometryConstantCount,0.0f);
    std::memcpy(c+64,r->materialSettings,sizeof(r->materialSettings));
    std::memcpy(c+kBuiltInGeometryConstants,r->packOptions,sizeof(r->packOptions));
    for(UINT i=0;i<4;i++)c[16+i]=r->geometrySettings[i];
    if (!r->packSceneInputs && c[17] == 0 && c[18] == 0
            && (r->sceneColor || (c[67] == 0 && r->sceneDepth))) {
        if (!waitForTerrainBindings(r, env)) return false;
        if (c[67] == 0) releaseSceneSnapshots(r);
        else releaseSceneColorSnapshot(r);
    }
    for(UINT i=0;i<4;i++)c[20+i]=r->geometrySettings[5+i];
    c[25]=(std::max)(r->geometrySettings[6],0.0f);c[26]=r->geometrySettings[9];c[27]=r->geometrySettings[4];
    r->terrainEffectsActive=c[19]>0||(c[16]>0&&c[25]>.02f)||(c[64]>0&&c[25]>.02f)||(c[65]>0&&c[26]>0)||c[66]>0;
    // Lean pack programs omit exactly these terms: wind and water displacement, sun shadows, materials,
    // and on water refraction, reflections and absorption. Any of them active selects the full program.
    r->packLeanOpaque=!r->terrainEffectsActive&&c[17]==0&&!(c[16]>0)&&!(c[64]>0||c[65]>0||c[66]>0);
    r->packLeanTranslucent=r->packLeanOpaque&&c[18]==0&&c[67]==0;
    r->cameraOffset[0]=static_cast<float>(std::fmod(x,4096));r->cameraOffset[1]=static_cast<float>(std::fmod(y,4096));r->cameraOffset[2]=static_cast<float>(std::fmod(z,4096));
    std::memcpy(c+60,r->cameraOffset,12);
    if(r->packTerrainPipelines[0]||c[18]>0||c[67]>0){XMFLOAT4X4 world;std::memcpy(&world,r->viewProjection,64);auto matrix=XMLoadFloat4x4(&world);XMFLOAT4X4 inverse;XMStoreFloat4x4(&inverse,XMMatrixInverse(nullptr,matrix));std::memcpy(c+28,&inverse,64);std::memcpy(c+44,&world,64);}
    r->shadowRecorded=false;r->shadowDrawCount=0;
    r->shadowCulledCount = 0;
    bool renderShadow = false;
    if((c[16]>0 || r->packShadows) && c[25]>.02f){
        auto eye=XMVectorSet(c[20]*128,c[21]*128,c[22]*128,1);auto view=XMMatrixLookAtLH(eye,XMVectorZero(),XMVectorSet(0,0,1,0));auto projection=XMMatrixOrthographicLH(96,96,.1f,256);
        XMFLOAT4X4 shadow;XMStoreFloat4x4(&shadow,XMMatrixMultiply(view,projection));std::memcpy(c,&shadow,64);c[24]=1;
        // The matrix and flag remain available to packs even when none of the selected programs read t66.
        renderShadow = c[16] > 0
                || r->packReadsShadow[r->packLeanOpaque ? 1 : 0][0]
                || r->packReadsShadow[r->packLeanOpaque ? 1 : 0][1]
                || r->packReadsShadow[r->packLeanTranslucent ? 1 : 0][2];
    }
    if (renderShadow) {
        UINT size=r->packShadows?1024:r->geometrySettings[4]<.5f?512:r->geometrySettings[4]<1.5f?1024:2048;
        if(r->shadowSize!=size){
            if (!waitForTerrainBindings(r, env)) return false;
            release(r->shadowMap);release(r->shadowDsv);r->shadowSize=0;
            D3D12_RESOURCE_DESC desc={D3D12_RESOURCE_DIMENSION_TEXTURE2D,0,size,size,1,1,DXGI_FORMAT_R32_TYPELESS,{1,0},D3D12_TEXTURE_LAYOUT_UNKNOWN,D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL};
            D3D12_HEAP_PROPERTIES heap={};heap.Type=D3D12_HEAP_TYPE_DEFAULT;D3D12_CLEAR_VALUE clear={};clear.Format=kDepthFormat;clear.DepthStencil.Depth=1;
            D3D12_DESCRIPTOR_HEAP_DESC dsv={D3D12_DESCRIPTOR_HEAP_TYPE_DSV,1,D3D12_DESCRIPTOR_HEAP_FLAG_NONE,0};
            if(FAILED(r->device->CreateCommittedResource(&heap,D3D12_HEAP_FLAG_NONE,&desc,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,&clear,IID_PPV_ARGS(&r->shadowMap)))||FAILED(r->device->CreateDescriptorHeap(&dsv,IID_PPV_ARGS(&r->shadowDsv)))){throwJava(env,"Shadow map allocation failed");return false;}
            D3D12_DEPTH_STENCIL_VIEW_DESC view={};view.Format=kDepthFormat;view.ViewDimension=D3D12_DSV_DIMENSION_TEXTURE2D;r->device->CreateDepthStencilView(r->shadowMap,&view,r->shadowDsv->GetCPUDescriptorHandleForHeapStart());setDepthSrv(r,r->shadowMap,66);r->shadowSize=size;
        }
    } else if (r->shadowMap) {
        if (!waitForTerrainBindings(r, env)) return false;
        release(r->shadowMap);
        release(r->shadowDsv);
        r->shadowSize = 0;
        setDepthSrv(r, nullptr, 66);
    }
    std::memcpy(slot.passConstantsMapped+kMaxExtensionPasses*1024,c,sizeof(r->geometryConstants));
    if(renderShadow){
        auto* list=r->shadowList;if(FAILED(slot.shadow->Reset())||FAILED(list->Reset(slot.shadow,packPipeline(r,3) ? packPipeline(r,3) : r->shadowPipeline))){throwJava(env,"Shadow command list reset failed");return false;}
        if(r->profiling)list->EndQuery(r->timestampHeap,D3D12_QUERY_TYPE_TIMESTAMP,r->slotIndex*2);
        auto toDepth=transition(r->shadowMap,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,D3D12_RESOURCE_STATE_DEPTH_WRITE);list->ResourceBarrier(1,&toDepth);
        auto dsv=r->shadowDsv->GetCPUDescriptorHandleForHeapStart();list->OMSetRenderTargets(0,nullptr,FALSE,&dsv);list->ClearDepthStencilView(dsv,D3D12_CLEAR_FLAG_DEPTH,1,0,0,nullptr);
        D3D12_VIEWPORT viewport={0,0,static_cast<float>(r->shadowSize),static_cast<float>(r->shadowSize),0,1};D3D12_RECT rect={0,0,static_cast<LONG>(r->shadowSize),static_cast<LONG>(r->shadowSize)};list->RSSetViewports(1,&viewport);list->RSSetScissorRects(1,&rect);
        ID3D12DescriptorHeap* heaps[]={r->srvHeap};list->SetDescriptorHeaps(1,heaps);list->SetGraphicsRootSignature(r->rootSignature);list->SetGraphicsRootDescriptorTable(2,r->srvHeap->GetGPUDescriptorHandleForHeapStart());list->SetGraphicsRootConstantBufferView(3,slot.passConstants->GetGPUVirtualAddress()+kMaxExtensionPasses*1024);list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
        float frame[28]={};std::memcpy(frame,c,64);list->SetGraphicsRoot32BitConstants(0,28,frame,0);
        // A pack that moves vertices in its own shader can move them anywhere: no culling then. Direct's own wind
        // and wave displacement stays below 0.06 * strength blocks, inside the 1-block margin.
        const bool cullCasters=!r->shadowCullingDisabled&&!r->packChangesVertices;
        Plane cameraPlanes[6];
        if(cullCasters)extractFrustum(r->viewProjection,cameraPlanes);
        float travel[3]={-c[20],-c[21],-c[22]};
        for(const auto* section:r->sectionList){
            if(r->useShadowKeys&&r->shadowKeys.find(section->key)==r->shadowKeys.end())continue;
            double dx=section->x+8-x,dy=section->y+8-y,dz=section->z+8-z;if(dx*dx+dy*dy+dz*dz>80*80)continue;
            if(cullCasters&&!sectionShadowCasterNeeded(c,cameraPlanes,travel,section,x,y,z,1.0f)){r->shadowCulledCount++;continue;}
            list->IASetVertexBuffers(0,1,&section->vertexView);list->IASetIndexBuffer(&section->indexView);
            for(UINT layer=0;layer<3;layer++)if(section->layerIndexCounts[layer]){
                r->shadowDrawCount++;
                float offset[]={static_cast<float>(section->x-x),static_cast<float>(section->y-y),static_cast<float>(section->z-z),kLayerAlphaCutoff[layer]};UINT constants[5];std::memcpy(constants,offset,16);constants[4]=r->atlasIndex;list->SetGraphicsRoot32BitConstants(1,5,constants,0);list->DrawIndexedInstanced(section->layerIndexCounts[layer],1,section->layerStart[layer],0,0);
            }
        }
        auto toRead=transition(r->shadowMap,D3D12_RESOURCE_STATE_DEPTH_WRITE,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);list->ResourceBarrier(1,&toRead);if(FAILED(list->Close())){throwJava(env,"Shadow list close failed");return false;}
        ID3D12CommandList* lists[]={list};r->queue->ExecuteCommandLists(1,lists);r->shadowRecorded=true;
    }
    return true;
}

struct TerrainSceneOffer { ID3D12Resource* color; ID3D12Resource* depth; ID3D12Fence* fence; UINT64 value; };
TerrainSceneOffer g_terrainSceneOffer{};
TerrainSceneOffer g_translucentSceneOffer{};
// "direct" while the terrain is drawn into the backend's scene, otherwise why not; for the log.
std::string g_terrainSceneStatus;

bool ensureTerrainSceneViews(InteropRenderer* r) {
    D3D12_DESCRIPTOR_HEAP_DESC heap = {D3D12_DESCRIPTOR_HEAP_TYPE_RTV, 1, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, 0};
    if (!r->sceneTargetRtv && FAILED(r->device->CreateDescriptorHeap(&heap, IID_PPV_ARGS(&r->sceneTargetRtv)))) return false;
    heap.Type = D3D12_DESCRIPTOR_HEAP_TYPE_DSV;
    return r->sceneTargetDsv || SUCCEEDED(r->device->CreateDescriptorHeap(&heap, IID_PPV_ARGS(&r->sceneTargetDsv)));
}

void setTerrainSceneViews(InteropRenderer* r, const TerrainSceneOffer& offer) {
    D3D12_RENDER_TARGET_VIEW_DESC rtv = {};
    rtv.Format = kColorFormat;
    rtv.ViewDimension = D3D12_RTV_DIMENSION_TEXTURE2D;
    r->device->CreateRenderTargetView(offer.color, &rtv, r->sceneTargetRtv->GetCPUDescriptorHandleForHeapStart());
    D3D12_DEPTH_STENCIL_VIEW_DESC dsv = {};
    dsv.Format = kDepthFormat;
    dsv.ViewDimension = D3D12_DSV_DIMENSION_TEXTURE2D;
    r->device->CreateDepthStencilView(offer.depth, &dsv, r->sceneTargetDsv->GetCPUDescriptorHandleForHeapStart());
}

bool translucentNeedsSceneSnapshot(const InteropRenderer* r) {
    return r->packSceneInputs || r->geometrySettings[1] > 0 || r->geometrySettings[2] > 0 || r->materialSettings[3] > 0;
}

// DX12 alone: whether this frame's opaque terrain goes straight into the offered scene, and its views if so.
bool prepareTerrainIntoScene(InteropRenderer* r, const TerrainSceneOffer& offer) {
    r->intoScene = false;
    if (!offer.color || !offer.depth || !offer.fence) return false;
    const char* refusal = nullptr;
    if (!r->nativeOnly || !g_backendOnly) refusal = "the renderer shares its images with OpenGL";
    else if (!r->extensionPasses.empty()) refusal = "extension passes read the terrain image";
    else if (r->packSceneInputs) refusal = "the pack terrain samples the scene";
    else if (r->graph.terrainDepth && !r->worldPasses.empty()) refusal = "a world pass reads the terrain-only depth";
    else if (!flippedTerrainPipeline(r, true) || !flippedTerrainPipeline(r, false)) refusal = "no mirrored pipeline";
    else {
        const auto color = offer.color->GetDesc(), depth = offer.depth->GetDesc();
        if (color.Width != r->width || color.Height != r->height || depth.Width != r->width || depth.Height != r->height)
            refusal = "size differs";
        else if (color.Format != kColorFormat || (depth.Format != DXGI_FORMAT_R32_TYPELESS && depth.Format != kDepthFormat))
            refusal = "format differs";
    }
    if (!refusal && !ensureTerrainSceneViews(r)) refusal = "no scene descriptor heaps";
    if (refusal) {
        g_terrainSceneStatus = std::string("composite (") + refusal + ")";
        return false;
    }
    setTerrainSceneViews(r, offer);
    // The backend submitted the sky before offering: the terrain lists run after it on the GPU.
    if (FAILED(r->queue->Wait(offer.fence, offer.value))) {
        g_terrainSceneStatus = "composite (queue wait failed)";
        return false;
    }
    r->intoScene = true;
    g_terrainSceneStatus = "direct";
    return true;
}

bool renderInteropFrame(InteropRenderer* renderer, const float* viewProjection,
        double cameraX, double cameraY, double cameraZ, float renderDistance,
        UINT64 frameIndex, float elapsedSeconds, const float* passUniforms,
        bool useGpuSynchronization, bool useExecuteIndirect, JNIEnv* env,
        bool* gpuSynchronizationUsed, bool* frameSkipped) {
    if (frameIndex >= kFenceError - 1) {
        throwJava(env, "DX12/OpenGL interop fence timeline has exhausted its frame values.");
        return false;
    }
    const UINT64 glDoneValue = frameIndex;
    const UINT64 dxReadyValue = frameIndex + 1;
    // Valid for this call only: a skipped frame must not leave it for a later one, whose sky was not submitted first.
    const TerrainSceneOffer sceneOffer = g_terrainSceneOffer;
    g_terrainSceneOffer = {};
    renderer->sceneTerrainFence = 0;
    FrameSlot& slot = renderer->slots[renderer->slotIndex];
    bool slotReady = false;
    if (!currentFrameSlotReady(renderer, env, &slotReady)) {
        return false;
    }
    if (!slotReady) {
        *frameSkipped = true;
        return true;
    }
    releaseCompleted(renderer);

    bool gpu = useGpuSynchronization && renderer->sharedGlDoneFenceHandle != nullptr
            && !renderer->gpuSyncFault.load();
    if (glDoneValue > 0) {
        if (FAILED(renderer->queue->Wait(renderer->glDoneFence, glDoneValue))) {
            renderer->gpuSyncFault.store(true);
            throwJava(env, "DX12 could not queue a wait for OpenGL's shared completion fence.");
            return false;
        }
        renderer->lastQueuedGlDoneValue = glDoneValue;
    }
    if (renderer->directBridge) releaseBridgeInterop(renderer);
    else releaseColorInterop(renderer);

    std::memcpy(renderer->viewProjection, viewProjection, sizeof(renderer->viewProjection));
    const bool drawTerrain = renderer->atlas != nullptr && !renderer->sections.empty();
    if (drawTerrain) {
        collectVisibleSections(renderer, cameraX, cameraY, cameraZ, renderDistance);
    } else {
        clearVisibleSections(renderer);
    }
    if (!submitUploads(renderer)) {
        throwJava(env, "DX12 terrain upload command list could not be closed.");
        return false;
    }
    if(!prepareGeometry(renderer,slot,cameraX,cameraY,cameraZ,env))return false;
    prepareTerrainIndirectCommands(renderer, slot, drawTerrain, useExecuteIndirect);
    // After the shadow pass was queued (it does not touch the scene), before the terrain lists.
    const bool intoScene = prepareTerrainIntoScene(renderer, sceneOffer);
    struct IntoSceneReset { InteropRenderer* r; ~IntoSceneReset() { r->intoScene = false; } } intoSceneReset{renderer};
    if (!recordTerrain(renderer, slot)) {
        throwJava(env, "DX12 terrain command lists could not be recorded.");
        return false;
    }
    // Ambas as listas na mesma submissão e na mesma fila: o cutout preserva a cor/depth do opaco.
    if (!recordExtensionPasses(renderer, slot, frameIndex, elapsedSeconds, passUniforms)) {
        throwJava(env, "Direct extension pass command list could not be recorded.");
        return false;
    }
    ID3D12CommandList* lists[3] = {renderer->opaqueList};
    UINT listCount = 1;
    if (renderer->visibleCutoutDraws) lists[listCount++] = renderer->cutoutList;
    if (!renderer->extensionPasses.empty()) lists[listCount++] = renderer->extensionList;
    renderer->queue->ExecuteCommandLists(listCount, lists);
    renderer->sceneTerrainFence = intoScene ? dxReadyValue : 0;
    if (!snapshotTerrainDepth(renderer, slot)) {
        throwJava(env, "Direct could not record the terrain depth snapshot.");
        return false;
    }
    if (renderer->directBridge ? !bridgeEnd(renderer, slot, true) : !copyToInteropTexture(renderer)) {
        throwJava(env, "D3D11On12 reported device removal while copying the completed terrain image.");
        return false;
    }

    if (renderer->profiling) {
        if (FAILED(slot.finish->Reset()) || FAILED(renderer->finishList->Reset(slot.finish, nullptr))) {
            throwJava(env, "Could not record GPU profiling timestamps."); return false;
        }
        const UINT query = renderer->slotIndex * 2;
        renderer->finishList->EndQuery(renderer->timestampHeap, D3D12_QUERY_TYPE_TIMESTAMP, query + 1);
        renderer->finishList->ResolveQueryData(renderer->timestampHeap, D3D12_QUERY_TYPE_TIMESTAMP, query, 2,
                renderer->timestampReadback, query * sizeof(UINT64));
        if (FAILED(renderer->finishList->Close())) return false;
        ID3D12CommandList* finish[] = {renderer->finishList};
        renderer->queue->ExecuteCommandLists(1, finish);
    }
    HRESULT signalResult;
    {
        std::lock_guard<std::mutex> lock(renderer->watchdogMutex);
        signalResult = renderer->queue->Signal(renderer->fence, dxReadyValue);
        if (SUCCEEDED(signalResult)) {
            renderer->lastSignaledValue = dxReadyValue;
            renderer->watchedFenceValue = dxReadyValue;
        }
    }
    if (FAILED(signalResult)) {
        throwJava(env, "DX12/OpenGL interop failed to signal its frame fence.");
        return false;
    }
    slot.fenceValue = dxReadyValue;
    slot.drawCount = renderer->shadowDrawCount + renderer->visibleOpaqueDraws + renderer->visibleCutoutDraws;
    slot.timestampValid = renderer->profiling;
    renderer->slotIndex = (renderer->slotIndex + 1) % kFramesInFlight;
    for (ID3D12Resource* resource : renderer->pendingRetire) {
        renderer->retired.push_back({dxReadyValue, resource});
    }
    renderer->pendingRetire.clear();
    for (const RetiredAllocation& allocation : renderer->pendingRetireAllocations) {
        renderer->retiredAllocations.push_back(
                {dxReadyValue, allocation.page, allocation.offset, allocation.bytes});
    }
    renderer->pendingRetireAllocations.clear();
    renderer->watchdogCondition.notify_one();
    *gpuSynchronizationUsed = gpu;
    return true;
}

bool uploadAtlas(InteropRenderer* renderer, const void* const* levelData, jsize levelCount,
        UINT width, UINT height, bool compress, UINT bc7EncoderThreads, JNIEnv* env, bool lightmap = false,
        bool preEncoded = false) {
    if (!waitForTerrainBindings(renderer, env)) return false;
    // BC7 exige que o nível 0 seja múltiplo de 4; níveis menores são preenchidos por bloco.
    const bool bc7 = compress && width % 4 == 0 && height % 4 == 0;
    std::vector<std::vector<uint8_t>> encoded;
    // preEncoded: levelData already holds BC7 blocks encoded off the render thread.
    if (bc7 && !preEncoded) {
        encoded.resize(static_cast<size_t>(levelCount));
        for (jsize level = 0; level < levelCount; ++level) {
            const UINT levelWidth = (std::max)(1u, width >> level);
            const UINT levelHeight = (std::max)(1u, height >> level);
            encoded[level].resize(static_cast<size_t>(direct::bc7LevelSize(levelWidth, levelHeight)));
            direct::encodeBc7Level(static_cast<const uint8_t*>(levelData[level]), levelWidth, levelHeight,
                    encoded[level].data(), bc7EncoderThreads);
        }
    }
    const DXGI_FORMAT format = bc7 ? DXGI_FORMAT_BC7_UNORM : kColorFormat;
    D3D12_RESOURCE_DESC description = {};
    description.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    description.Width = width;
    description.Height = height;
    description.DepthOrArraySize = 1;
    description.MipLevels = static_cast<UINT16>(levelCount);
    description.Format = format;
    description.SampleDesc.Count = 1;
    D3D12_PLACED_SUBRESOURCE_FOOTPRINT footprints[kMaxAtlasLevels];
    UINT rowCounts[kMaxAtlasLevels];
    UINT64 rowSizes[kMaxAtlasLevels];
    UINT64 uploadBytes = 0;
    renderer->device->GetCopyableFootprints(&description, 0, static_cast<UINT>(levelCount), 0, footprints,
            rowCounts, rowSizes, &uploadBytes);

    D3D12_HEAP_PROPERTIES heap = {};
    heap.Type = D3D12_HEAP_TYPE_DEFAULT;
    ID3D12Resource* atlas = nullptr;
    ID3D12Resource* upload = nullptr;
    void* mapped = nullptr;
    const D3D12_RANGE noRead = {0, 0};
    if (FAILED(renderer->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &description,
                D3D12_RESOURCE_STATE_COPY_DEST, nullptr, IID_PPV_ARGS(&atlas)))
            || !createBuffer(renderer, D3D12_HEAP_TYPE_UPLOAD, uploadBytes, D3D12_RESOURCE_STATE_GENERIC_READ,
                &upload)
            || FAILED(upload->Map(0, &noRead, &mapped))
            || !ensureUploadOpen(renderer)) {
        // A mapped resource must be unmapped before Release.
        if (upload != nullptr && mapped != nullptr) {
            upload->Unmap(0, nullptr);
        }
        release(upload);
        release(atlas);
        throwJava(env, "DX12 terrain atlas texture upload failed.");
        return false;
    }
    for (jsize level = 0; level < levelCount; ++level) {
        const uint8_t* source = bc7 && !preEncoded ? encoded[level].data() : static_cast<const uint8_t*>(levelData[level]);
        uint8_t* destination = static_cast<uint8_t*>(mapped) + footprints[level].Offset;
        for (UINT row = 0; row < rowCounts[level]; ++row) {
            std::memcpy(destination + static_cast<UINT64>(row) * footprints[level].Footprint.RowPitch,
                    source + row * rowSizes[level], static_cast<size_t>(rowSizes[level]));
        }
    }
    upload->Unmap(0, nullptr);
    for (jsize level = 0; level < levelCount; ++level) {
        D3D12_TEXTURE_COPY_LOCATION target = {};
        target.pResource = atlas;
        target.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
        target.SubresourceIndex = static_cast<UINT>(level);
        D3D12_TEXTURE_COPY_LOCATION source = {};
        source.pResource = upload;
        source.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
        source.PlacedFootprint = footprints[level];
        renderer->uploadList->CopyTextureRegion(&target, 0, 0, 0, &source, nullptr);
    }
    renderer->uploadBarriers.push_back(transition(atlas, D3D12_RESOURCE_STATE_COPY_DEST,
            lightmap ? kLightmapReadState : D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE));

    // Bindless: o novo atlas ganha um slot próprio no heap e o shader o indexa por root constant.
    const UINT slot = lightmap ? 63 : renderer->nextAtlasSlot;
    if (!lightmap) renderer->nextAtlasSlot = (slot + 1) % (kAtlasSlots - 1);
    D3D12_SHADER_RESOURCE_VIEW_DESC view = {};
    view.Format = format;
    view.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    view.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    view.Texture2D.MipLevels = static_cast<UINT>(levelCount);
    D3D12_CPU_DESCRIPTOR_HANDLE handle = renderer->srvHeap->GetCPUDescriptorHandleForHeapStart();
    handle.ptr += static_cast<SIZE_T>(slot) * renderer->srvIncrement;
    renderer->device->CreateShaderResourceView(atlas, &view, handle);
    retire(renderer, upload);
    if (lightmap) {
        retire(renderer, renderer->lightmap);
        renderer->lightmap = atlas;
    } else {
        retire(renderer, renderer->atlas);
        renderer->atlas = atlas;
        renderer->atlasIndex = slot;
    }
    return true;
}

// Returns false when the frame ring is full. Animated atlas regions can then be retried.
bool patchTexture(InteropRenderer* renderer, ID3D12Resource* texture, D3D12_RESOURCE_STATES readState,
        D3D12_RESOURCE_DESC desc, UINT level, UINT x, UINT y, UINT width, UINT height,
        jobject pixels, UINT rows, UINT rowBytes, JNIEnv* env) {
    desc.Width = width;
    desc.Height = height;
    desc.MipLevels = 1;
    D3D12_PLACED_SUBRESOURCE_FOOTPRINT footprint = {};
    renderer->device->GetCopyableFootprints(&desc, 0, 1, 0, &footprint, nullptr, nullptr, nullptr);
    const auto* source = static_cast<const uint8_t*>(env->GetDirectBufferAddress(pixels));
    if (!source || env->GetDirectBufferCapacity(pixels) < static_cast<jlong>(rows) * rowBytes
            || !ensureUploadOpen(renderer)) {
        throwJava(env, "Invalid texture update buffer or frame slot.");
        return false;
    }
    auto& slot = renderer->slots[renderer->slotIndex];
    const UINT rowPitch = footprint.Footprint.RowPitch;
    if (!reserveMappedRange(slot, static_cast<UINT64>(rowPitch) * rows,
            D3D12_TEXTURE_DATA_PLACEMENT_ALIGNMENT, &footprint.Offset)) return false;
    for (UINT row = 0; row < rows; ++row) {
        std::memcpy(slot.uploadMapped + footprint.Offset + static_cast<UINT64>(row) * rowPitch,
                source + static_cast<size_t>(row) * rowBytes, rowBytes);
    }
    // Creation and the first patch can share an upload list.
    if (!renderer->uploadBarriers.empty()) {
        renderer->uploadList->ResourceBarrier(static_cast<UINT>(renderer->uploadBarriers.size()),
                renderer->uploadBarriers.data());
        renderer->uploadBarriers.clear();
    }
    auto before = transition(texture, readState, D3D12_RESOURCE_STATE_COPY_DEST);
    renderer->uploadList->ResourceBarrier(1, &before);
    D3D12_TEXTURE_COPY_LOCATION target = {};
    target.pResource = texture;
    target.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    target.SubresourceIndex = level;
    D3D12_TEXTURE_COPY_LOCATION src = {};
    src.pResource = slot.uploadBuffer;
    src.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
    src.PlacedFootprint = footprint;
    renderer->uploadList->CopyTextureRegion(&target, x, y, 0, &src, nullptr);
    auto after = transition(texture, D3D12_RESOURCE_STATE_COPY_DEST, readState);
    renderer->uploadList->ResourceBarrier(1, &after);
    return true;
}

} // namespace

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_redondoguibi_direct_NativeDx12_initializeInteropCached(JNIEnv* env, jclass, jint width, jint height,
        jboolean parallelSectionRecording, jint uploadRingBufferMiB, jint terrainArenaPageMiB,
        jint maxTerrainArenaMiB, jstring cacheDirectory) {
    destroyInteropRenderer(g_interopRenderer);
    g_interopRenderer = nullptr;
    g_shaderCacheHits = 0;
    g_shadersCompiled = 0;
    g_pipelineLibraryLoaded = false;
    InteropRenderer* renderer = new InteropRenderer{};
    renderer->nativeOnly = !g_openGlBridgeRequested;
    if (cacheDirectory != nullptr) {
        const jchar* chars = env->GetStringChars(cacheDirectory, nullptr);
        if (chars != nullptr) {
            static_assert(sizeof(wchar_t) == sizeof(jchar), "Windows wide strings are UTF-16");
            renderer->cacheDirectory.assign(reinterpret_cast<const wchar_t*>(chars),
                    static_cast<size_t>(env->GetStringLength(cacheDirectory)));
            env->ReleaseStringChars(cacheDirectory, chars);
        }
    }
    if (!initializeInteropRenderer(renderer, width, height, parallelSectionRecording == JNI_TRUE,
            uploadRingBufferMiB, terrainArenaPageMiB, maxTerrainArenaMiB, env)) {
        destroyInteropRenderer(renderer);
        return nullptr;
    }
    const jlong handles[] = {
        static_cast<jlong>(reinterpret_cast<intptr_t>(renderer->d3d11Device)),
        static_cast<jlong>(reinterpret_cast<intptr_t>(renderer->interopTexture)),
        static_cast<jlong>(reinterpret_cast<intptr_t>(renderer->sharedFenceHandle)),
        static_cast<jlong>(reinterpret_cast<intptr_t>(renderer->sharedGlDoneFenceHandle)),
        static_cast<jlong>(reinterpret_cast<intptr_t>(renderer->interopDepth))
    };
    jlongArray result = env->NewLongArray(5);
    if (result == nullptr) {
        destroyInteropRenderer(renderer);
        return nullptr;
    }
    env->SetLongArrayRegion(result, 0, 5, handles);
    if (env->ExceptionCheck()) {
        destroyInteropRenderer(renderer);
        return nullptr;
    }
    g_interopRenderer = renderer;
    return result;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_redondoguibi_direct_NativeDx12_initializationCacheStats(JNIEnv* env, jclass) {
    const jint stats[] = {g_shaderCacheHits.load(), g_shadersCompiled.load(), g_pipelineLibraryLoaded ? 1 : 0};
    jintArray result = env->NewIntArray(3);
    if (result != nullptr) env->SetIntArrayRegion(result, 0, 3, stats);
    return result;
}

// Retorna o novo ponteiro da textura D3D11. O Java deve desregistrar o objeto WGL antes.
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_redondoguibi_direct_NativeDx12_resizeInterop(JNIEnv* env, jclass, jint width, jint height) {
    InteropRenderer* renderer = g_interopRenderer;
    if (renderer == nullptr || width <= 0 || height <= 0) {
        throwJava(env, "DX12/OpenGL interop resize received an invalid state or size.");
        return nullptr;
    }
    bool acquired=renderer->colorAcquired||renderer->depthBridgeAcquired||renderer->worldOutputAcquired;
    releaseBridgeInterop(renderer);
    if (renderer->d3d11Context) renderer->d3d11Context->Flush();
    if (acquired || backendOwnsImages(renderer)) {
        // The terrain queue already waits for the backend's preceding use of
        // these images. Drain past that wait before releasing the targets.
        ID3D12Fence* drain=nullptr;
        bool complete=SUCCEEDED(renderer->device->CreateFence(0,D3D12_FENCE_FLAG_NONE,IID_PPV_ARGS(&drain)))
                &&SUCCEEDED(renderer->queue->Signal(drain,1))&&waitFence(renderer,drain,1);
        release(drain);if(!complete){throwJava(env,"Could not drain the color ownership release before resize");return nullptr;}
    }
    if (!waitFence(renderer, renderer->fence, renderer->lastSignaledValue)) {
        throwJava(env, "DX12/OpenGL interop timed out waiting for the GPU before resizing.");
        return nullptr;
    }
    releaseSizeResources(renderer);
    renderer->width = static_cast<UINT>(width);
    renderer->height = static_cast<UINT>(height);
    if (!createSizeResources(renderer, env)) {
        return nullptr;
    }
    const jlong handles[] = {reinterpret_cast<jlong>(renderer->interopTexture), reinterpret_cast<jlong>(renderer->interopDepth)};
    jlongArray result = env->NewLongArray(2);
    if (result) env->SetLongArrayRegion(result, 0, 2, handles);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_configurePackGeometry(JNIEnv* env, jclass, jstring source) {
    auto* renderer = g_interopRenderer;
    if (!renderer || !source) { throwJava(env, "Missing geometry renderer or source"); return; }
    if (!waitFence(renderer, renderer->fence, renderer->lastSignaledValue)) {
        throwJava(env, "Previous geometry frame is still in flight");
        return;
    }
    const char* text = env->GetStringUTFChars(source, nullptr);
    if (!text) return;
    std::string hooks(text);
    env->ReleaseStringUTFChars(source, text);
    std::string failure;
    if (!compilePackGeometry(renderer, hooks, failure)) {
        jclass illegal = env->FindClass("java/lang/IllegalArgumentException");
        if (illegal) env->ThrowNew(illegal, failure.c_str());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_setPackGeometryOptions(JNIEnv* env, jclass, jfloatArray values,
        jboolean sceneInputs, jboolean shadows) {
    auto* renderer = g_interopRenderer;
    if (!renderer || !values || env->GetArrayLength(values) != kPackOptionCount) {
        throwJava(env, "Invalid shaderpack geometry options");
        return;
    }
    env->GetFloatArrayRegion(values, 0, kPackOptionCount, renderer->packOptions);
    renderer->packSceneInputs = sceneInputs == JNI_TRUE;
    renderer->packShadows = shadows == JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_configureRenderPasses(JNIEnv* env, jclass, jobjectArray sources) {
    InteropRenderer* renderer = g_interopRenderer;
    const jsize count = sources != nullptr ? env->GetArrayLength(sources) : 0;
    if (renderer == nullptr || count > static_cast<jsize>(kMaxExtensionPasses)) {
        throwJava(env, "Direct extension pass configuration is invalid.");
        return;
    }
    if (!waitFence(renderer, renderer->fence, renderer->lastSignaledValue)) {
        throwJava(env, "DX12 timed out before reconfiguring extension render passes.");
        return;
    }
    std::vector<std::string> passSources;
    passSources.reserve(static_cast<size_t>(count));
    for (jsize index = 0; index < count; ++index) {
        auto source = static_cast<jstring>(env->GetObjectArrayElement(sources, index));
        if (source == nullptr) {
            throwJava(env, "Direct extension pass shader source must not be null.");
            return;
        }
        const char* text = env->GetStringUTFChars(source, nullptr);
        if (text == nullptr) {
            env->DeleteLocalRef(source);
            return;
        }
        passSources.emplace_back(text);
        env->ReleaseStringUTFChars(source, text);
        env->DeleteLocalRef(source);
        if (env->ExceptionCheck()) {
            return;
        }
    }
    configureExtensionPasses(renderer, passSources, env);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_redondoguibi_direct_NativeDx12_interopAdapterName(JNIEnv* env, jclass) {
    if (g_interopRenderer == nullptr) {
        return nullptr;
    }
    return env->NewStringUTF(g_interopRenderer->adapterName.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_redondoguibi_direct_NativeDx12_interopFeatureFlags(JNIEnv*, jclass) {
    return g_interopRenderer != nullptr ? static_cast<jint>(g_interopRenderer->featureFlags) : 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_redondoguibi_direct_NativeDx12_isCurrentFrameSlotReady(JNIEnv* env, jclass) {
    if (g_interopRenderer == nullptr) {
        throwJava(env, "DX12/OpenGL interop is not initialized.");
        return JNI_FALSE;
    }
    bool ready = false;
    if (!currentFrameSlotReady(g_interopRenderer, env, &ready)) {
        return JNI_FALSE;
    }
    if (ready) {
        // Reclaim completed arena ranges before Java starts staging this frame's chunk uploads.
        releaseCompleted(g_interopRenderer);
        if (!g_interopRenderer->uploadOpen) {
            g_interopRenderer->slots[g_interopRenderer->slotIndex].uploadOffset = 0;
        }
    }
    return ready ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_redondoguibi_direct_NativeDx12_renderInterop(JNIEnv* env, jclass, jfloatArray matrix,
        jdouble cameraX, jdouble cameraY, jdouble cameraZ, jfloat renderDistance,
        jlong frameIndex, jfloat elapsedSeconds, jfloatArray passUniforms,
        jboolean useGpuSynchronization, jboolean useExecuteIndirect) {
    if (g_interopRenderer == nullptr) {
        throwJava(env, "DX12/OpenGL interop is not initialized.");
        return -1;
    }
    const jsize expectedUniforms = static_cast<jsize>(
            g_interopRenderer->extensionPasses.size() * kPassUniformFloatCount);
    if (matrix == nullptr || env->GetArrayLength(matrix) != 28 || frameIndex < 0
            || (expectedUniforms > 0 && (passUniforms == nullptr
                || env->GetArrayLength(passUniforms) != expectedUniforms))) {
        throwJava(env, "DX12 terrain rendering received an invalid matrix or frame index.");
        return -1;
    }
    jfloat values[28];
    env->GetFloatArrayRegion(matrix, 0, 28, values);
    if (env->ExceptionCheck()) {
        return -1;
    }
    float uniformValues[kMaxExtensionPasses * kPassUniformFloatCount];
    if (expectedUniforms > 0) {
        env->GetFloatArrayRegion(passUniforms, 0, expectedUniforms, uniformValues);
        if (env->ExceptionCheck()) {
            return -1;
        }
    }
    bool gpuUsed = false;
    bool frameSkipped = false;
    if (!renderInteropFrame(g_interopRenderer, values, cameraX, cameraY, cameraZ, renderDistance,
            static_cast<UINT64>(frameIndex), elapsedSeconds,
            expectedUniforms > 0 ? uniformValues : nullptr,
            useGpuSynchronization == JNI_TRUE, useExecuteIndirect == JNI_TRUE,
            env, &gpuUsed, &frameSkipped)) {
        return -1;
    }
    if (frameSkipped) {
        return 2;
    }
    return gpuUsed ? 1 : 0;
}

// 1 means complete, 0 means pending, and -1 means device/fence failure.
extern "C" JNIEXPORT jint JNICALL
Java_com_redondoguibi_direct_NativeDx12_pollInteropFence(JNIEnv*, jclass, jlong value) {
    InteropRenderer* renderer = g_interopRenderer;
    if (renderer == nullptr || value < 0 || renderer->gpuSyncFault.load()) {
        return -1;
    }
    const UINT64 completed = renderer->fence->GetCompletedValue();
    if (completed == kFenceError) {
        renderer->gpuSyncFault.store(true);
        return -1;
    }
    return completed >= static_cast<UINT64>(value) ? 1 : 0;
}

// CPU fallback for a frame that was skipped or whose GLsync has completed.
extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_signalInteropFence(JNIEnv* env, jclass, jlong value) {
    if (g_interopRenderer == nullptr || value < 0
            || FAILED(g_interopRenderer->glDoneFence->Signal(static_cast<UINT64>(value)))) {
        throwJava(env, "DX12/OpenGL interop could not CPU-signal the OpenGL completion fence.");
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_redondoguibi_direct_NativeDx12_hasInteropGpuSyncFault(JNIEnv*, jclass) {
    return g_interopRenderer != nullptr && g_interopRenderer->gpuSyncFault.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_updateTerrainSectionV2(JNIEnv* env, jclass, jlong key,
        jint sectionX, jint sectionY, jint sectionZ, jobject vertexData, jint vertexCount,
        jobject indexData, jintArray layerIndexCounts) {
    InteropRenderer* renderer = g_interopRenderer;
    if (renderer == nullptr) {
        return;
    }
    // Invalidate before replacing/deleting any section, including allocator address
    // reuse. Pointer equality cannot establish that cached mesh metadata is current.
    renderer->visibleOrderValid = false;
    if (vertexData == nullptr || indexData == nullptr || vertexCount <= 0 || layerIndexCounts == nullptr
            || env->GetArrayLength(layerIndexCounts) != static_cast<jsize>(kLayerCount)) {
        throwJava(env, "DX12 terrain section data is incomplete.");
        return;
    }
    jint counts[kLayerCount];
    env->GetIntArrayRegion(layerIndexCounts, 0, kLayerCount, counts);
    if (env->ExceptionCheck()) {
        return;
    }
    jlong indexCount = 0;
    for (UINT layer = 0; layer < kLayerCount; ++layer) {
        if (counts[layer] < 0) {
            throwJava(env, "DX12 terrain layer index count is negative.");
            return;
        }
        indexCount += counts[layer];
    }
    const jlong vertexBytes = static_cast<jlong>(vertexCount) * kVertexStride;
    const jlong indexBytes = indexCount * static_cast<jlong>(sizeof(UINT32));
    // Cheap rejection before any CPU work: a full arena must not cost a face-group partition per section.
    if (!arenaCanFit(renderer, static_cast<UINT64>(vertexBytes) + static_cast<UINT64>(indexCount) * (vertexCount <= 65536 ? sizeof(UINT16) : sizeof(UINT32)))) {
        renderer->arenaRejected = true;
        return;
    }
    const void* vertices = env->GetDirectBufferAddress(vertexData);
    const void* indices = env->GetDirectBufferAddress(indexData);
    if (indexCount == 0 || vertices == nullptr || indices == nullptr
            || env->GetDirectBufferCapacity(vertexData) < vertexBytes
            || env->GetDirectBufferCapacity(indexData) < indexBytes
            || vertexBytes + indexBytes > std::numeric_limits<UINT>::max()) {
        throwJava(env, "DX12 terrain section buffers have invalid direct-buffer sizes.");
        return;
    }

    const auto* allIndices=static_cast<const UINT*>(indices);
    const UINT transparentStart=static_cast<UINT>(counts[0])+static_cast<UINT>(counts[1])+static_cast<UINT>(counts[2]);
    if(counts[3]%6!=0){throwJava(env,"Invalid translucent quads");return;}
    for(jlong i=0;i<indexCount;i++)if(allIndices[i]>=static_cast<UINT>(vertexCount)){
        throwJava(env,"Terrain index references an invalid vertex");return;
    }

    // Face groups: stable partition of each opaque/cutout layer by exact quad facing.
    FaceGroup faces[kCulledLayers][kFaceCount] = {};
    bool windAnimated[kCulledLayers] = {};
    bool waveAnimated[kCulledLayers] = {};
    static thread_local std::vector<UINT> orderedIndices;
    orderedIndices.resize(static_cast<size_t>(indexCount));
    partitionFaceGroups(static_cast<const uint8_t*>(vertices), allIndices, counts, orderedIndices.data(),
            faces, windAnimated, waveAnimated);
    const UINT* uploadIndices = orderedIndices.data();

    const bool compactIndices=vertexCount<=65536;
    const UINT64 gpuIndexBytes=static_cast<UINT64>(indexCount)*(compactIndices?sizeof(UINT16):sizeof(UINT32));
    auto writeIndices=[&](void* destination){
        if(compactIndices){auto* output=static_cast<UINT16*>(destination);for(jlong i=0;i<indexCount;i++)output[i]=static_cast<UINT16>(uploadIndices[i]);}
        else std::memcpy(destination,uploadIndices,static_cast<size_t>(indexBytes));
    };
    // Staging and the persistent arena both use the smallest exact index representation.
    const UINT64 totalBytes = static_cast<UINT64>(vertexBytes) + gpuIndexBytes;
    ArenaPage* page = nullptr;
    UINT64 arenaOffset = 0;
    UINT64 arenaBytes = 0;
    UINT64 uploadOffset = 0;
    if (!allocateArenaRange(renderer, totalBytes, &page, &arenaOffset, &arenaBytes)) {
        renderer->arenaRejected = true;
        return;
    }
    if (!ensureUploadOpen(renderer)) {
        freeArenaRange(page, arenaOffset, arenaBytes);
        throwJava(env, "Direct could not open the current frame's upload command list.");
        return;
    }
    const bool useUploadRing = reserveUploadRange(renderer, totalBytes, 256, &uploadOffset);

    if (!page->uploadQueued) {
        if (page->state == kTerrainBufferState) {
            const D3D12_RESOURCE_BARRIER toCopy = transition(page->resource,
                    kTerrainBufferState, D3D12_RESOURCE_STATE_COPY_DEST);
            renderer->uploadList->ResourceBarrier(1, &toCopy);
        } else if (page->state != D3D12_RESOURCE_STATE_COMMON) {
            freeArenaRange(page, arenaOffset, arenaBytes);
            throwJava(env, "Direct terrain arena page entered an unexpected resource state.");
            return;
        }
        page->state = D3D12_RESOURCE_STATE_COPY_DEST;
        page->uploadQueued = true;
        renderer->uploadPages.push_back(page);
    }

    if (useUploadRing) {
        FrameSlot& uploadSlot = renderer->slots[renderer->slotIndex];
        std::memcpy(uploadSlot.uploadMapped + uploadOffset, vertices, static_cast<size_t>(vertexBytes));
        writeIndices(uploadSlot.uploadMapped + uploadOffset + vertexBytes);
        renderer->uploadList->CopyBufferRegion(page->resource, arenaOffset,
                uploadSlot.uploadBuffer, uploadOffset, totalBytes);
    } else {
        // Oversized per-frame batches use a one-shot staging resource, retired behind this frame's fence.
        ID3D12Resource* upload = nullptr;
        void* mapped = nullptr;
        const D3D12_RANGE noRead = {0, 0};
        if (!createBuffer(renderer, D3D12_HEAP_TYPE_UPLOAD, totalBytes,
                    D3D12_RESOURCE_STATE_GENERIC_READ, &upload)
                || FAILED(upload->Map(0, &noRead, &mapped))) {
            release(upload);
            freeArenaRange(page, arenaOffset, arenaBytes);
            throwJava(env, "Direct could not allocate overflow staging memory for a terrain section.");
            return;
        }
        std::memcpy(mapped, vertices, static_cast<size_t>(vertexBytes));
        writeIndices(static_cast<uint8_t*>(mapped) + vertexBytes);
        const D3D12_RANGE writtenRange = {0, static_cast<SIZE_T>(totalBytes)};
        upload->Unmap(0, &writtenRange);
        renderer->uploadList->CopyBufferRegion(page->resource, arenaOffset, upload, 0, totalBytes);
        retire(renderer, upload);
    }

    TerrainSection* section = new TerrainSection{};
    {
        uint16_t low[3] = {0xFFFF, 0xFFFF, 0xFFFF}, high[3] = {0, 0, 0};
        const auto* bytes = static_cast<const uint8_t*>(vertices);
        for (jint i = 0; i < vertexCount; ++i) {
            uint16_t position[3];
            std::memcpy(position, bytes + static_cast<size_t>(i) * kVertexStride, sizeof(position));
            for (int axis = 0; axis < 3; ++axis) {
                low[axis] = (std::min)(low[axis], position[axis]);
                high[axis] = (std::max)(high[axis], position[axis]);
            }
        }
        for (int axis = 0; axis < 3; ++axis) {
            section->boundsMin[axis] = low[axis] / 1024.0f - 16.0f;
            section->boundsMax[axis] = high[axis] / 1024.0f - 16.0f;
        }
    }
    section->key = key;
    section->x = sectionX;
    section->y = sectionY;
    section->z = sectionZ;
    section->page = page;
    section->allocationOffset = arenaOffset;
    section->allocationSize = arenaBytes;
    const D3D12_GPU_VIRTUAL_ADDRESS address = page->resource->GetGPUVirtualAddress() + arenaOffset;
    section->vertexView = {address, static_cast<UINT>(vertexBytes), kVertexStride};
    section->indexView = {address + vertexBytes, static_cast<UINT>(gpuIndexBytes), compactIndices?DXGI_FORMAT_R16_UINT:DXGI_FORMAT_R32_UINT};
    const size_t quads = static_cast<size_t>(counts[3]) / 6;
    section->transparentCenters.resize(quads);
    if (compactIndices) section->transparent16.resize(quads);
    else section->transparent32.resize(quads);
    for (size_t q = 0; q < quads; ++q) {
        const UINT* indices = allIndices + transparentStart + q * 6;
        if (compactIndices) std::copy_n(indices, 6, section->transparent16[q].begin());
        else std::copy_n(indices, 6, section->transparent32[q].begin());
        auto& center = section->transparentCenters[q];
        for (UINT i = 0; i < 6; ++i) {
            const auto* v = reinterpret_cast<const uint16_t*>(
                    static_cast<const uint8_t*>(vertices) + indices[i] * kVertexStride);
            for (UINT axis = 0; axis < 3; ++axis) center[axis] += (v[axis] / 1024.0f - 16) / 6.0f;
        }
    }
    UINT start = 0;
    for (UINT layer = 0; layer < kLayerCount; ++layer) {
        section->layerIndexCounts[layer] = static_cast<UINT>(counts[layer]);
        section->layerStart[layer] = start;
        start += section->layerIndexCounts[layer];
    }
    std::memcpy(section->faces, faces, sizeof(faces));
    std::memcpy(section->windAnimated, windAnimated, sizeof(windAnimated));
    std::memcpy(section->waveAnimated, waveAnimated, sizeof(waveAnimated));
    auto existing = renderer->sections.find(key);
    if (existing != renderer->sections.end()) {
        TerrainSection* previous = existing->second;
        const auto index = renderer->sectionIndices.find(key);
        if (index != renderer->sectionIndices.end() && index->second < renderer->sectionList.size()
                && renderer->sectionList[index->second] == previous) {
            renderer->sectionList[index->second] = section;
        } else {
            // Repair the auxiliary index only if its invariant was already broken.
            const auto position = std::find(renderer->sectionList.begin(), renderer->sectionList.end(), previous);
            if (position != renderer->sectionList.end()) {
                const size_t repairedIndex = static_cast<size_t>(position - renderer->sectionList.begin());
                renderer->sectionList[repairedIndex] = section;
                renderer->sectionIndices[key] = repairedIndex;
            } else {
                renderer->sectionIndices[key] = renderer->sectionList.size();
                renderer->sectionList.push_back(section);
            }
        }
        retireSection(renderer, previous);
        existing->second = section;
    } else {
        renderer->sections.emplace(key, section);
        renderer->sectionIndices.emplace(key, renderer->sectionList.size());
        renderer->sectionList.push_back(section);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_updateTerrainAtlasV2(JNIEnv* env, jclass, jobjectArray levels,
        jint width, jint height, jboolean compress, jint bc7EncoderThreads, jboolean preEncodedFlag) {
    const bool preEncoded = preEncodedFlag == JNI_TRUE;
    if (preEncoded && (compress != JNI_TRUE || width % 4 != 0 || height % 4 != 0)) {
        throwJava(env, "Pre-encoded DX12 atlas data must be BC7 with a 4-aligned base level.");
        return;
    }
    InteropRenderer* renderer = g_interopRenderer;
    if (renderer == nullptr) {
        throwJava(env, "DX12 terrain atlas upload requires an initialized renderer.");
        return;
    }
    const jsize levelCount = levels != nullptr ? env->GetArrayLength(levels) : 0;
    if (levelCount < 1 || levelCount > kMaxAtlasLevels || width <= 0 || height <= 0) {
        throwJava(env, "DX12 terrain atlas dimensions or mip chain are invalid.");
        return;
    }
    const void* data[kMaxAtlasLevels] = {};
    for (jsize level = 0; level < levelCount; ++level) {
        jobject buffer = env->GetObjectArrayElement(levels, level);
        const uint64_t levelWidth = (std::max)(1u, static_cast<UINT>(width) >> level);
        const uint64_t levelHeight = (std::max)(1u, static_cast<UINT>(height) >> level);
        const uint64_t bytes = preEncoded
                ? direct::bc7LevelSize(static_cast<uint32_t>(levelWidth), static_cast<uint32_t>(levelHeight))
                : levelWidth * levelHeight * 4;
        const void* pixels = buffer != nullptr ? env->GetDirectBufferAddress(buffer) : nullptr;
        const jlong capacity = buffer != nullptr ? env->GetDirectBufferCapacity(buffer) : -1;
        if (buffer != nullptr) {
            env->DeleteLocalRef(buffer); // o array Java mantém o buffer vivo
        }
        if (pixels == nullptr || capacity < 0 || bytes > static_cast<uint64_t>(capacity)) {
            throwJava(env, "DX12 terrain atlas mip level buffer is invalid.");
            return;
        }
        data[level] = pixels;
    }
    const UINT encoderThreads = static_cast<UINT>((std::clamp)(bc7EncoderThreads, 1, 16));
    uploadAtlas(renderer, data, levelCount, static_cast<UINT>(width), static_cast<UINT>(height),
            compress == JNI_TRUE, encoderThreads, env, false, preEncoded);
}

// Pages and all occupied ranges are multiples of 256 bytes. Retired ranges become
// available here only after the frame fence hands them back to the allocator.
extern "C" JNIEXPORT jlong JNICALL
Java_com_redondoguibi_direct_NativeDx12_largestTerrainAllocation(JNIEnv*, jclass) {
    const auto* renderer = g_interopRenderer;
    if (!renderer) return 0;
    const UINT64 remaining = renderer->maxTerrainArenaBytes - renderer->terrainArenaBytes;
    UINT64 largest = remaining >= renderer->terrainArenaPageBytes ? remaining / 65536 * 65536 : 0;
    for (const ArenaPage* page : renderer->arenaPages) {
        for (const auto& range : page->freeRanges) largest = (std::max)(largest, range.second);
    }
    return static_cast<jlong>(largest);
}

// True once if an upload since the last call did not fit the arena (the section was not stored).
extern "C" JNIEXPORT jboolean JNICALL
Java_com_redondoguibi_direct_NativeDx12_consumeArenaRejection(JNIEnv*, jclass) {
    if (g_interopRenderer == nullptr || !g_interopRenderer->arenaRejected) return JNI_FALSE;
    g_interopRenderer->arenaRejected = false;
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_removeTerrainSection(JNIEnv*, jclass, jlong key) {
    if (g_interopRenderer == nullptr) {
        return;
    }
    auto existing = g_interopRenderer->sections.find(key);
    if (existing != g_interopRenderer->sections.end()) {
        TerrainSection* section = existing->second;
        auto& renderer = *g_interopRenderer;
        renderer.visibleOrderValid = false;
        const auto index = renderer.sectionIndices.find(key);
        size_t removeIndex = renderer.sectionList.size();
        if (index != renderer.sectionIndices.end() && index->second < renderer.sectionList.size()
                && renderer.sectionList[index->second] == section) {
            removeIndex = index->second;
        } else {
            // Repair path is intentionally linear; normal section removal stays O(1).
            const auto position = std::find(renderer.sectionList.begin(), renderer.sectionList.end(), section);
            if (position != renderer.sectionList.end()) {
                removeIndex = static_cast<size_t>(position - renderer.sectionList.begin());
            }
        }
        renderer.sectionIndices.erase(key);
        if (removeIndex < renderer.sectionList.size()) {
            TerrainSection* moved = renderer.sectionList.back();
            renderer.sectionList[removeIndex] = moved;
            renderer.sectionList.pop_back();
            if (removeIndex < renderer.sectionList.size()) {
                renderer.sectionIndices[moved->key] = removeIndex;
            }
        }
        retireSection(g_interopRenderer, section);
        renderer.sections.erase(existing);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_clearTerrain(JNIEnv*, jclass) {
    if (g_interopRenderer != nullptr) {
        retireTerrainSections(g_interopRenderer);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_shutdownInterop(JNIEnv*, jclass) {
    destroyInteropRenderer(g_interopRenderer);
    g_interopRenderer = nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_updateLightmap(JNIEnv* env, jclass, jobject pixels) {
    if (!g_interopRenderer || !pixels || env->GetDirectBufferCapacity(pixels) < 1024) {
        throwJava(env, "Invalid lightmap pixels."); return;
    }
    auto* renderer = g_interopRenderer;
    if (renderer->lightmap) {
        if (patchTexture(renderer, renderer->lightmap, kLightmapReadState, renderer->lightmap->GetDesc(),
                0, 0, 0, 16, 16, pixels, 16, 64, env) || env->ExceptionCheck()) return;
        // The frame ring is exhausted. Keep this lighting update via the full upload path.
    }
    const void* data[] = {env->GetDirectBufferAddress(pixels)};
    uploadAtlas(g_interopRenderer, data, 1, 16, 16, false, 1, env, true);
}
extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_setVisibleSections(JNIEnv* env, jclass, jlongArray keys, jint count, jboolean exactCoverage) {
    if (!g_interopRenderer || !keys || count < 0 || count > env->GetArrayLength(keys)) {
        throwJava(env, "Invalid visible terrain selection."); return;
    }
    auto* renderer = g_interopRenderer;
    // Reuse scratch storage: the Java caller submits this selection each frame.
    // Keep the live selection intact if JNI rejects the copy.
    renderer->incomingVisibleKeys.resize(count);
    env->GetLongArrayRegion(keys, 0, count, renderer->incomingVisibleKeys.data());
    if (env->ExceptionCheck()) return;
    if (!renderer->useVisibleKeys || renderer->exactVisibleCoverage != (exactCoverage == JNI_TRUE)
            || renderer->visibleKeys != renderer->incomingVisibleKeys) {
        renderer->visibleOrderValid = false;
        renderer->visibleKeys.swap(renderer->incomingVisibleKeys);
    }
    renderer->useVisibleKeys = true;
    renderer->exactVisibleCoverage = exactCoverage == JNI_TRUE;
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_redondoguibi_direct_NativeDx12_waitInteropFrame(JNIEnv* env, jclass, jlong value) {
    if (!g_interopRenderer || value < 0 || !waitFence(g_interopRenderer, g_interopRenderer->fence, value)) {
        throwJava(env, "DX12 frame did not complete before composition."); return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_setShadowSections(JNIEnv* env,jclass,jlongArray keys){
    auto* r=g_interopRenderer;if(!r||!keys){throwJava(env,"Invalid shadow terrain selection");return;}
    jsize count=env->GetArrayLength(keys);std::vector<jlong> values(count);
    env->GetLongArrayRegion(keys,0,count,values.data());if(env->ExceptionCheck())return;
    r->shadowKeys.clear();r->shadowKeys.insert(values.begin(),values.end());r->useShadowKeys=true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_redondoguibi_direct_NativeDx12_isAtlasCompressed(JNIEnv*, jclass) {
    return g_interopRenderer && g_interopRenderer->atlas
        && g_interopRenderer->atlas->GetDesc().Format == DXGI_FORMAT_BC7_UNORM;
}
extern "C" JNIEXPORT jint JNICALL
Java_com_redondoguibi_direct_NativeDx12_atlasMipLevels(JNIEnv*, jclass) {
    return g_interopRenderer && g_interopRenderer->atlas ? g_interopRenderer->atlas->GetDesc().MipLevels : 0;
}
extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_encodeAtlasRegion(JNIEnv* env, jclass, jobject input, jobject output,
        jint width, jint height, jint threads) {
    if (!input || !output || width <= 0 || height <= 0
            || env->GetDirectBufferCapacity(input) < static_cast<jlong>(width) * height * 4
            || env->GetDirectBufferCapacity(output) < static_cast<jlong>(direct::bc7LevelSize(width, height))) {
        throwJava(env, "Invalid BC7 sprite buffers."); return;
    }
    direct::encodeBc7Level(static_cast<const uint8_t*>(env->GetDirectBufferAddress(input)), width, height,
            static_cast<uint8_t*>(env->GetDirectBufferAddress(output)), (std::clamp)(threads, 1, 16));
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_redondoguibi_direct_NativeDx12_updateAtlasRegion(JNIEnv* env, jclass, jobject pixels,
        jint level, jint x, jint y, jint width, jint height) {
    auto* renderer = g_interopRenderer;
    if (!renderer || !renderer->atlas || !pixels || level < 0 || x < 0 || y < 0 || width <= 0 || height <= 0) {
        throwJava(env, "Invalid atlas region."); return JNI_FALSE;
    }
    const auto desc = renderer->atlas->GetDesc();
    const bool bc7 = desc.Format == DXGI_FORMAT_BC7_UNORM;
    if (level >= desc.MipLevels || static_cast<UINT64>(x) + width > (std::max)(1ULL, desc.Width >> level)
            || static_cast<UINT64>(y) + height > (std::max)(1u, desc.Height >> level)
            || (bc7 && ((x % 4) || (y % 4)))) {
        throwJava(env, "Atlas region exceeds its mip bounds."); return JNI_FALSE;
    }
    const UINT rows = bc7 ? (height + 3) / 4 : height;
    const UINT rowBytes = bc7 ? ((width + 3) / 4) * 16 : width * 4;
    return patchTexture(renderer, renderer->atlas, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
            desc, level, x, y, width, height, pixels, rows, rowBytes, env);
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_setProfilingEnabled(JNIEnv* env, jclass, jboolean enabled) {
    auto* renderer = g_interopRenderer;
    if (!renderer) return;
    if (enabled && !renderer->timestampHeap) {
        D3D12_QUERY_HEAP_DESC desc = {};
        desc.Type = D3D12_QUERY_HEAP_TYPE_TIMESTAMP;
        desc.Count = kFramesInFlight * 2;
        if (FAILED(renderer->device->CreateQueryHeap(&desc, IID_PPV_ARGS(&renderer->timestampHeap)))
                || !createBuffer(renderer, D3D12_HEAP_TYPE_READBACK, desc.Count * sizeof(UINT64),
                    D3D12_RESOURCE_STATE_COPY_DEST, &renderer->timestampReadback)
                || FAILED(renderer->queue->GetTimestampFrequency(&renderer->timestampFrequency))) {
            throwJava(env, "Could not initialize GPU profiling."); return;
        }
    }
    if (enabled && !renderer->worldTimestampHeap) {
        D3D12_QUERY_HEAP_DESC desc = {};
        desc.Type = D3D12_QUERY_HEAP_TYPE_TIMESTAMP;
        desc.Count = kWorldTimers * 3;
        if (FAILED(renderer->device->CreateQueryHeap(&desc, IID_PPV_ARGS(&renderer->worldTimestampHeap)))
                || !createBuffer(renderer, D3D12_HEAP_TYPE_READBACK, desc.Count * sizeof(UINT64),
                    D3D12_RESOURCE_STATE_COPY_DEST, &renderer->worldTimestampReadback)) {
            release(renderer->worldTimestampHeap);
            throwJava(env, "Could not initialize world GPU profiling."); return;
        }
    }
    renderer->profiling = enabled;
}
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_redondoguibi_direct_NativeDx12_frameMetrics(JNIEnv* env, jclass) {
    auto* renderer = g_interopRenderer;
    if (!renderer) return nullptr;
    double gpuMs = -1;
    const UINT index = (renderer->slotIndex + kFramesInFlight - 1) % kFramesInFlight;
    if (renderer->profiling && renderer->slots[index].timestampValid && renderer->slots[index].fenceValue > 0
            && renderer->fence->GetCompletedValue() >= renderer->slots[index].fenceValue) {
        const UINT query = index * 2;
        const D3D12_RANGE range = {query * sizeof(UINT64), (query + 2) * sizeof(UINT64)};
        void* data = nullptr;
        if (SUCCEEDED(renderer->timestampReadback->Map(0, &range, &data))) {
            const auto* values = static_cast<const UINT64*>(data) + query;
            if(values[1]>=values[0])gpuMs = static_cast<double>(values[1] - values[0]) * 1000.0 / renderer->timestampFrequency;
            const D3D12_RANGE noWrite = {0,0};
            renderer->timestampReadback->Unmap(0, &noWrite);
        }
    }
    const UINT draws = renderer->slots[index].drawCount;
    UINT64 uploadReserved=0;
    for(const auto& frame:renderer->slots)uploadReserved+=frame.uploadCapacity;
    const double values[] = {gpuMs, static_cast<double>(renderer->visible.size()), static_cast<double>(draws),
        static_cast<double>(renderer->terrainArenaBytes),static_cast<double>(uploadReserved),
        static_cast<double>(renderer->visibleCulledLayerIndices),static_cast<double>(renderer->submittedCulledLayerIndices)};
    constexpr jsize count = static_cast<jsize>(sizeof(values) / sizeof(values[0]));
    jdoubleArray result = env->NewDoubleArray(count);
    if (result) env->SetDoubleArrayRegion(result, 0, count, values);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_setFaceCullingEnabled(JNIEnv*, jclass, jboolean enabled) {
    if (g_interopRenderer == nullptr) return;
    const bool disabled = enabled != JNI_TRUE;
    if (g_interopRenderer->faceCullingDisabled != disabled) {
        g_interopRenderer->faceCullingDisabled = disabled;
        g_interopRenderer->visibleOrderValid = false;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_redondoguibi_direct_NativeDx12_setShadowCasterCullingEnabled(JNIEnv*, jclass, jboolean enabled) {
    if (g_interopRenderer != nullptr) g_interopRenderer->shadowCullingDisabled = enabled != JNI_TRUE;
}

/** {shadow draws, sections skipped by shadow-caster culling} of the last shadow pass. */
extern "C" JNIEXPORT jintArray JNICALL
Java_com_redondoguibi_direct_NativeDx12_shadowCasterStats(JNIEnv* env, jclass) {
    jintArray result = env->NewIntArray(2);
    if (result == nullptr || g_interopRenderer == nullptr) return result;
    const jint values[2] = {static_cast<jint>(g_interopRenderer->shadowDrawCount), static_cast<jint>(g_interopRenderer->shadowCulledCount)};
    env->SetIntArrayRegion(result, 0, 2, values);
    return result;
}

/** {visible opaque/cutout indices, submitted indices} of the last selection, for tests/diagnostics. */
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_redondoguibi_direct_NativeDx12_faceCullingStats(JNIEnv* env, jclass) {
    if (g_interopRenderer == nullptr) return nullptr;
    const jlong values[] = {static_cast<jlong>(g_interopRenderer->visibleCulledLayerIndices),
            static_cast<jlong>(g_interopRenderer->submittedCulledLayerIndices)};
    jlongArray result = env->NewLongArray(2);
    if (result) env->SetLongArrayRegion(result, 0, 2, values);
    return result;
}

extern "C" JNIEXPORT void JNICALL Java_com_redondoguibi_direct_NativeDx12_setTerrainEffects(JNIEnv* env,jclass,jfloatArray settings){
    auto* r=g_interopRenderer;if(!r)return;
    if(!settings||env->GetArrayLength(settings)!=10){throwJava(env,"Invalid geometry settings");return;}
    float values[10];env->GetFloatArrayRegion(settings,0,10,values);
    for(UINT i=0;i<10;i++)if(!std::isfinite(values[i])){throwJava(env,"Nonfinite geometry setting");return;}
    for(UINT i=0;i<4;i++)if(values[i]<0||values[i]>1){throwJava(env,"Effect outside 0..1");return;}
    if(values[4]<0||values[4]>2||std::floor(values[4])!=values[4]||values[9]<0||values[9]>1){throwJava(env,"Invalid quality/weather");return;}
    std::memcpy(r->geometrySettings,values,sizeof(values));
}

extern "C" JNIEXPORT void JNICALL Java_com_redondoguibi_direct_NativeDx12_setMaterialEffects(JNIEnv* env,jclass,jfloatArray settings){
    auto* r=g_interopRenderer;if(!r)return;
    if(!settings||env->GetArrayLength(settings)!=4){throwJava(env,"Expected four material strengths");return;}
    float values[4];env->GetFloatArrayRegion(settings,0,4,values);
    for(float value:values)if(!std::isfinite(value)||value<0||value>1){throwJava(env,"Material strength outside 0..1");return;}
    std::memcpy(r->materialSettings,values,sizeof(values));
}

// Isolated functional probe; it never changes the active presentation path or frame timeline.
extern "C" JNIEXPORT jlong JNICALL Java_com_redondoguibi_direct_NativeDx12_createDirectMemoryProbe(JNIEnv* env,jclass){
    auto* r=g_interopRenderer;if(!r){throwJava(env,"Interop not initialized");return 0;}
    if(r->directMemoryProbeHandle)return reinterpret_cast<jlong>(r->directMemoryProbeHandle);
    D3D12_HEAP_PROPERTIES heap={};heap.Type=D3D12_HEAP_TYPE_DEFAULT;
    D3D12_RESOURCE_DESC desc={D3D12_RESOURCE_DIMENSION_TEXTURE2D,0,32,32,1,1,kColorFormat,{1,0},D3D12_TEXTURE_LAYOUT_UNKNOWN,D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET};
    if(FAILED(r->device->CreateCommittedResource(&heap,D3D12_HEAP_FLAG_SHARED,&desc,D3D12_RESOURCE_STATE_RENDER_TARGET,nullptr,IID_PPV_ARGS(&r->directMemoryProbe)))
       ||FAILED(r->device->CreateSharedHandle(r->directMemoryProbe,nullptr,GENERIC_ALL,nullptr,&r->directMemoryProbeHandle))){throwJava(env,"Direct memory probe export failed");return 0;}
    ID3D12CommandAllocator* allocator=nullptr;ID3D12GraphicsCommandList* list=nullptr;ID3D12DescriptorHeap* rtvHeap=nullptr;ID3D12Fence* fence=nullptr;
    HANDLE event=CreateEvent(nullptr,FALSE,FALSE,nullptr);bool success=false;
    D3D12_DESCRIPTOR_HEAP_DESC rtv={D3D12_DESCRIPTOR_HEAP_TYPE_RTV,1,D3D12_DESCRIPTOR_HEAP_FLAG_NONE,0};
    if(event&&SUCCEEDED(r->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,IID_PPV_ARGS(&allocator)))
       &&SUCCEEDED(r->device->CreateCommandList(0,D3D12_COMMAND_LIST_TYPE_DIRECT,allocator,nullptr,IID_PPV_ARGS(&list)))
       &&SUCCEEDED(r->device->CreateDescriptorHeap(&rtv,IID_PPV_ARGS(&rtvHeap)))
       &&SUCCEEDED(r->device->CreateFence(0,D3D12_FENCE_FLAG_NONE,IID_PPV_ARGS(&fence)))){
        auto view=rtvHeap->GetCPUDescriptorHandleForHeapStart();r->device->CreateRenderTargetView(r->directMemoryProbe,nullptr,view);
        const float color[]={.25f,.5f,.75f,1};list->ClearRenderTargetView(view,color,0,nullptr);
        auto barrier=transition(r->directMemoryProbe,D3D12_RESOURCE_STATE_RENDER_TARGET,D3D12_RESOURCE_STATE_COMMON);list->ResourceBarrier(1,&barrier);
        if(SUCCEEDED(list->Close())){ID3D12CommandList* lists[]={list};r->queue->ExecuteCommandLists(1,lists);
            success=SUCCEEDED(r->queue->Signal(fence,1))&&SUCCEEDED(fence->SetEventOnCompletion(1,event))&&WaitForSingleObject(event,kFenceWaitTimeoutMs)==WAIT_OBJECT_0;}
    }
    release(list);release(allocator);release(rtvHeap);release(fence);closeHandle(event);
    if(!success){throwJava(env,"Direct memory probe submission failed");return 0;}
    return reinterpret_cast<jlong>(r->directMemoryProbeHandle);
}

extern "C" JNIEXPORT jint JNICALL Java_com_redondoguibi_direct_NativeDx12_translucentFrameStatus(JNIEnv* env,jclass){
    auto* r=g_interopRenderer;if(!r){throwJava(env,"Interop not initialized");return -1;}
    bool ready=false;if(!currentFrameSlotReady(r,env,&ready))return -1;if(!ready)return 2;
    return r->translucentIndexBytes>r->slots[r->slotIndex].uploadCapacity?3:0;
}

extern "C" JNIEXPORT jlong JNICALL Java_com_redondoguibi_direct_NativeDx12_acquireColorInteropTarget(JNIEnv* env,jclass){
    auto* r=g_interopRenderer;if(!r){throwJava(env,"Interop not initialized");return 0;}
    if(!r->d3d11On12)return 0;
    if(!r->colorAcquired){ID3D11Resource* color=r->wrappedColor;r->d3d11On12->AcquireWrappedResources(&color,1);r->d3d11Context->Flush();r->colorAcquired=true;}
    return reinterpret_cast<jlong>(r->wrappedColor);
}
// The wrapped R32F depth bridge, acquired by D3D11On12 for WGL registration and validation; 0 when unavailable.
extern "C" JNIEXPORT jlong JNICALL Java_com_redondoguibi_direct_NativeDx12_acquireDepthBridgeTarget(JNIEnv* env,jclass){
    auto* r=g_interopRenderer;if(!r){throwJava(env,"Interop not initialized");return 0;}
    if(!r->d3d11On12||!r->wrappedDepthBridge||r->directBridge)return 0;
    if(!r->depthBridgeAcquired){r->d3d11On12->AcquireWrappedResources(&r->wrappedDepthBridge,1);r->d3d11Context->Flush();r->depthBridgeAcquired=true;}
    return reinterpret_cast<jlong>(r->wrappedDepthBridge);
}
// Selects the depth bridge after WGL accepted the aliased color and the bridge. Registration left
// both acquired, which is exactly the state OpenGL needs until the next D3D12 submission.
extern "C" JNIEXPORT void JNICALL Java_com_redondoguibi_direct_NativeDx12_configureDirectBridge(JNIEnv* env,jclass,jboolean enabled){
    auto* r=g_interopRenderer;if(!r){throwJava(env,"Interop not initialized");return;}
    if(r->nativeOnly)return; // always the native bridge
    if(enabled==JNI_TRUE&&(!r->colorAlias||!r->wrappedDepthBridge||!r->depthBridgeAcquired)){throwJava(env,"Depth bridge requires the aliased color target and an acquired depth bridge");return;}
    if(enabled!=JNI_TRUE&&r->depthBridgeAcquired){r->d3d11On12->ReleaseWrappedResources(&r->wrappedDepthBridge,1);r->d3d11Context->Flush();r->depthBridgeAcquired=false;}
    if(enabled==JNI_TRUE&&!r->colorAcquired){ID3D11Resource* color=r->wrappedColor;r->d3d11On12->AcquireWrappedResources(&color,1);r->d3d11Context->Flush();r->colorAcquired=true;}
    r->directBridge=enabled==JNI_TRUE;

}
extern "C" JNIEXPORT void JNICALL Java_com_redondoguibi_direct_NativeDx12_configureColorAlias(JNIEnv* env,jclass,jboolean enabled){
    auto* r=g_interopRenderer;if(!r){throwJava(env,"Interop not initialized");return;}
    if(r->nativeOnly)return; // no OpenGL copy target exists
    releaseColorInterop(r);
    if(enabled==JNI_TRUE){r->colorAlias=true;release(r->interopTexture);}
    else{
        if(!r->interopTexture){D3D11_TEXTURE2D_DESC desc={};desc.Width=r->width;desc.Height=r->height;desc.MipLevels=1;desc.ArraySize=1;desc.Format=kColorFormat;desc.SampleDesc.Count=1;desc.Usage=D3D11_USAGE_DEFAULT;desc.BindFlags=D3D11_BIND_RENDER_TARGET|D3D11_BIND_SHADER_RESOURCE;
            if(FAILED(r->d3d11Device->CreateTexture2D(&desc,nullptr,&r->interopTexture))){throwJava(env,"Fallback color target allocation failed");return;}}
        r->colorAlias=false;
    }
}

extern "C" JNIEXPORT jint JNICALL Java_com_redondoguibi_direct_NativeDx12_renderTranslucentInterop(JNIEnv* env,jclass type,jfloatArray matrix,jdouble cameraX,jdouble cameraY,jdouble cameraZ,jlong frameIndex){
    auto* r=g_interopRenderer;
    const TerrainSceneOffer sceneOffer = g_translucentSceneOffer;
    g_translucentSceneOffer = {};
    if(!r||!matrix||env->GetArrayLength(matrix)!=28||frameIndex<0||frameIndex>=INT64_MAX-1){throwJava(env,"Invalid translucent frame");return -1;}
    r->sceneTranslucentFence = 0;
    int status=Java_com_redondoguibi_direct_NativeDx12_translucentFrameStatus(env,type);if(status!=0)return status;
    auto& slot=r->slots[r->slotIndex];
    // Reject before importing the GL scene or recording commands. Every section's sorted
    // indices share the existing bounded upload ring; no unbounded emergency allocation.
    struct ImportFenceGuard { InteropRenderer* r;FrameSlot& slot;UINT64 value;bool submitted=false;~ImportFenceGuard(){if(!submitted){if(SUCCEEDED(r->queue->Signal(r->fence,value))){r->lastSignaledValue=value;slot.fenceValue=value;}}} } guard{r,slot,static_cast<UINT64>(frameIndex)+1};
    if(r->uploadOpen){throwJava(env,"Translucent frame cannot overtake pending uploads");return -1;}slot.uploadOffset=0;
    const bool intoScene = sceneOffer.color != nullptr;
    if (intoScene) {
        setTerrainSceneViews(r, sceneOffer);
        if (FAILED(r->queue->Wait(sceneOffer.fence, sceneOffer.value))) {
            throwJava(env, "Translucent scene wait failed");
            return -1;
        }
    } else if (r->directBridge ? !importTranslucentDepth(r, slot) : !importScene(r)) {
        throwJava(env, "Translucent scene import failed");
        return -1;
    }
    env->GetFloatArrayRegion(matrix,0,28,r->viewProjection);
    if (env->ExceptionCheck()) return -1;
    auto* constants = slot.passConstantsMapped + kMaxExtensionPasses * 1024;
    std::memcpy(constants, r->geometryConstants, sizeof(r->geometryConstants));
    auto* pipeline = packPipeline(r, 2);
    if (intoScene) {
        // The mirrored PS reads this extra float after the pack's normal b2 layout, within the same 1024-byte slot.
        static_assert(sizeof(r->geometryConstants) + sizeof(float) <= 1024);
        const float height = static_cast<float>(r->height);
        std::memcpy(constants + sizeof(r->geometryConstants), &height, sizeof(height));
        pipeline = r->packFlippedTranslucent[r->packLeanTranslucent ? 1 : 0];
    }
    auto* list=r->translucentList;if(FAILED(slot.translucent->Reset())||FAILED(list->Reset(slot.translucent,pipeline ? pipeline : r->translucentPipeline))){throwJava(env,"Translucent list reset failed");return -1;}
    if(r->profiling)list->EndQuery(r->timestampHeap,D3D12_QUERY_TYPE_TIMESTAMP,r->slotIndex*2);
    if(translucentNeedsSceneSnapshot(r)){
        bool needsColor=r->packSceneInputs||r->geometrySettings[1]>0||r->geometrySettings[2]>0;
        if (((needsColor && !r->sceneColor) || !r->sceneDepth) && !waitForTerrainBindings(r, env)) return -1;
        if(needsColor&&!r->sceneColor){
            auto desc=r->colorTarget->GetDesc();desc.Flags=D3D12_RESOURCE_FLAG_NONE;D3D12_HEAP_PROPERTIES heap={};heap.Type=D3D12_HEAP_TYPE_DEFAULT;
            if(FAILED(r->device->CreateCommittedResource(&heap,D3D12_HEAP_FLAG_NONE,&desc,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,nullptr,IID_PPV_ARGS(&r->sceneColor)))){throwJava(env,"Water scene allocation failed");return -1;}
            D3D12_SHADER_RESOURCE_VIEW_DESC srv={};srv.Format=kColorFormat;srv.ViewDimension=D3D12_SRV_DIMENSION_TEXTURE2D;srv.Shader4ComponentMapping=D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;srv.Texture2D.MipLevels=1;r->device->CreateShaderResourceView(r->sceneColor,&srv,materialSrv(r,64));
        }
        if(!r->sceneDepth){auto desc=r->depthTarget->GetDesc();desc.Flags=D3D12_RESOURCE_FLAG_NONE;D3D12_HEAP_PROPERTIES heap={};heap.Type=D3D12_HEAP_TYPE_DEFAULT;
            if(FAILED(r->device->CreateCommittedResource(&heap,D3D12_HEAP_FLAG_NONE,&desc,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,nullptr,IID_PPV_ARGS(&r->sceneDepth)))){throwJava(env,"Water depth snapshot allocation failed");return -1;}
            setDepthSrv(r,r->sceneDepth,65);
        }
        if(needsColor){
            D3D12_RESOURCE_BARRIER copy[]={transition(r->sceneColor,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,D3D12_RESOURCE_STATE_COPY_DEST),transition(r->colorTarget,D3D12_RESOURCE_STATE_RENDER_TARGET,D3D12_RESOURCE_STATE_COPY_SOURCE)};
            list->ResourceBarrier(2,copy);list->CopyResource(r->sceneColor,r->colorTarget);
            D3D12_RESOURCE_BARRIER restore[]={transition(r->sceneColor,D3D12_RESOURCE_STATE_COPY_DEST,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE),transition(r->colorTarget,D3D12_RESOURCE_STATE_COPY_SOURCE,D3D12_RESOURCE_STATE_RENDER_TARGET)};list->ResourceBarrier(2,restore);
        }
        D3D12_RESOURCE_BARRIER copyDepth[]={transition(r->sceneDepth,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,D3D12_RESOURCE_STATE_COPY_DEST),transition(r->depthTarget,D3D12_RESOURCE_STATE_DEPTH_WRITE,D3D12_RESOURCE_STATE_COPY_SOURCE)};
        list->ResourceBarrier(2,copyDepth);list->CopyResource(r->sceneDepth,r->depthTarget);
        D3D12_RESOURCE_BARRIER restoreDepth[]={transition(r->sceneDepth,D3D12_RESOURCE_STATE_COPY_DEST,D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE),transition(r->depthTarget,D3D12_RESOURCE_STATE_COPY_SOURCE,D3D12_RESOURCE_STATE_DEPTH_WRITE)};list->ResourceBarrier(2,restoreDepth);
    } else if (r->sceneColor || r->sceneDepth) {
        if (!waitForTerrainBindings(r, env)) return -1;
        releaseSceneSnapshots(r);
    }
    const auto rtv = (intoScene ? r->sceneTargetRtv : r->rtvHeap)->GetCPUDescriptorHandleForHeapStart();
    const auto dsv = (intoScene ? r->sceneTargetDsv : r->dsvHeap)->GetCPUDescriptorHandleForHeapStart();
    list->OMSetRenderTargets(1,&rtv,FALSE,&dsv);ID3D12DescriptorHeap* heaps[]={r->srvHeap};list->SetDescriptorHeaps(1,heaps);list->SetGraphicsRootSignature(r->rootSignature);list->SetGraphicsRootDescriptorTable(2,r->srvHeap->GetGPUDescriptorHandleForHeapStart());list->SetGraphicsRootConstantBufferView(3,slot.passConstants->GetGPUVirtualAddress()+kMaxExtensionPasses*1024);list->SetGraphicsRoot32BitConstants(0,28,r->viewProjection,0);list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    D3D12_VIEWPORT viewport={0,0,static_cast<float>(r->width),static_cast<float>(r->height),0,1};D3D12_RECT rect={0,0,static_cast<LONG>(r->width),static_cast<LONG>(r->height)};list->RSSetViewports(1,&viewport);list->RSSetScissorRects(1,&rect);
    auto& sections = r->transparentSections;
    const bool sameView = r->visibleOrderValid && r->sortedCamera[0] == cameraX
            && r->sortedCamera[1] == cameraY && r->sortedCamera[2] == cameraZ;
    if (!r->transparentSectionsSorted || !sameView) {
        sections.clear();
        for (const auto& entry : r->visible) {
            const auto* s = entry.section;
            if (s->transparentCenters.empty()) continue;
            double x = s->x + 8 - cameraX, y = s->y + 8 - cameraY, z = s->z + 8 - cameraZ;
            sections.push_back({s, x*x + y*y + z*z});
        }
        std::stable_sort(sections.begin(), sections.end(), [](const auto& a, const auto& b) {
            return a.distanceSquared > b.distanceSquared;
        });
        // Rebuilding the opaque selection invalidates even ties, which retain its traversal order.
        r->transparentSectionsSorted = sameView;
    }
    for (const auto& sorted : sections) {
        const auto* section = sorted.section;
        auto& order=section->transparentOrder;
        if(!section->transparentOrderValid||section->sortCamera[0]!=cameraX||section->sortCamera[1]!=cameraY||section->sortCamera[2]!=cameraZ){
            order.resize(section->transparentCenters.size());
            auto& distances=r->transparentDistances;distances.resize(order.size());
            for(UINT i=0;i<order.size();i++){
                order[i] = i;
                const auto& center = section->transparentCenters[i];
                double x=section->x+center[0]-cameraX,y=section->y+center[1]-cameraY,z=section->z+center[2]-cameraZ;
                distances[i]=x*x+y*y+z*z;
            }
            // Original quad index breaks ties exactly like a stable sort of the original mesh.
            std::sort(order.begin(),order.end(),[&](UINT a,UINT b){return distances[a]!=distances[b]?distances[a]>distances[b]:a<b;});
            section->sortCamera[0]=cameraX;section->sortCamera[1]=cameraY;section->sortCamera[2]=cameraZ;section->transparentOrderValid=true;
        }
        const bool compact = section->indexView.Format == DXGI_FORMAT_R16_UINT;
        const UINT64 bytes = order.size() * 6 * (compact ? sizeof(UINT16) : sizeof(UINT));
        UINT64 offset;
        if (!reserveMappedRange(slot, bytes, sizeof(UINT), &offset)) {
            throwJava(env, "Translucent index budget exceeded; retain vanilla layer");
            return -1;
        }
        if (compact) copySortedQuadIndices(slot.uploadMapped + offset, section->transparent16, order);
        else copySortedQuadIndices(slot.uploadMapped + offset, section->transparent32, order);
        D3D12_INDEX_BUFFER_VIEW indices = {slot.uploadBuffer->GetGPUVirtualAddress() + offset,
                static_cast<UINT>(bytes), section->indexView.Format};
        list->IASetIndexBuffer(&indices);
        list->IASetVertexBuffers(0,1,&section->vertexView);
        float positions[]={static_cast<float>(section->x-cameraX),static_cast<float>(section->y-cameraY),static_cast<float>(section->z-cameraZ),-1};UINT constants[5];std::memcpy(constants,positions,16);constants[4]=r->atlasIndex;list->SetGraphicsRoot32BitConstants(1,5,constants,0);list->DrawIndexedInstanced(static_cast<UINT>(order.size())*6,1,0,0,0);
    }
    if(FAILED(list->Close())){throwJava(env,"Translucent recording failed");return -1;}ID3D12CommandList* lists[]={list};r->queue->ExecuteCommandLists(1,lists);
    if(!intoScene && (r->directBridge ? !bridgeEnd(r,slot,true) : !copyToInteropTexture(r))){
        throwJava(env,"Translucent interop copy failed");return -1;
    }
    if(r->profiling){
        if(FAILED(slot.finish->Reset())||FAILED(r->finishList->Reset(slot.finish,nullptr))){throwJava(env,"Translucent profiling reset failed");return -1;}
        UINT query=r->slotIndex*2;r->finishList->EndQuery(r->timestampHeap,D3D12_QUERY_TYPE_TIMESTAMP,query+1);
        r->finishList->ResolveQueryData(r->timestampHeap,D3D12_QUERY_TYPE_TIMESTAMP,query,2,r->timestampReadback,query*sizeof(UINT64));
        if(FAILED(r->finishList->Close())){throwJava(env,"Translucent profiling close failed");return -1;}
        ID3D12CommandList* finish[]={r->finishList};r->queue->ExecuteCommandLists(1,finish);
    }
    UINT64 value=static_cast<UINT64>(frameIndex)+1;
    if(FAILED(r->queue->Signal(r->fence,value))){throwJava(env,"Translucent fence failed");return -1;}
    if (intoScene) r->sceneTranslucentFence = value;
    r->lastSignaledValue=value;slot.fenceValue=value;slot.timestampValid=r->profiling;slot.drawCount=static_cast<UINT>(sections.size());r->slotIndex=(r->slotIndex+1)%kFramesInFlight;guard.submitted=true;
    return 0;
}

extern "C" JNIEXPORT void JNICALL Java_com_redondoguibi_direct_NativeDx12_configureWorldPasses(JNIEnv* env,jclass,jobjectArray sources){
    auto* r=g_interopRenderer;if(!r){throwJava(env,"World backend unavailable");return;}
    const jsize count=sources?env->GetArrayLength(sources):0;
    if(count<1||count>static_cast<jsize>(kMaxWorldPasses)){throwIllegalArgument(env,"Direct supports 1-16 world passes.");return;}
    if(!waitFence(r,r->fence,r->lastSignaledValue)){throwJava(env,"DX12 timed out before reconfiguring world passes.");return;}
    std::vector<std::string> passSources;
    for(jsize index=0;index<count;++index){
        auto source=static_cast<jstring>(env->GetObjectArrayElement(sources,index));
        if(!source){throwJava(env,"World pass source must not be null.");return;}
        const char* text=env->GetStringUTFChars(source,nullptr);
        if(!text){env->DeleteLocalRef(source);return;}
        passSources.emplace_back(text);
        env->ReleaseStringUTFChars(source,text);
        env->DeleteLocalRef(source);
    }
    configureWorldGraph(r,passSources,env);
}
static jint renderWorld(JNIEnv* env, jfloatArray uniforms, jlong frameIndex, bool forwardColor) {
    auto* r=g_interopRenderer;
    if(!r||r->worldPasses.empty()||!uniforms||env->GetArrayLength(uniforms)!=r->worldPasses.size()*kPassUniformFloatCount||frameIndex<0||frameIndex>=INT64_MAX-1){throwJava(env,"Invalid world pass frame");return -1;}
    bool ready=false;if(!currentFrameSlotReady(r,env,&ready))return -1;if(!ready)return 2;
    auto& slot=r->slots[r->slotIndex];
    if(r->uploadOpen)return 2; // Defer; pending terrain uploads are not a backend failure.
    struct WorldFenceGuard{InteropRenderer* r;FrameSlot& slot;UINT64 value;bool submitted=false;~WorldFenceGuard(){if(!submitted&&SUCCEEDED(r->queue->Signal(r->fence,value))){r->lastSignaledValue=value;slot.fenceValue=value;}}} guard{r,slot,static_cast<UINT64>(frameIndex)+1};
    float values[kMaxWorldPasses*kPassUniformFloatCount]={};env->GetFloatArrayRegion(uniforms,0,env->GetArrayLength(uniforms),values);if(env->ExceptionCheck())return -1;
    // Optional GPU timing: before the scene import, at the first pass and after the output copy.
    const UINT worldTimerIndex=r->worldTimerNext;
    const UINT worldQuery=worldTimerIndex*3;
    ID3D12QueryHeap* worldTimer=r->profiling&&r->worldTimestampHeap?r->worldTimestampHeap:nullptr;
    r->worldTimestampValid[worldTimerIndex]=false;
    if(worldTimer){
        if(FAILED(slot.finish->Reset())||FAILED(r->finishList->Reset(slot.finish,nullptr))){throwJava(env,"World profiling reset failed");return -1;}
        r->finishList->EndQuery(worldTimer,D3D12_QUERY_TYPE_TIMESTAMP,worldQuery);
        if(FAILED(r->finishList->Close())){throwJava(env,"World profiling close failed");return -1;}
        ID3D12CommandList* begin[]={r->finishList};r->queue->ExecuteCommandLists(1,begin);
    }
    // The direct bridge samples GL's scene depth in place; the copied bridge imports it into depthTarget.
    if (r->directBridge) releaseBridgeInterop(r);
    else if (!importScene(r)) { throwJava(env, "World scene import failed"); return -1; }
    ID3D12Resource* output = nullptr;
    r->lastWorldWroteScene = false;
    bool recorded = recordWorldGraph(r, slot, static_cast<UINT64>(frameIndex), values, worldTimer, worldQuery,
            r->directBridge, forwardColor ? &output : nullptr);
    r->offeredScene = r->offeredDepth = nullptr; // one world frame only
    if(!recorded){throwJava(env,"World pass recording failed");return -1;}
    ID3D12CommandList* lists[]={r->extensionList};r->queue->ExecuteCommandLists(1,lists);
    // World passes only sample depth. interopDepth still contains the scene depth imported above.
    if(r->directBridge?!bridgeEnd(r,slot,false):!copyToInteropTexture(r, false)){throwJava(env,"World output transfer failed");return -1;}
    if(graphHasHistory(r))r->graph.parity^=1u; // this frame's buffers become next frame's history
    UINT64 value=static_cast<UINT64>(frameIndex)+1;
    if(FAILED(r->queue->Signal(r->fence,value))){throwJava(env,"World fence failed");return -1;}
    r->lastSignaledValue=value;slot.fenceValue=value;slot.timestampValid=false;
    r->graph.backendColor = output;
    r->graph.backendColorFence = value;
    r->sceneWrittenFence = r->lastWorldWroteScene ? value : 0;
    if(worldTimer){r->worldTimestampValid[worldTimerIndex]=true;r->worldTimestampFence[worldTimerIndex]=value;r->worldTimerNext=(worldTimerIndex+1)%kWorldTimers;}
    r->slotIndex=(r->slotIndex+1)%kFramesInFlight;guard.submitted=true;
    return 0;
}

extern "C" JNIEXPORT jint JNICALL Java_com_redondoguibi_direct_NativeDx12_renderWorldInterop(
        JNIEnv* env, jclass, jfloatArray uniforms, jlong frameIndex) {
    return renderWorld(env, uniforms, frameIndex, false);
}
extern "C" JNIEXPORT jint JNICALL Java_com_redondoguibi_direct_NativeDx12_renderWorldForBackend(
        JNIEnv* env, jclass, jfloatArray uniforms, jlong frameIndex) {
    return renderWorld(env, uniforms, frameIndex, true);
}

// {scene import ms, world graph ms} of the latest completed profiled world frame, or null.
extern "C" JNIEXPORT jdoubleArray JNICALL Java_com_redondoguibi_direct_NativeDx12_worldFrameMetrics(JNIEnv* env,jclass){
    auto* r=g_interopRenderer;
    if(!r||!r->worldTimestampReadback||r->timestampFrequency==0)return nullptr;
    const UINT64 completed=r->fence->GetCompletedValue();
    if(completed==kFenceError)return nullptr;
    int best=-1;
    for(UINT i=0;i<kWorldTimers;i++)
        if(r->worldTimestampValid[i]&&r->worldTimestampFence[i]<=completed&&(best<0||r->worldTimestampFence[i]>r->worldTimestampFence[best]))best=static_cast<int>(i);
    if(best<0)return nullptr;
    const UINT query=static_cast<UINT>(best)*3;
    const D3D12_RANGE range={query*sizeof(UINT64),(query+3)*sizeof(UINT64)};
    void* data=nullptr;
    if(FAILED(r->worldTimestampReadback->Map(0,&range,&data)))return nullptr;
    const auto* t=static_cast<const UINT64*>(data)+query;
    const double scale=1000.0/static_cast<double>(r->timestampFrequency);
    const double values[]={t[1]>=t[0]?(t[1]-t[0])*scale:-1.0,t[2]>=t[1]?(t[2]-t[1])*scale:-1.0};
    const D3D12_RANGE noWrite={0,0};r->worldTimestampReadback->Unmap(0,&noWrite);
    r->worldTimestampValid[best]=false;
    jdoubleArray result=env->NewDoubleArray(2);
    if(result)env->SetDoubleArrayRegion(result,0,2,values);
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_redondoguibi_direct_NativeDx12_isWorldFrameReady(JNIEnv* env,jclass){
    auto* r=g_interopRenderer;
    if(!r||r->uploadOpen)return JNI_FALSE;
    bool ready=false;
    if(!currentFrameSlotReady(r,env,&ready))return JNI_FALSE;
    return ready?JNI_TRUE:JNI_FALSE;
}

#include "phase0_frame.inl"

bool directTerrainOutput(DirectTerrainOutput* out) {
    InteropRenderer* r = g_interopRenderer;
    if (r == nullptr || r->colorTarget == nullptr || r->depthTarget == nullptr || r->fence == nullptr) return false;
    out->color = r->colorTarget;
    out->depth = r->depthTarget;
    out->fence = r->fence;
    out->queue = r->queue;
    out->depthBridge = r->directBridge ? r->depthBridge : nullptr;
    out->width = r->width;
    out->height = r->height;
    return true;
}

ID3D12Resource* directWorldColor(UINT64 readyValue) {
    auto* r = g_interopRenderer;
    return r && r->graph.backendColorFence == readyValue ? r->graph.backendColor : nullptr;
}

bool directTerrainHandOff(ID3D12Fence* fence, UINT64 value) {
    InteropRenderer* r = g_interopRenderer;
    if (r == nullptr) return false;
    releaseBridgeInterop(r);
    return SUCCEEDED(r->queue->Signal(fence, value));
}

void directTerrainBackendOnly(bool enabled) {
    g_backendOnly = enabled;
    if (!enabled) g_translucentSceneOffer = {};
}

void directOfferTerrainScene(ID3D12Resource* color, ID3D12Resource* depth, ID3D12Fence* fence, UINT64 value) {
    g_terrainSceneOffer = {color, depth, fence, value};
}

bool directTerrainWroteScene(UINT64 readyValue) {
    auto* r = g_interopRenderer;
    return r && readyValue != 0 && r->sceneTerrainFence == readyValue;
}

bool directCanRenderTranslucentIntoScene() {
    auto* r = g_interopRenderer;
    // At even heights, mirroring preserves the row pairs used by the atlas sampler's implicit gradients.
    return r && r->nativeOnly && g_backendOnly && r->height % 2 == 0
            && r->packFlippedTranslucent[r->packLeanTranslucent ? 1 : 0]
            && !translucentNeedsSceneSnapshot(r) && ensureTerrainSceneViews(r);
}

void directOfferTranslucentScene(ID3D12Resource* color, ID3D12Resource* depth, ID3D12Fence* fence, UINT64 value) {
    g_translucentSceneOffer = {color, depth, fence, value};
}

bool directTranslucentWroteScene(UINT64 readyValue) {
    auto* r = g_interopRenderer;
    return r && readyValue != 0 && r->sceneTranslucentFence == readyValue;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_redondoguibi_direct_NativeDx12_terrainSceneStatus(JNIEnv* env, jclass) {
    return env->NewStringUTF(g_terrainSceneStatus.c_str());
}

// Applies to the next initializeInteropCached: false creates the renderer without D3D11On12 (DX12 alone presents).
extern "C" JNIEXPORT void JNICALL Java_com_redondoguibi_direct_NativeDx12_setOpenGlBridge(JNIEnv*, jclass, jboolean enabled) {
    g_openGlBridgeRequested = enabled == JNI_TRUE;
}
extern "C" JNIEXPORT void JNICALL Java_com_redondoguibi_direct_NativeDx12_setExactWorldScene(JNIEnv*, jclass, jboolean exact) {
    g_exactWorldScene = exact == JNI_TRUE;
}
// True when the current renderer was created without D3D11On12.
extern "C" JNIEXPORT jboolean JNICALL Java_com_redondoguibi_direct_NativeDx12_interopNativeOnly(JNIEnv*, jclass) {
    return g_interopRenderer && g_interopRenderer->nativeOnly ? JNI_TRUE : JNI_FALSE;
}

void directOfferWorldScene(ID3D12Resource* color, D3D12_RESOURCE_STATES state) {
    auto* r = g_interopRenderer;
    if (!r) return;
    r->offeredScene = color;
    r->offeredSceneState = state;
}

bool directCanReadSceneDepth(bool intoScene) {
    auto* r = g_interopRenderer;
    return r && r->nativeOnly && g_backendOnly && r->directBridge && buildSceneDepthPasses(r, intoScene);
}

void directOfferSceneDepth(ID3D12Resource* depth) {
    if (g_interopRenderer) g_interopRenderer->offeredDepth = depth;
}

bool directWorldWroteScene(UINT64 readyValue) {
    auto* r = g_interopRenderer;
    return r && readyValue != 0 && r->sceneWrittenFence == readyValue;
}

// "direct", "direct (custom vertex)" or "copy (reason)" for the last world pass on DX12 alone; empty before the first try.
extern "C" JNIEXPORT jstring JNICALL Java_com_redondoguibi_direct_NativeDx12_worldSceneStatus(JNIEnv* env, jclass) {
    auto* r = g_interopRenderer;
    if (!r) return env->NewStringUTF("");
    std::string status = r->flippedStatus;
    if (!r->sceneDepthStatus.empty()) status += (status.empty() ? "scene depth " : "; scene depth ") + r->sceneDepthStatus;
    return env->NewStringUTF(status.c_str());
}

// World output for OpenGL (hybrid): acquired by D3D11On12 for WGL registration; 0 when unavailable.
extern "C" JNIEXPORT jlong JNICALL Java_com_redondoguibi_direct_NativeDx12_acquireWorldOutputTarget(JNIEnv* env, jclass) {
    auto* r = g_interopRenderer;
    if (!r) { throwJava(env, "Interop not initialized"); return 0; }
    if (!r->d3d11On12 || !r->wrappedWorldOutput || !r->directBridge) return 0;
    if (!r->worldOutputAcquired) {
        r->d3d11On12->AcquireWrappedResources(&r->wrappedWorldOutput, 1);
        r->d3d11Context->Flush();
        r->worldOutputAcquired = true;
    }
    return reinterpret_cast<jlong>(r->wrappedWorldOutput);
}
extern "C" JNIEXPORT void JNICALL Java_com_redondoguibi_direct_NativeDx12_setWorldOutputShared(JNIEnv*, jclass, jboolean shared) {
    if (g_interopRenderer) g_interopRenderer->worldOutputShared = shared == JNI_TRUE && g_interopRenderer->worldOutput != nullptr;
}
extern "C" JNIEXPORT jboolean JNICALL Java_com_redondoguibi_direct_NativeDx12_worldOutputUsed(JNIEnv*, jclass) {
    return g_interopRenderer && g_interopRenderer->worldOutputUsed ? JNI_TRUE : JNI_FALSE;
}

// Test support: copies the renderer's color (RGBA8, top-down rows) and depth (R32F) into tightly packed buffers after
// the last submitted frame. Works without OpenGL, so it also checks the renderer created without D3D11On12.
extern "C" JNIEXPORT jboolean JNICALL Java_com_redondoguibi_direct_NativeDx12_readInteropTargets(JNIEnv* env, jclass,
        jobject colorOut, jobject depthOut) {
    auto* r = g_interopRenderer;
    if (!r || !r->colorTarget || !r->depthTarget) { throwJava(env, "Interop not initialized"); return JNI_FALSE; }
    const UINT64 needed = static_cast<UINT64>(r->width) * r->height * 4;
    auto* color = static_cast<uint8_t*>(colorOut ? env->GetDirectBufferAddress(colorOut) : nullptr);
    auto* depth = static_cast<uint8_t*>(depthOut ? env->GetDirectBufferAddress(depthOut) : nullptr);
    if (!color || !depth || env->GetDirectBufferCapacity(colorOut) < static_cast<jlong>(needed)
            || env->GetDirectBufferCapacity(depthOut) < static_cast<jlong>(needed)) {
        throwJava(env, "readInteropTargets needs two direct buffers of width*height*4 bytes");
        return JNI_FALSE;
    }
    if (!waitFence(r, r->fence, r->lastSignaledValue)) return JNI_FALSE;
    const UINT pitch = static_cast<UINT>(alignUp(static_cast<UINT64>(r->width) * 4, D3D12_TEXTURE_DATA_PITCH_ALIGNMENT));
    const UINT64 plane = static_cast<UINT64>(pitch) * r->height;
    ID3D12Resource* readback = nullptr;
    ID3D12CommandAllocator* allocator = nullptr;
    ID3D12GraphicsCommandList* list = nullptr;
    ID3D12Fence* done = nullptr;
    bool ok = createBuffer(r, D3D12_HEAP_TYPE_READBACK, plane * 2, D3D12_RESOURCE_STATE_COPY_DEST, &readback)
            && SUCCEEDED(r->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&allocator)))
            && SUCCEEDED(r->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, allocator, nullptr, IID_PPV_ARGS(&list)))
            && SUCCEEDED(r->device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&done)));
    if (ok) {
        D3D12_RESOURCE_BARRIER toCopy[] = {
            transition(r->colorTarget, D3D12_RESOURCE_STATE_RENDER_TARGET, D3D12_RESOURCE_STATE_COPY_SOURCE),
            transition(r->depthTarget, D3D12_RESOURCE_STATE_DEPTH_WRITE, D3D12_RESOURCE_STATE_COPY_SOURCE)};
        list->ResourceBarrier(2, toCopy);
        D3D12_TEXTURE_COPY_LOCATION dst = {}, src = {};
        dst.pResource = readback;
        dst.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
        dst.PlacedFootprint.Footprint = {kColorFormat, r->width, r->height, 1, pitch};
        src.pResource = r->colorTarget;
        src.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
        list->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);
        dst.PlacedFootprint.Offset = plane;
        dst.PlacedFootprint.Footprint.Format = DXGI_FORMAT_R32_TYPELESS;
        src.pResource = r->depthTarget;
        list->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);
        for (auto& barrier : toCopy) std::swap(barrier.Transition.StateBefore, barrier.Transition.StateAfter);
        list->ResourceBarrier(2, toCopy);
        ok = SUCCEEDED(list->Close());
    }
    if (ok) {
        ID3D12CommandList* lists[] = {list};
        r->queue->ExecuteCommandLists(1, lists);
        ok = SUCCEEDED(r->queue->Signal(done, 1)) && waitFence(r, done, 1);
    }
    void* mapped = nullptr;
    const D3D12_RANGE range = {0, static_cast<SIZE_T>(plane * 2)};
    if (ok && SUCCEEDED(readback->Map(0, &range, &mapped))) {
        for (UINT y = 0; y < r->height; ++y) {
            std::memcpy(color + static_cast<size_t>(y) * r->width * 4, static_cast<uint8_t*>(mapped) + static_cast<size_t>(y) * pitch, r->width * 4);
            std::memcpy(depth + static_cast<size_t>(y) * r->width * 4, static_cast<uint8_t*>(mapped) + plane + static_cast<size_t>(y) * pitch, r->width * 4);
        }
        const D3D12_RANGE none = {0, 0};
        readback->Unmap(0, &none);
    } else {
        ok = false;
    }
    release(done);
    release(list);
    release(allocator);
    release(readback);
    return ok ? JNI_TRUE : JNI_FALSE;
}
