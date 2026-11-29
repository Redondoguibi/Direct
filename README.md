# Direct 1.9.1

Direct is a Windows x86-64 native Direct3D 12 terrain renderer and render-pass extension platform for Minecraft Java 1.21.1 / NeoForge 21.1. It is not a shader-pack loader and does not provide Iris compatibility. HLSL shaders and shader-pack UX belong in separate mods that depend on Direct's public Java API.

## DX12 alone hands the window to OpenGL while nothing uses DX12

DX12 alone became the default after being measured only with shader packs. Without a pack it was much slower than the hybrid mode: every Minecraft draw was mirrored through JNI and recorded again in D3D12, and the CPU limited the frame. Now, in DX12 alone, OpenGL draws and presents the frame with Direct's OpenGL terrain until a shader pack, extension pass or DX12 effect is in use. DX12 takes over from the frame after the first request and keeps presenting for the rest of the session. The switch is one way: in a visible-window test on the UHD 630, once a DXGI swap chain had presented on the window, OpenGL's frames no longer reached it, even after the swap chain was released. The backend keeps mirroring textures, framebuffers and meshes while OpenGL presents, so the switch restarts nothing, and the terrain renderer stays without D3D11On12. `-Ddirect.dx12.glWhenIdle=false` makes DX12 present from the start.

The visible-section ownership of the DX12 terrain also no longer costs up to three `RenderSection.getBuffer` map lookups per section and a set lookup per section and layer in vanilla's traversal. Each section carries a frame stamp and a layer mask instead. With DX12 forced to present without a pack, the CPU time per frame went from 4.97–4.99 to 4.38–4.52 ms in two alternating rounds. FPS stayed within run-to-run variation (163–171 before, 165–173 after), because the GPU then limits more of the frame on the UHD 630.

Benchmark harness, UHD 630, 1080p, distance 12, DX12 alone from the config file; previous build against this one, alternating runs in one session (windows 2 and 3):

| Case | Before | After |
| --- | ---: | ---: |
| No shader pack | 154 / 149, 167 / 172 FPS | 224 / 236, 255 / 252 FPS |
| Raydiance + Lus | 88 / 86 FPS (clean round) | 85 / 85 FPS |

Without a pack, FPS is about 50% higher and p95 drops from about 10.5 to 6.5 ms, the same range as the hybrid mode. With Lus nothing changes: DX12 takes over when the world loads.

See [design, switching rules and measurements](docs/opengl-quando-dx12-ocioso.md).

## DX12 alone by default, terrain drawn straight into the scene

DX12 alone (the whole frame drawn and presented by DX12) is now the default backend, and DX12 terrain is on for new configurations. `dx12.only=false` in `config/direct-backend.properties`, or the panel, selects the hybrid mode. In DX12 alone, the opaque and cutout terrain is drawn straight into the backend's scene with mirrored rows, which removes the full-screen terrain composite. The last world pass also draws into the scene at odd window heights. In the benchmark harness (Lus, UHD 630, 1920×1061) one run each gave 89.9 FPS against 68.1 for the previous paths, and the captured image matched in 99.2–99.7% of pixels; the differences were in animated water. `-Ddirect.dx12.terrainIntoScene=false` and `-Ddirect.dx12.exactWorldScene=true` restore the old paths. See [design, conditions and measurements](docs/terreno-direto-na-cena.md).

## DX12 alone without D3D11On12

In the DX12-only backend (**Backend: DX12 only**), the terrain renderer is now created without D3D11On12 or any OpenGL sharing. The DX12 backend already read its images directly. The process no longer loads `d3d11.dll` (delay-loaded, hybrid mode only), and the OpenGL driver no longer needs `WGL_NV_DX_interop2` for this mode. If DXGI presentation fails, the renderer restarts in the hybrid mode with D3D11On12, as before. The hybrid mode is unchanged. In the benchmark harness (Lus, UHD 630, 1080p) FPS is unchanged: about 73–77 with or without the bridge. See [design, fallback test and measurements](docs/so-dx12-sem-d3d11on12.md).

## Without shaders: OpenGL terrain and DX12 idle

Without a shader pack, the DX12 terrain only cost time (an OpenGL composite and a wait at each hand-off): Direct ran at 45–67 FPS against Sodium's 315 in the benchmark harness. Two changes fix that:

- **DX12 idles without a consumer.** With DX12 enabled, the terrain is only drawn in DX12 when a pack, an extension pass or a terrain effect uses it. Otherwise OpenGL draws the world, and meshes stay prepared, so a pack turned on later is drawn in DX12 from its first frame. **Advanced > DX12 terrain without shaders** keeps the old behaviour.
- **Direct's OpenGL terrain** (`direct.gl_terrain` in `config/direct-optimizations.properties`, skipped when Sodium or Embeddium is installed). Whenever DX12 terrain is not in use, solid and cutout blocks are drawn in a way modelled on Sodium's chunk renderer:
  - 20-byte vertices in one buffer;
  - quads grouped by facing, so back-facing groups are never submitted;
  - one multi-draw per layer;
  - the exact vanilla shaders.

  The image matches vanilla pixel for pixel in a GL test. The path turns itself off when a resource pack replaces the terrain shaders.

Harness results: UHD 630, 1080p, distance 12, alternating runs, no VSync.

| Configuration | FPS | p95 | p99 |
| --- | ---: | ---: | ---: |
| Direct, OpenGL terrain | 325 | 5.1 ms | 6.2 ms |
| Direct, DX12 enabled, no pack | 320 | 5.1 ms | 6.1 ms |
| Sodium alone | 327 | 6.1 ms | 8.5 ms |
| Direct before, vanilla terrain | 282 | 5.3 ms | 5.9 ms |

Average FPS is a tie with Sodium (−0.6% to +1.3% across rounds), with clearly lower frame-time spikes. One scene and one machine; see [diagnosis, decisions, Intel driver issue and validation](docs/terreno-gl.md).

## Rendering changes in 1.9.1

When a world shader follows DX12 translucency, Direct can keep the shared color and depth textures locked through the next scene capture. In mixed terrain layers, Minecraft skips the buffer bind and chunk-offset upload for geometry already composited by DX12. When the terrain arena fills, failed uploads count toward the frame budget, and Direct checks whether a rejected mesh can fit before asking Minecraft to rebuild it. In the development client with a fixed Solaris scene (1920×1080, hidden window, no VSync), 1.9.1 ran at 18.4–19.4 FPS against 16.8–17.6 for 1.9.0 before and after it, and world capture dropped from about 5.4 to 3.1 ms. With a full 64 MiB arena at distance 24 (one old/new pair), it went from 20.7 to 23.9 FPS and arena rejections stopped growing. These are not certified in-game FPS gains. See [measurements, rejected alternative and validation](docs/desempenho-1.9.1.md).

## Shaderpack performance and world graph in 1.9.0

With a world pack (Raydiance + Lus, Desempenho preset) about 30 of the ~35 ms of each frame were the render thread waiting on DX12/OpenGL hand-offs. On the tested Intel UHD 630, each WGL lock of an image owned by D3D11On12 is a synchronous transfer of about 2 ms, even with an idle GPU. Direct 1.9.0 removes work around those hand-offs without changing the image:

- the terrain composite keeps its lock until the world capture (one lock less per frame);
- a native R32F **depth bridge** replaces the D3D11 depth copies, and the world stage samples OpenGL's depth directly (**Advanced > Native sharing**: Color and depth / Color / Off);
- pack terrain programs get a lean variant without Direct's built-in effects, selected only while those effects are all inactive;
- `Direct world post` log lines now include GPU time, held locks and the depth bridge state.

In an isolated whole-frame benchmark (1920×1080, the real Lus sources, pixels verified against 1.8.2), a frame with the Lus world pass went from 49.7 to 41.0 ms and a frame without it from 26.2 to 23.7 ms. That is not an in-game FPS measurement. API 1.7 adds a **world graph**: up to 16 world passes, eight pack buffers with their own format and scale, up to four render targets per pass, previous-frame history, compute passes, a terrain-only depth input and optional replacement of the vanilla sky and clouds. See [measurements, rejected alternatives and validation](docs/desempenho-1.9.0.md) and [the world graph contract](docs/grafo-de-mundo-1.9.md).

## Animated atlas from the CPU

Animated block sprites no longer need a recurring OpenGL readback. Each changed atlas region is read from OpenGL once, as its baseline. After that, every new animation frame is copied into the DX12 atlas from the same CPU `NativeImage` bytes Minecraft hands to `glTexSubImage2D`, and the target atlas is recognised without a GL binding query. Pixels are byte-identical to the OpenGL readback in a GL test that includes uninitialised gaps and overlapping mip patches. Unusable sources fall back to the readback. **Textures > CPU atlas animation** (`cpuAtlasAnimation`, on by default, off in the Compatibility preset) switches it, and `atlasGlReads` in the `Direct costs` log counts the remaining readbacks. See [design, fallback and validation](docs/atlas-animado-cpu.md); in-game behavior still needs confirmation.

## DX12 wait in 1.7.6

The render thread waited about 13 ms per frame for DX12 terrain that occupies the GPU for about 3 ms. The rest was OpenGL work queued ahead of it, because the driver held the previous frame's recorded commands until the buffer swap. While DX12 terrain is active, Direct now flushes OpenGL at the end of each world render stage (**Advanced > Flush OpenGL per stage**). The image is unchanged. In a synthetic benchmark, the wait dropped to the DX12 GPU time alone (26.3 → 16.2 ms, frame 45.2 → 35.6 ms). See [evidence, measurements and limits](docs/espera-dx12-1.7.6.md); no in-game FPS gain is certified yet.

## Activation in 1.7.4

Enabling DX12 terrain no longer rebuilds the whole world at once. Sections compiled before activation keep their vanilla draw and are adopted a few per frame (**Advanced > Adoptions per frame**). The block atlas is read back behind a fence and BC7-encoded off the render thread. Terrain shaders compile in parallel and are cached with the D3D12 pipeline library under `.minecraft/cache/direct/`, so later activations skip compilation. Activation timings are logged to `latest.log`. See [details and validation](docs/ativacao-1.7.4.md); in-game behavior still needs confirmation.

Opaque and cutout quads are also grouped by exact facing in the native backend, and groups that face entirely away from the camera are not submitted (the block-face culling technique of Sodium, reimplemented in C++). The image is unchanged and draw counts stay the same; animated wind/wave layers are never culled. In a synthetic 1080p terrain benchmark, 17–19% fewer opaque indices were submitted, with GPU-time differences within run-to-run variation. **Advanced > Face culling** toggles it. See [technique, measurements and limits](docs/culling-faces-1.7.4.md); no FPS gain is certified.

Direct 1.7.4 also ships general game optimizations modelled on Lithium, ModernFix and FerriteCore (1.21.1): uncached biome temperatures, identity maps for entity-section lookups and tracker sets, lower background-thread priority, shared block-state arrays and empty neighbour tables, and multipart model deduplication. They are independent of the terrain renderer, switched in `config/direct-optimizations.properties`, and each one is skipped when its source mod (or a port) is installed. Captured chunk meshes are now converted to Direct's vertex format in C++ (byte-identical to the Java converter, about 1.5–1.7× faster in a synthetic benchmark). See [details, exclusions and validation](docs/otimizacoes-jogo-1.7.4.md); mixin application in the full modpack still needs in-game confirmation.

Six client-side CPU optimizations follow a source-level study of the main 1.21.1 NeoForge performance mods ([research](docs/pesquisa-mods-otimizacao-1.21.1-neoforge.md)), in the same switchable system:
- entity culling against the visible chunk sections (Sodium);
- a solid-neighbour shortcut in block face culling during meshing (Sodium);
- flat inventory items without their invisible edge quads (ModernFix, exact variant);
- cached bone and part lookups for animated mob models (Embeddium);
- animated block textures that upload only while seen on screen (Sodium, with wider detection);
- an exact angle mask in the chunk visibility search (Sodium, conservative variant).

Each is also skipped when a known incompatible mod is installed. See [implementation and measurements](docs/otimizacoes-cpu-render.md).

## Terrain CPU work in 1.7.3

Unchanged terrain views reuse their native visibility selection before section lookups and transforms. Mesh and selection changes invalidate that snapshot explicitly. Java collects ownership for visible sections under one mesh-store lock and reuses selection buffers. Resolution, render distance, shaders and GPU synchronization remain unchanged. See [implementation notes](docs/terrain-1.7.3.md); these CPU changes do not establish an in-game FPS gain.

## Native shaderpack world stage

API 1.5 adds completed-world HLSL processing through renderWorld, used by Raydiance 1.6.0 and the Lus native port. Pack effects run in DX12 with exclusive priority over standalone OpenGL controls. See [contract and limitations](docs/shaderpacks-dx12-1.7.md). This adds a scene transfer and has not been validated in game.

## Rendering changes in 1.6.1

Time-budgeted section uploads, primitive ownership maps, cached shadow selection, reusable opaque ordering and batched terrain/HLSL submission reduce repeated work. Raydiance 1.5.3 adds uniform change tracking, neutral-pass bypass and eligible final-pass output without a blit. See [implementation and validation limits](docs/otimizacoes-1.6.1.md). These changes have not been benchmarked.

## Start playing

Open **Mods > Direct > Config**, press **F7** in a world, or use **`/direct menu`**. Choose **Renderer: Direct DX12**, then **Save and apply**. The dashboard is translated into English and Brazilian Portuguese. The key binding can be changed in Minecraft Controls. Existing configuration keys and values are preserved; fresh installations start with DX12 terrain and the DX12-only backend.

The dashboard provides Balanced, Lower memory and Compatibility profiles, resource budgets, advanced controls, a scrollable guide and copyable diagnostics. Edits stay in a local draft until saved; Cancel/Escape discards them. Renderer changes restart Direct at a client tick boundary, including settings previously requiring a resource reload. HUD/profiling changes do not rebuild the backend. The optional Raydiance button opens its own settings, which save separately.

Runtime failures retry after 5 and 10 seconds, then suspend Direct after the third failure. Successful submissions alone do not reset this limit: 120 imported frames are required. **Restart renderer** or **`/direct retry`** starts a new attempt with saved settings. Diagnostics retains the last failure, adapter, API version, extension errors and current configuration. `/direct` and `/direct status` report the backend state. The HUD reports DX12 only after composition and respects F1/F3.

Known alternate terrain renderers (Sodium, Embeddium, Iris, Oculus and OptiFine, when exposed as loader mod IDs) disable Direct's mixins and activation. Unsupported platforms and missing native libraries receive an explicit diagnostic. These guards do not establish general modpack compatibility.

**Validation status:** this update was compiled and packaged without running tests, as requested. It is an implementation of the player-facing experience, not a claim of validated release stability or increased FPS. See [1.6.0 delivery notes](docs/experiencia-1.6.0.md) for scope and deferred validation.

The renderer is opt-in and remains experimental: no validated in-game FPS improvement is available for this version. With `enableDx12Preview=true` and `replaceVanillaTerrain=true`, Direct prepares terrain after vanilla section uploads, then imports its color and depth before the solid layer. Only buffers belonging to the successfully composed native subset are skipped; pending sections retain their vanilla draw without switching the whole terrain backend. Entities and later OpenGL passes use the imported depth. Optional native translucency runs after entities, importing the current scene first. Setting `replaceVanillaTerrain=false` selects the diagnostic overlay, which renders the terrain twice and is not the optimization mode. Renderer failures retain vanilla rendering.

## Build and verification

Use JDK 21, CMake 3.24+, Visual Studio 2022 C++ tools, and the Windows SDK.

```powershell
.\gradlew.bat build test javadoc nativeSmokeTest
```

On a machine with an OpenGL driver, also run `.\gradlew.bat graphicsTest`. This creates a hidden GL window and checks every RGBA texel rendered by the actual compositor shaders, including scale and vertical orientation. It is separate from the headless unit tests.

`build` compiles the Java mod and native DLL on Windows. The native smoke test creates a D3D12 WARP device, direct queue/list, and fence. `compileJava`, `test`, and `javadoc` can also run on Linux without building the Windows renderer. The Linux CI job runs only those Java checks and does not publish a JAR. The Windows CI job creates the distributable JAR and verifies that it contains `META-INF/native/windows-x86_64/direct_renderer.dll`; a JAR built manually on Linux does not include the Windows backend and must not be used as the DX12 release artifact.

The native DLL links Windows SDK libraries (`d3d12`, `dxgi`, `d3dcompiler`, and `d3d11`, delay-loaded). In the hybrid mode, D3D11On12 exposes the native color target to WGL when compatible, retaining a copied-color fallback; depth still uses a copied bridge. Terrain geometry and extension passes are recorded and rendered by native D3D12.

## Renderer and capabilities

Direct 1.5.3 reuses bounded capture workspaces, removes obsolete uploads before budget checks and consolidates the pending queue. See [research sources, implementation and allocation measurements](docs/referencias-otimizacao-1.5.3.md).

Direct 1.5.2 bypasses inactive chunk-capture work, speeds up sequential index generation and caches native translucent quad order for an unchanged camera position. See [scope, CPU measurement and validation](docs/chunks-1.5.2.md).

Direct 1.5.1 reduces terrain overdraw, compacts eligible GPU indices and removes duplicated section selection. See [measured results and validation limits](docs/terrain-1.5.1.md).

Direct 1.5.0 / API 1.4.0 adds optional material highlights, rain wetness, emissive surfaces and depth-based water absorption in the native terrain passes. [Controls, cost measurements and limits](docs/materiais-1.5.0.md). Existing API calls remain supported.

Direct 1.4.2 removes the intermediate color copy on compatible WGL drivers, retaining explicit synchronization and the copied bridge as fallback. It saves one RGBA8 image allocation and export copy, plus the color import copy when native translucency runs. See [measurements, fallback coverage and remaining game validation](docs/interop-cor-1.4.2.md). No in-game FPS gain is certified.

Direct 1.2.4 uses a single terrain color target and copies the actual D32 depth buffer through 11On12, eliminating the former shader-written depth export target. Invalidated frames are rejected before the CPU waits for their completion. See [measured workload and validation limits](docs/dx12-terrain-performance.md).

- Terrain section meshes are captured from vanilla compilation and uploaded into D3D12 vertex/index buffers. Each V2 vertex occupies 20 bytes: the prior 16-byte position/light/color/UV layout plus SNORM8 normal xyz and material/animation flags. Source indices are expanded to 32-bit. Native pipelines cover solid, both cutout layers, optional sorted translucency and sun shadows.
- Opaque and cutout command lists use two native D3D12 PSOs, a shared root signature, an atlas SRV descriptor heap, and a 64-slot shader-indexed descriptor table (63 atlas versions plus the lightmap). A D3D12 pipeline library caches PSOs in memory for the active renderer lifetime.
- Opaque and cutout command lists can be recorded concurrently; the renderer falls back to one recording thread if worker creation fails. Both lists bind the color/depth targets explicitly with `OMSetRenderTargets` instead of `BeginRenderPass`: a D3D12 render pass may not span command lists, and the runtime removes a command list that violates this.
- Terrain capture retains vanilla vertex colors/AO and both light coordinates inside the original 16-byte prefix. The native vertex shader samples the CPU-captured vanilla lightmap. The pixel shader applies vanilla fog distance/shape, smoothstep fog, color modulation and the layer-specific alpha cutoff. Counter-clockwise front faces and back-face culling are verified by the WGL integration test.
- Replacement uses the actual vanilla visible-section selection, including occlusion, with no additional spherical-distance rejection that could create holes. Missing, pending or incompatible visible meshes retain vanilla rendering. The selection and capture readiness are rechecked after compilation before composition.
- The full block atlas is uploaded on load/reload. Actual sprite uploads mark changed rectangles; each rectangle and its mipmaps are read from OpenGL once, then later animation frames are copied from the sprites' CPU images (`cpuAtlasAnimation`). BC7 encoding of private pixel snapshots runs on a daemon worker, with block-aligned patches, reused buffers, reload generation checks and upload-ring backpressure. BC7 remains optional and lossy. The lightmap is captured from its CPU image only when vanilla updates it, avoiding a per-frame GL readback.
- Native D3D12 renders one color target and the actual depth buffer, without a shader-written depth export. D3D11On12 shares the acquired color target with WGL when registration exposes valid storage; otherwise it copies color. Depth is always copied. Acquire/release and Flush preserve queue order. Replacement waits for the current output fence at composition, then writes `gl_FragDepth`; it does not use a previous camera frame during movement. GPU semaphores or a real GLsync protect subsequent reuse. A watchdog rejects stalled/device-removed work; the optional translucent stage additionally completes the current GL scene capture before native import; this synchronization cost is measured separately.
- On initialization, the public API reports the adapter name, hardware/software adapter status, descriptor tier, pipeline-library availability, semaphore status, and WGL support. `renderPasses` is reported as `false` because Direct binds targets explicitly. The in-game status overlay shows whether Direct, CPU fallback, or vanilla rendering is active.

Direct 1.4.0 / API 1.3.0 supports native near sun shadows, foliage wind, translucent blending, water waves/refraction and bounded screen-space reflections. Raydiance requests these independently through `DirectTerrainEffects`; Direct owns their shaders and memory. Translucency retains vanilla on Fabulous/custom targets or when its index budget is exceeded. Without water/reflection requests, the second interop round trip is skipped unless `dx12Translucency=true`. Entities, GUI, sky and features not migrated remain OpenGL. Direct does not load Iris packs.

Replacement requires full terrain distance, compatible meshes and a successful current-frame import. Resource/device errors retain vanilla. The Intel UHD 630 driver tested here rejects direct D3D12 texture and fence imports despite advertising their GL extensions, so D3D11On12 remains the validated bridge. See [native contract and test limits](docs/native-shader-contract.md).

See [renderer validation](docs/renderer-validation.md) for test coverage and the remaining visual/performance limitations.

## Configuration

Open the Direct dashboard using F7, `/direct menu`, or the mod configuration button. **Resources** and **Advanced** expose the technical controls with explanations. The underlying client options remain compatible:

- `enableDx12Preview` — enable Direct's D3D12 renderer (off by default; experimental).
- `preferDirectColorInterop` — share native color when validated, falling back to copied color if incompatible (on by default; applied on backend initialization/resize).
- `replaceVanillaTerrain` — true selects experimental color/depth replacement; false selects the diagnostic overlay.
- `profileRenderer` — log FPS, bounded frame-time percentiles, CPU/GPU costs, atlas traffic and draw counts.
- `compressBlockAtlas` — compress the D3D12 block atlas with BC7 (on by default).
- `animatedAtlasRefreshMillis` — minimum interval between animated-atlas refreshes (250 ms by default).
- `cpuAtlasAnimation` — copy animated sprite frames from their CPU images instead of re-reading them from OpenGL (on by default).
- `showRendererStatus` — show Direct's backend status in the HUD.
- `dx12Translucency` — request native translucent blocks without water/reflection effects (off by default).
- `uploadRingBufferMiB` — bounded staging/sorted-index budget; increasing it consumes memory.

## Extension API

The public API is in `com.redondoguibi.direct.api`. Its semantic version (`DirectRenderService.API_VERSION`) is independent of the mod version. Compatible changes preserve behavior within the same API major version. The service provides:

- `DirectRenderService` for registration/removal and capability queries;
- `DirectRenderPass` for ordered HLSL full-screen passes and per-frame uniforms;
- `DirectFrameContext` and frame-scoped opaque texture handles;
- `DirectRenderPassRegistrationEvent` and read-only `DirectFrameRenderEvent` notifications.

An extension never receives `ID3D12Device`, queue, command list, or native pointers. Direct owns GPU objects, pass targets, resource barriers, synchronization, resize, and teardown. Passes run by ascending `order()`, then lexicographic pass id. They sample the preceding color output and write a distinct full-screen target. See the [dependent-mod developer guide](docs/dependent-mod-guide.md) for the HLSL contract, state and frame-lifetime rules, and a consumer example.

## CI and signed releases

GitHub Actions runs Java compile/tests/Javadoc on Linux and the full Windows build plus the WARP native smoke test on Windows. The Windows job uploads the mod and documentation artifacts. Tag pushes matching `v*` create a GitHub Release only after signing the versioned mod JAR.

Configure these repository Actions secrets for signed releases:

- `JAR_SIGNING_KEYSTORE_BASE64` — base64-encoded PKCS#12 signing keystore;
- `JAR_SIGNING_STORE_PASSWORD` — keystore password;
- `JAR_SIGNING_KEY_PASSWORD` — private-key password;
- `JAR_SIGNING_ALIAS` — signing key alias.

Signing credentials are never stored in the repository. A release job fails explicitly if required signing secrets are absent or JAR verification fails.


API 1.2 depth at HLSL t1 remains compatible. API 1.3 adds geometry effect requests, owner arbitration and feature queries. Native geometry channels are internal; post passes do not receive a material G-buffer.

Direct 1.4.1 tracks actual vanilla upload/commit ownership per section and prevents background compilation from invalidating the whole frame. See [chunk stability correction](docs/correcao-chunks-1.4.1.md) for tested scenarios and remaining client validation.
