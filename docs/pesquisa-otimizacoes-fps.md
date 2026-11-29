# Direct — Pesquisa técnica de otimizações de FPS

**Data:** 24/11/2026 | **Alvo:** Direct 1.9.6, Minecraft 1.21.1, NeoForge 21.1.265 | **HEAD observado:** d9b7e70 (a auditoria também contemplou alterações locais).
**Escopo:** consolidação da pesquisa aprofundada concluída nesta conversa e da auditoria anterior via Corant. Não é uma lista de ganhos garantidos, nem uma implementação. Nenhum benchmark novo foi executado nesta etapa. As referências ao final de cada seção são URLs de fontes consultadas pela pesquisa; referências a branches móveis de outros mods são inspiração arquitetural, não prova de que a mesma implementação existe na versão 1.21.1. Conferir a tag exata e a licença antes de portar código.

## 1. Estado de partida: não duplicar trabalho

O Direct já possui três caminhos: terreno OpenGL otimizado; terreno DX12 híbrido com interop GL/D3D11On12; apresentação e desenho DX12 total, mantendo ainda um contexto GL e operações vanilla de textura. A base combina Java, JNI, C++ e HLSL. Já existem compactação de vértices (20 bytes no terreno observado), multi-draw GL, ExecuteIndirect, cache PSO, arenas, culling de faces, entidades e seções, culling de sombras, cache de ordenação translúcida, orçamento de uploads, espelho de atlas e atualização regional, animação de texturas visíveis, caches de bioma e deduplicação de modelos. Não recriar essas soluções sob novos nomes.

OptimizationSettings/OptimizationMixinPlugin oferecem 17 otimizações configuráveis: BIOME_TEMPERATURE, ENTITY_CLASS_MAP, ENTITY_TRACKER, THREAD_PRIORITIES, BLOCKSTATE_CACHE_ARRAYS, EMPTY_NEIGHBOUR_TABLES, MULTIPART_DEDUPLICATION, ENTITY_SECTION_CULLING, SOLID_NEIGHBOUR_FACES, FLAT_GUI_ITEMS, MODEL_PART_LOOKUPS, ANIMATE_VISIBLE_TEXTURES, GRAPH_ANGLE_CULLING, AMBIENT_PARTICLE_BIOMES, SKY_FOG_BIOMES, BIOME_TINT_SAMPLES e GL_TERRAIN. Preservar a detecção de provedores concorrentes. Os caminhos GL e DX12 precisam de perfis independentes.

### Evidências locais já registradas

Consultar docs/fase4-dx12-total.md, docs/arquitetura-dx12-total.md, docs/terreno-gl.md e README.md; confirmar valores na revisão atual antes de publicar números.

| Cenário registrado | Resultado | Interpretação |
|---|---|---|
| UHD 630, 1080p, 12 chunks, Lus | híbrido 35–41 FPS, p95 25–30 ms; DX12 total 79 FPS, p95 16 ms | Fronteiras entre APIs são forte candidata; não isola uma única causa. |
| Solaris, mesma plataforma | híbrido 24,8 FPS / p95 42 ms; total 42 FPS / p95 25 ms | Carga GPU relevante; contabilidade por pass incompleta. |
| Solaris, JFR | ~34% das amostras da render thread em isWorldFrameReady/isCurrentFrameSlotReady | Espera pode refletir GPU saturada, não necessariamente sincronização evitável. |
| Culling de shadow casters | 127 → 74 draws; ganho de FPS não material | Draw count não é proxy suficiente para custo da GPU. |
| Create 6.0.10/Flywheel 1.0.6 instalado | 79–81 FPS / p95 15–16 ms em sessão limpa DX12 total | Mundo sem máquinas: não comprova desempenho em fábrica; Flywheel off. |
| Animação de texturas Create | registros indicam 194 MB/min → 3 MB/min de cópia de atlas; CPU frame 18,2 → 8,5 ms | Confundido por carga do servidor integrado em parte das rodadas; não atribuir todo o ganho a uma alteração. |
| GL otimizado | Direct 325 FPS / p95 5,1 ms; Sodium 327 FPS / p95 6,1 ms | Empate em média nessa cena, não em todo Minecraft. |
| AEM, 147 mods | harness ~0,24 FPS com/sem Direct | Teste inconclusivo; repetir no launcher real. |
| Testes armazenados | 93 unitários (1 ignorado), 58 gráficos, zero falhas/erros | 150 aprovados; não foram reexecutados. |

Sodium+Iris+Mellow (~70 FPS) não serve como comparação direta com Lus/Solaris. A instrumentação de pack passes no modo total aparece 0,00 ms; não interpretar como custo zero. A redução adicional de shadow draws tem prioridade baixa até saber o custo de shading, banda e dependências. Em iGPU, CPU e GPU disputam memória e orçamento térmico; isolar MSPT/GC de custo gráfico.

### Âncoras de código da auditoria

- Dx12GlInterop.java, especialmente finishSceneForBackend (aprox. 431–436), backendWorld/backendTranslucent e shouldSkipVanillaBuffer/Section (627–634): drenagem GL, export/import de cena, sinais de consumo e proteção de substituição.
- backend/Dx12Shadow.java: draw (566–610), fail (106–111), endFrame (746–790), presenting; mixin/VertexBufferShadowMixin.java: cancelamento GL mesmo após draw nativo não realizado. backend/Dx12Mode.java: seleção inicial, incompatibilidades e reinício.
- optimization/GlTerrain.java: ativação condicionada ao shader vanilla (84–150), upload com glBufferSubData (253–267), crescimento da arena por cópia total (278–297). TerrainMeshStore.java e AtlasRegionUpdates.java: revisar integração, não duplicar recursos.
- src/main/cpp/dx12_backend.cpp: ring de memória, reutilização por fence, swapchain/present. src/main/cpp/dx12_gl_interop.cpp: D3D11On12, fila própria, ExecuteIndirect, fallback de assinatura e culling de sombras. Ambos são grandes unidades de tradução; refatorar incrementalmente com interfaces de ownership, não reescrever de uma vez.
- FlywheelShaderPackMixin força ShadersModHelper.isShaderPackInUse para DX12 total; backend off substitui instancing por renderer padrão. compat/DirectMixinPlugin e optimization/OptimizationMixinPlugin governam grupos distintos de mixins. DirectRenderApi.java é ponto de integração com Raydiance.
- Linhas são aproximadas e válidas para a auditoria anterior, não contratos permanentes.

## 2. Priorização de implementação

P0 = correção/medição ou gargalo estrutural já observado; P1 = potencial alto com implementação plausível; P2 = dependente de cena/perfil; P3 = pesquisa opcional e hardware específico. Impacto qualitativo, não previsão de porcentagem.

| ID | Ação | Prioridade | Esforço | Risco | Alvo |
|---|---|---|---|---|---|
| A | Corrigir timers DX12 total e correlação CPU/GPU | P0 | médio | baixo | identificar caminho crítico |
| B | Contrato de draw e recuperação de apresentação | P0 | médio-alto | alto | correção/compatibilidade |
| C | Uma direct queue experimental para terreno e backend | P0 | médio-alto | alto | waits e gaps |
| D | Ownership DX12 de texturas/targets; remover drenagens redundantes | P0 | alto | alto | upload e interop |
| E | Ring de frames + frame pacing | P1 | médio | médio | bloqueio de slot, latência |
| F | Batching Java/JNI + state shadow | P1 | médio | médio | CPU-bound |
| G | Descriptors persistentes e root constants | P1 | médio | médio | binding |
| H | Grafo de passes/barreiras e aliasing seguro | P1 | alto | alto | GPU/banda |
| I | Upload GL persistente e arena paginada | P1 | médio | médio | p99 durante exploração |
| J | Backend Flywheel DX12 | P1 | alto | alto | Create/fábricas |
| K | Precache PSO e shader | P2 | médio | médio | stutter |
| L | HZB + GPU compaction + indirect | P2 | alto | alto | cenas ocluídas |
| M | Especialização de passes, early-Z, translucência | P2 | alto | alto | Solaris/GPU-bound |
| N | Dados compactos e meshing incremental | P2 | médio-alto | médio | CPU/streaming |
| O | Allocator, residency e GPU_UPLOAD/UMA | P2 | médio | médio | banda/memória |
| P | Enhanced barriers, render passes, async compute | P2/P3 | alto | alto | dependente de GPU |
| Q | VRS, mesh shaders, sampler feedback | P3 | alto | alto | GPUs compatíveis, qualidade opt-in |

## 3. P0 — Instrumentação e estabilidade antes de mudanças grandes

### A. Medição de GPU/CPU com pouco overhead

Em dx12_backend.cpp e dx12_gl_interop.cpp, inserir timestamps por pass (terrain, entities, block entities, hand, shadow, cada pass do pack, post, GUI, interop, present). Usar heaps de query e ResolveQueryData em buffers readback por frame slot; ler somente depois da fence correspondente. Converter ticks com GetTimestampFrequency da fila; correlacionar filas por GetClockCalibration/QPC se necessário. Não somar tempos de filas sobrepostas como se fossem caminho crítico. Nunca bloquear render thread só para obter a medida. Corrigir o 0,00 no total; diferenciar explicitamente ausente de zero. Marcadores PIX, eventos JFR e identificador de frame compartilhado Java/C++.

Registrar por frame: CPU active e blocked time, GPU duration e bubbles, JNI calls, direct/indirect draws e instâncias, pipeline/heap switches, descriptor copies, barriers por tipo, submit count, fences (CPU event vs GPU queue wait), bytes de upload/copy/readback, VRAM/residency, arena high-water, texture dirty bytes, p95/p99. Categorizar cada finishSceneForBackend por recurso e motivo. Guardar histogramas/counters agregados, não escrever log por draw.

Aceite: instrumentação habilitada não muda pixels e sua perturbação é medida; timestamps válidos para todos os passes e comparáveis entre modos. Rodar JFR e PIX separadamente quando a captura alterar a carga. Usar PIX timing captures para timeline e GPU capture para estados; Intel/AMD/NVIDIA profiling conforme adapter. Debug layer/GPU validation apenas em testes, não nos benchmarks de desempenho.
Fontes: [PIX Warnings](https://learn.microsoft.com/en-us/windows/pix/gpu-captures/find-issues-with-warnings), [Oracle JFR Java 21](https://docs.oracle.com/en/java/javase/21/troubleshoot/troubleshoot-performance-issues-using-jfr.html), [GPUOpen DX12](https://gpuopen.com/directx12/).

### B. Corrigir cancelamento de draw e fallback DXGI

Problema concreto: Dx12Shadow.draw retorna void e pode sair cedo para shader/mesh desconhecido, ou capturar RuntimeException; VertexBufferShadowMixin cancela a execução GL quando SKIP_GL/presenting, mesmo sem draw nativo. endFrame registra falhas de apresentação sem necessariamente invalidar presenting. Resultado possível: geometria ausente, falhas repetidas, frame incompleto.

Contrato proposto: HANDLED / UNSUPPORTED / FAILED_RECOVERABLE / FAILED_FATAL, com motivo agregado, recurso, geração e status da apresentação. Em modo híbrido, só cancelar GL quando draw efetivamente substituído e corretamente composto. No modo total, NÃO basta deixar o draw GL acontecer: o framebuffer GL não é automaticamente o backbuffer DXGI. Para objeto desconhecido, exigir compositor compatível com cor/profundidade/ordem ou fallback integral de frame/sessão, pré-detectado quando possível. Se não for possível reexecutar frame de forma segura, abandonar o frame incompleto e realizar transição no próximo limite consistente; se seleção de mixins exigir restart, mostrar diagnóstico e configurar fallback no próximo lançamento (não prometer hot-switch). Estado explícito Ready/Degraded/Resetting/Disabled, impedir cancelamento de GL antes de confirmar caminho de composição válido. Para device removal, coletar GetDeviceRemovedReason/DRED quando disponível, liberar recursos em ordem segura, evitar esperas infinitas por device perdido. Resize/swapchain failure têm recuperação distinta.

Validar shaders desconhecidos, topologia/layout não suportados, erro injetado em draw e Present, resource reload, mudança de dimensão, fullscreen, alt-tab, DXGI resize e falha nativa. Aceite: nenhuma geometria silenciosamente omitida; frame apresentado corresponde ao backend efetivo; diagnóstico limitado e fallback determinístico. Segurança de rendering vem antes de métricas de FPS. [DXGI swapchains](https://learn.microsoft.com/en-us/windows/win32/direct3d12/swap-chains).

## 4. P0 — Caminho DX12: reduzir fronteiras, esperas e duplicação

### C. Uma fila gráfica compartilhada, gravação paralela

Hoje terreno e backend geral compartilham device mas possuem filas distintas. Começar pelo experimento isolado no total: um FrameContext (allocator/listas, descriptor generation, upload slices, retire fence) por slot, gravação independente de terreno e backend; submissão ordenada na mesma direct queue. Comparar lotes de command lists versus múltiplos ExecuteCommandLists. Dependências entre listas na mesma fila ainda exigem transições/UAV barriers corretas; remover apenas fences inter-queue que se tornarem desnecessárias. Não trocar todos os waits por busy polling. Preservar as dependências com D3D11On12 e o contrato WGL dos recursos híbridos; só migrar o híbrido depois da prova de equivalência.

Mapear primeiro os produtores e consumidores de cena/depth/atlas; o trecho que exporta/importa a cena pode se tornar passagem de resource handle nativo e estado conhecido, sem cópia ou lock amplo quando mesma device/queue e formato compatível. Não presumir que toda exportação atual copie a imagem. Verificar lifetimes e ownership em cada borda.

Métricas: tempo entre submits, GPU idle gap, CPU wait, número de waits/fences, p95/p99, custo da apresentação, verificação visual. Se o trabalho já saturava a GPU e a fila única não melhora, preservar modo anterior como opção experimental. Referências: [Microsoft work submission](https://learn.microsoft.com/en-us/windows/win32/direct3d12/command-queues-and-command-lists), [Intel Xe-LP guide, 2023](https://www.intel.com/content/www/us/en/developer/articles/guide/lp-api-developer-optimization-guide.html), [AMD RDNA guide, 2023](https://gpuopen.com/learn/rdna-performance-guide/), [NVIDIA barriers, 2021](https://developer.nvidia.com/blog/?p=33064).

### D. Texture Authority Registry e interoperabilidade periférica

D3D11On12 requer Acquire/ReleaseWrappedResources e Flush apropriado antes do trabalho dependente na fila compartilhada; não eliminar flush sem remover a dependência que o torna obrigatório. O contexto GL residual e a duplicação de upload vanilla são a próxima fronteira. Em Dx12GlInterop, Dx12Shadow, AtlasRegionUpdates e backend nativo: mapear texture ID + geração → formato/dimensões/mips/dirty regions → recurso DX12 + descriptor → consumidores GL/DX12 → fences e estado.

Fases: (1) medir cada drenagem de finishSceneForBackend e uploads por tipo; (2) texturas somente DX12 recebem dados CPU uma vez, preservando atualizações parciais, alinhamento de row pitch e mips; (3) manter espelho GL apenas se houver consumidor real, atualizar sob demanda e controlar geração; (4) migrar render targets/depth, pós e GUI compatíveis para ownership DX12 contínuo; (5) restringir interop às fronteiras inevitáveis. A autoridade precisa acompanhar reload, exclusão/reutilização de ID, readback, atlas e packs, textura dinâmica, sampler state, filtros e resource packs. Não pular upload GL se mods acessam IDs/GL diretamente sem conhecimento do Direct. Em caso de consumidor desconhecido, manter espelho conservador.

Reutilizar o tracking regional já presente no atlas e a animação visível: não desenvolver novamente. Coalescer dirty rectangles somente quando o custo de cópia maior for inferior ao de submissão granular, sem perder mips/alpha/formatos. Ring persistent mapped de staging com subalocações alinhadas e retire fences; texturas/meshes estáticas em DEFAULT, dinâmicas por frame conforme perfil. Copy queue apenas quando tamanho e independência justificarem, evitar wait por textura. Para UMA, considerar custom heaps e GPU_UPLOAD apenas com suporte medido, não assumir que DEFAULT e UPLOAD sempre têm custo de PCIe em UHD630.

Aceite: reduzir bytes duplicados, flushes e CPU/GPU waits sem divergência de atlas, texturas animadas ou packs; comparar híbrido/total com consumidores GL conhecidos e desconhecidos. [D3D11On12](https://learn.microsoft.com/en-us/windows/win32/direct3d12/direct3d-11-on-12), [AcquireWrappedResources](https://learn.microsoft.com/en-us/windows/win32/api/d3d11on12/nf-d3d11on12-id3d11on12device-acquirewrappedresources), [Porting D3D11→12](https://learn.microsoft.com/en-us/windows/win32/direct3d12/porting-from-direct3d-11-to-direct3d-12), [DirectXTK12 memory](https://github.com/Microsoft/DirectXTK12/wiki/Memory-Management), [GraphicsMemory](https://github.com/Microsoft/DirectXTK12/wiki/GraphicsMemory).

## 5. P1 — Frontend, pipeline e memória de renderização

### E. Frames-in-flight e pacing

Separar fence de vida útil de cada slot da disponibilidade do backbuffer e do pacing DXGI. isCurrentFrameSlotReady não indica necessariamente defeito: a CPU pode ter alcançado GPU saturada. Experimento 1/2/3 frames in flight, mantendo swapchain e buffer count corretos. Testar waitable swapchain (FRAME_LATENCY_WAITABLE_OBJECT/SetMaximumFrameLatency) e espera antes de iniciar o frame; diferenciar vsync, tearing permitido pelo sistema, cap FPS e input latency. Manter lógica GLFW/Minecraft de janela coerente. Medir tempo de espera por slot, queue depth, memória, tempo de GPU, frame time real de apresentação e latência; não aumentar FPS artificialmente acumulando frames. [DXGI pacing](https://learn.microsoft.com/en-us/windows/uwp/gaming/reduce-latency-with-dxgi-1-3-swap-chains), [swap chains](https://learn.microsoft.com/en-us/windows/win32/direct3d12/swap-chains).

### F. Batching Java → JNI → DX12

Priorizar entidades, partículas, GUI e block entities, pois terreno já possui multi-draw/ExecuteIndirect. Em Dx12Shadow e chamadas NativeDx12, medir setters redundantes, marshaling, conversão de matrizes e alocações. Introduzir packet buffer direto persistente com header de versão, tamanho, geração de recurso e sequência; comandos SET_PIPELINE, SET_TEXTURES, SET_CONSTANTS, DRAW_INDEXED, DRAW_INSTANCED, END_BATCH. Java coalesce estados equivalentes e envia lotes, C++ aplica state shadow por command list. Cuidar do lifetime de buffers e dados após JNI (cópia ou ownership explícito até fence); validar limites de offsets, não armazenar ponteiros de memória temporária. Usar sort por pipeline/material apenas em grupos opacos cuja ordem possa mudar; transparência, stencil, GUI, scissor, depth, callbacks e leitura de framebuffer definem boundaries. Encaminhar dados de RenderType/pack sem perder semântica. Não desabilitar um mod de batching concorrente sem detectar conflito real.

Aceite: reduzir JNI calls e CPU render time em GUI/entidades/fábrica sem pixels ausentes, mudança de blend ou ordem. Referência ImmediatelyFast para buffers imediatos; [repositório](https://github.com/RaphiMC/ImmediatelyFast), [issue 419, HUD/custom shaders em 1.21.1](https://github.com/RaphiMC/ImmediatelyFast/issues/419), [issue 289, regressão iGPU 1.21.1](https://github.com/RaphiMC/ImmediatelyFast/issues/289). Não transferir resultados numéricos de outras versões.

### G. Descriptor heaps, root signature e binding

Auditar o que já existe nos caches nativos. Heap shader-visible SRV/CBV/UAV persistente por geração, índices estáveis de textura, sampler cache, descriptor table compacta; reutilizar descriptors sem sobrescrever slots em uso pela GPU. Retirar por fence. Agrupar por heap e pipeline para reduzir trocas. Root constants para draw ID, flags, índices e offsets pequenos; root CBV para dados maiores respeitando alinhamento; manter root signatures pequenas, evitar excesso de DWORDs. RS 1.1 com flags de dados estáticos somente onde contrato é verdadeiro.

Bindless opcional: consultar ResourceBindingTier, RootSignature e ShaderModel; direct heap indexing exige suporte SM 6.6 e flags apropriadas. Baseline continua tabelas compatíveis. Benchmark separado para packs e vanilla; medir heap switches, CPU binding, cache misses, VRAM, tempo GPU. [Resource binding](https://learn.microsoft.com/en-us/windows/desktop/direct3d12/resource-binding-flow-of-control), [NVIDIA descriptors, 2023](https://developer.nvidia.com/blog/?p=71317), [Intel Xe-LP guide](https://www.intel.com/content/www/us/en/developer/articles/guide/lp-api-developer-optimization-guide.html).

### H. Render graph incremental, sem abstração excessiva

Começar por passes conhecidos do Direct (terrain, shadows, backend world, pós, GUI e present). Declarações de reads/writes por subresource, estados, ordem semântica, ownership e lifetime. Compilar dependências; coalescer barriers, combinar estados de leitura válidos, evitar transição ida-e-volta sem uso; distinguir UAV hazard, aliasing e transições reais. Treat shaderpacks externos inicialmente como nós opacos com contratos conservadores; nunca reordenar efeitos com dependências desconhecidas. Preservar ping-pong, histórico temporal, múltiplos color targets e depth snapshots. Aliasar attachments temporários apenas quando lifetimes não se sobrepõem e com barreiras apropriadas; manter orçamentos de memória por dimensão/resolução.

Experimento: planner legado vs manual, depois enhanced barriers e render passes capability-gated (OPTIONS12 para EnhancedBarriersSupported, OPTIONS5 RenderPassesTier); usar ID3D12GraphicsCommandList7 onde suportado, manter legacy. Render passes com load/store explícitos só quando conteúdo descartado não será lido; não agrupar passes incompatíveis. Medir barrier count, cache/idle gaps, bytes copiados, bandwidth, VRAM, CPU record time e pixels. [Enhanced barriers](https://learn.microsoft.com/en-us/windows-hardware/drivers/display/enhanced-barriers), [D3D12 render passes](https://learn.microsoft.com/en-us/windows/win32/direct3d12/direct3d-12-render-passes), [NVIDIA barriers](https://developer.nvidia.com/blog/?p=33064).

### I. OpenGL: staging persistente e arenas paginadas

GlTerrain.upload usa glBufferSubData e allocate expande ~1,5× copiando toda a arena. Primeira mudança: páginas por região/size class, freelist, offsets e geração estáveis, retirement por GLsync após último draw. Crescer alocando página nova, compactar somente em orçamento de fundo e atualizar handles atomicamente. Agrupar multi-draw por página para não destruir batching. Segunda mudança: GL 4.4 ou ARB_buffer_storage → staging persistent mapped por regiões protegidas por fence; testar coherent vs explicit flush. Não confundir staging transitório com mesh permanente: manter mesh em storage GPU apropriado e usar glCopyBufferSubData quando preferível, ou mapear arena com lifetime seguro e prova de desempenho. Nunca escrever região ainda consumida. GL4.3 sem extensão mantém glBufferSubData, orphaning/multiple-buffer quando apropriado. Evitar glFinish no hot path e esperar fences somente sob pressão real.

A/B: exploração rápida, teleporte, rebuild repetido, alta distância, rotação, steady scene. Medir tempo de upload, cópia de crescimento, fragmentação (livre total vs maior intervalo), p99/p99.9, páginas e draw calls. Aceite: menos spikes sem regressão relevante em FPS de câmera parada/VRAM. [Khronos Buffer Object Streaming](https://wikis.khronos.org/opengl/Buffer_Object_Streaming), [glBufferStorage](https://wikis.khronos.org/opengl/GLAPI/glBufferStorage).

### J. Flywheel 1.0.6/Create 6.0.10 — recuperar instancing real

Hoje FlywheelShaderPackMixin força backend off no total. Evitar otimizar centenas de draws vanilla derivados de desligar instancing se for possível manter representação de instâncias. Verificar API exata do Flywheel 1.0.6, Backend.REGISTRY, lifecycle e interface de Engine/InstanceType; implementar backend opcional Direct com compileOnly e detecção de versão. Não assumir que registrar backend sozinho basta: adaptar visual context, model, material, light, crumbling, overlays, shaderpack semantics e unload.

Protótipo para transformed/rotating instances: mesh estática por modelo, layout de instância com transformação, light, color e parâmetros cinéticos; dirty spans de instance buffers; DrawIndexedInstanced por modelo/pipeline; depois ExecuteIndirect e culling quando medir benefício. Manter fallback para backend off ou híbrido conforme compatibilidade, nunca misturar instancing e renderer padrão para o mesmo objeto. Testar engrenagens, eixos, contraptions, iluminação, visualização Ponder, translucência e shaders. Factory benchmark pequeno/médio/grande, contador de instâncias/draws, upload bytes, tempo CPU de visual updates, GPU geometry e frame time. Ganho potencial alto em fábricas; nenhuma alegação de ganho baseada no mundo vazio.

Fontes: [Flywheel](https://github.com/Engine-Room/Flywheel), [Create mc1.21.1 FlywheelVisual](https://github.com/Creators-of-Create/Create/blob/mc1.21.1/dev/src/main/java/com/simibubi/create/content/kinetics/flywheel/FlywheelVisual.java), [Create build.gradle 1.21.1](https://github.com/Creators-of-Create/Create/blob/mc1.21.1/dev/build.gradle), [caso de regressão Flywheel/Create 6.0.10](https://github.com/Creators-of-Create/Create/issues/10667). Issue é relato, não medição universal.

## 6. P2 — Visibilidade, shaderpacks e dados

### K. Precache de PSO e shader

Já existe cache de PSO. Diferenciar hit em runtime de precache de combinações previstas antes do primeiro draw. Em reload, construir lista de RenderTypes, variantes Direct, shaders de pack e estados de blend/depth/formats conhecidos. Compilar fora da render thread com limite de workers para não disputar CPU com meshing e servidor integrado. Chave por shader bytecode/hash, layout, root signature, RT/DS formats, raster/blend/depth, adapter/driver e versão Direct/SDK. Pipeline Library persistida com validação e descarte em incompatibilidade. Fallback genérico apenas quando produz imagem semanticamente equivalente; caso contrário adiar ativação de variante, não usar shader errado. Guardar tempo de compilação, cache hit, p99/p99.9, primeira entrada, reload e uso de memória. [Microsoft PSO sample](https://learn.microsoft.com/en-us/samples/microsoft/directx-graphics-samples/d3d12-pipeline-state-cache-sample-win32/), [Unreal Engine PSO precaching, 2025](https://www.unrealengine.com/tech-blog/game-engines-and-shader-stuttering-unreal-engines-solution-to-the-problem).

### L. HZB conservativo + compactação GPU + ExecuteIndirect

Não confundir com graph/face/frustum culling existentes. Usar lista de candidatos já filtrada na CPU e depth de opacos, construir pirâmide conservadora: convencional Z usa redução de máxima profundidade para provar objeto atrás de todos os pixels cobertos; reversed-Z usa mínima; considerar clear depth e projeção. Testar AABB projetada, nível de mip que cubra o retângulo, limites conservadores e todos os texels necessários. Previous-frame HZB demanda margem e invalidação em teleporte, camera cut, FOV/resize, mudanças de dimensão, occluders removidos e câmera próxima; objetos atravessando near plane, translucência/alpha test incerto, shaders que deformam vértices e candidatos sem prova ficam visíveis. Shadow culling é independente da visibilidade da câmera.

Gerar lista compacta em compute (prefix sum/atomics por bucket, estudar custo) e count buffer para ExecuteIndirect, validar capacidade/overflow, barriers UAV→INDIRECT_ARGUMENT e lifetime. Priorizar assinatura apenas draw/dispatch quando possível; não contar ganho de CPU se já há indirect. Rodar na direct queue primeiro. Modo alternativo CPU fallback, sem readback sincronizado. Usar thresholds por contagem/densidade para evitar compute inútil em planície. Teste com câmera móvel, cavernas, cidades, vista aérea, edição/remoção de blocos e packs. Medir GPU compute + HZB, primitives, pixel invocations, terrain pass e frame total. [Microsoft ExecuteIndirect sample](https://github.com/microsoft/DirectX-Graphics-Samples/blob/master/Samples/Desktop/D3D12ExecuteIndirect/src/D3D12ExecuteIndirect.cpp), [AMD RDNA guide](https://gpuopen.com/learn/rdna-performance-guide/).

### M. Solaris, shaderpack cost e overdraw

Primeiro obter timestamps que funcionem. Perfis por resolução e distância de render, variar isoladamente shadow map e translucência para diagnosticar, sem confundir qualidade menor com otimização equivalente. Para opacos, ordenar front-to-back por buckets de distância dentro de grupos compatíveis e medir early-Z; depth prepass seletivo somente se shading caro compensar draw/vertex extra e shader não altera profundidade de maneira incompatível. Evitar clear/copy full-screen redundante, pass morto apenas se saída comprovadamente não consumida, formatos de attachments compactos somente se precisão equivalente e contrato do pack permitir. Reduzir churn de framebuffer e reutilizar resultados invariantes por frame; precomputar constantes de câmera/material e expressões uniformes, avaliar shader compiler e register pressure com ferramentas de fornecedor. Não alterar arbitrariamente GLSL traduzido para HLSL: derivatives, discard, precision, blending, depth, history, fog, vertex displacement são contratos de compatibilidade.

Sombras: medir pixels/triângulos e GPU pass time, não perseguir 127→74 draws como se provasse ganho. Cascatas/tiles ou cache temporal apenas em renderer controlado e com invalidação de luz, câmera, blocos, entidades e água; não presumir que packs aceitem. O culling existente ignora packs que alteram vértices, preservar conservadorismo. Translucência: cache de sorting atual pode evoluir para plano de ordenação/threshold de movimento provado por cruzamento de planos, em vez de refazer lista inteira. Manter ordem vanilla/pack; OIT ou shading de menor resolução são modos opcionais com possível diferença de imagem. GUI/texto nunca degradados sem necessidade. Medir PS invocations, bandwidth e pass time em cenas de água/vidro e efeitos; testar movimento e snapshots, não só screenshots parados.

[Iris rendering properties](https://github.com/IrisShaders/docs/blob/main/src/content/docs/current/Reference/Shaders.Properties/rendering.mdx), [Iris shadows](https://github.com/IrisShaders/docs/blob/main/src/content/docs/current/Guides/Your%20First%20Shaderpack/4_shadows.mdx), [Iris issue 2600, exemplo de overdraw translúcido 1.21.1 Fabric — inspiração, não teste NeoForge](https://github.com/IrisShaders/Iris/issues/2600), [Iris issue 3283, sombras/block entities NeoForge 1.21.1](https://github.com/IrisShaders/Iris/issues/3283).

### N. Meshing incremental, dados compactos e JVM

Revisar TerrainMeshStore e builders: dirty graph por seção e geração, snapshot imutável de dados dos vizinhos, separar mudanças de câmera de mudanças de geometria, cache incremental de render lists; cancelar trabalhos obsoletos e priorizar chunks próximos/visíveis sem starvation. Usar estruturas SoA e IDs primitivos se profiling mostrar travessias e alocações; não duplicar graph-angle/biome caches atuais. Medir concorrência dos builders com servidor integrado/driver; ajustar workers dinamicamente por orçamento de frame e backlog, sem sacrificar MSPT. Evitar recomputar faces/lighting/tint/model data invariantes; preservar hooks NeoForge, model data, fluid renderer, blockstate, ambient occlusion e modded quads. Experimento de 16 bytes por vértice apenas se quantização e dados exigidos pelo shader equivalentes; comparar 20 bytes existente. Verificar custo de decode, quantização UV, normals, light/tint, IDs do pack; layout especializado para vanilla e fallback para custom. Não fazer greedy meshing universal: UV repetição, lighting/AO, conectividade, formas modded e shaders tornam merges incorretos. Testar somente faces idênticas sob prova de equivalência.

JFR Java 21: alocações por frame em BlockPos, matrizes, listas de candidatos, wrappers JNI, arrays temporários e ByteBuffer. Reutilizar scratch por thread, estruturas primitivas/off-heap com lifetime definido; não aplicar pools indiscriminadamente. Avaliar tempo de GC e alocação, não recomendar flags globais como aumento garantido de FPS. FerriteCore/Lithium/ModernFix são referências para cache e dedup, mas Direct já implementa várias; preferir compatibilidade e não duplicação, especialmente simulação/ticking que afeta MSPT e não GPU FPS diretamente. Verificar tags 1.21.1 NeoForge antes de qualquer port; ramos recentes são somente inspiração.
Fontes: [Sodium RenderSectionManager, branch dev](https://github.com/CaffeineMC/sodium/blob/dev/common/src/main/java/net/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager.java), [OcclusionCuller](https://github.com/CaffeineMC/sodium/blob/dev/common/src/main/java/net/caffeinemc/mods/sodium/client/render/chunk/occlusion/OcclusionCuller.java), [VulkanMod](https://github.com/xCollateral/VulkanMod) e [histórico de mudanças de staging/formatos](https://github.com/xCollateral/VulkanMod/pull/778/files) (Fabric/outras versões: técnica transferível, não compatibilidade), [Lithium NeoForge mixins](https://github.com/CaffeineMC/lithium/blob/develop/lithium-neoforge-mixin-config.md), [FerriteCore](https://github.com/malte0811/FerriteCore), [ModernFix](https://github.com/embeddedt/ModernFix), [JFR](https://docs.oracle.com/en/java/javase/21/troubleshoot/troubleshoot-performance-issues-using-jfr.html).

### O. Allocator, residency e upload adaptado ao hardware

Auditar allocations por frame/reload antes de trocar allocator: Direct já possui arenas e ring. Para committed resources pequenos e frequentes, subalocação de heaps ou D3D12MA; budget de VRAM/UMA via DXGI QueryVideoMemoryInfo, pressão de memória e eviction conservadora para recursos não usados, sem criar paging thrash. Nunca liberar recursos ou descriptors ainda em uso. Para iGPU, testar caminho UMA específico somente com ARCHITECTURE1 (UMA/CacheCoherentUMA) e formatos compatíveis. Para discretas com ReBAR e OPTIONS16 GPUUploadHeapSupported, testar GPU_UPLOAD para dados frequentemente escritos, sem assumir ganho ou suporte. Não ler de upload write-combined. Medir bandwidth, CPU writes, bytes de staging/copy, residency, memory peaks, spikes de reload, custo de alocação; fallback DEFAULT+UPLOAD e allocator atual. [D3D12MA](https://gpuopen.com/d3d12-memory-allocator/), [AMD RDNA guide](https://gpuopen.com/learn/rdna-performance-guide/), [DirectXTK12 Memory](https://github.com/Microsoft/DirectXTK12/wiki/Memory-Management).

## 7. Recursos opcionais: não exigir DX12 Ultimate

Registrar capacidade efetiva por adapter/driver/feature level/shader model, não inferir pelo nome da placa. UHD630 permanece caminho de primeira classe com vertex/index tradicional, tabelas de descriptors e barriers legadas. Guias Intel Xe/Arc são de gerações diferentes, não prova de suporte UHD630. O SDK também afeta capabilities; [Agility SDK](https://devblogs.microsoft.com/directx/directx12agility/).

- Async compute: somente após encontrar sobreposição real de workloads complementares na timeline. Começar HZB na direct queue; testar uma compute queue com dependências largas e sem waits de CPU. Em iGPU, disputa por bandwidth/EUs pode piorar. A/B GPU total, gaps, stalls, queue overlap; desativar por adapter se regressão. [AMD concurrent execution](https://gpuopen.com/learn/concurrent-execution-asynchronous-queues/), [NVIDIA overlap](https://developer.nvidia.com/blog/?p=33048).
- VRS: OPTIONS6 + tier, shading rate por draw ou imagem conforme suporte. Aplicar apenas a passes declarados tolerantes, como blur/refração/fog; preservar UI/texto, temporal/depth/derivatives; qualidade alterada explicitamente opt-in. Medir GPU pass, frame e imagem em movimento; comparar qualidade equivalente quando possível. [VRS](https://learn.microsoft.com/en-us/windows/win32/direct3d12/vrs), [sample refraction](https://learn.microsoft.com/en-us/samples/microsoft/directx-graphics-samples/d3d12-variable-rate-shading-sample-win32/).
- Mesh shaders: OPTIONS7 MeshShaderTier, SM adequado; meshlets agrupados por seção/material, amplification culling e LOD opcional só para geometria compatível; não abandonar ExecuteIndirect/vertex pipeline. Alto esforço e risco de layout/modded shader. [Microsoft mesh shader samples](https://learn.microsoft.com/en-us/samples/microsoft/directx-graphics-samples/d3d12-mesh-shader-samples-win32/).
- Sampler feedback: OPTIONS7 SamplerFeedbackTier; baixa prioridade para atlas residente. Só justificar quando packs enormes/texturas virtuais comprovarem pressão de memória e streaming. Medir feedback overhead/mip residency; fallback atlas atual. [OPTIONS7](https://learn.microsoft.com/en-us/windows/win32/api/d3d12/ns-d3d12-d3d12_feature_data_d3d12_options7), [Intel Arc API guide](https://www.intel.com/content/www/us/en/developer/articles/guide/arc-a-series-gaming-api-developer-optimization.html).
- Enhanced barriers/render passes: tratados em H, nunca transformar disponibilidade em ganho presumido.

## 8. Evidência externa de engines e jogos

A demonstração do motor de Forza Motorsport 5 portado por Turn 10 para D3D12 em PC, descrita pela Microsoft em 2014, ilustra mudança de modelo de submissão e PSOs; não é benchmark comparável ao Direct nem afirmação sobre todos os jogos Forza. [Microsoft DirectX 12](https://devblogs.microsoft.com/directx/directx-12/). A apresentação GDC 2017 Moving to DX12 discutida pela pesquisa aponta benefícios de CPU e custos de sincronização cross-queue em PC; [slides originais](https://media.gdcvault.com/gdc2017/Presentations/rodrigues_tiago_moving_to_DX12.pdf) (referência da pesquisa, sem reanálise do PDF nesta consolidação). Unreal Engine demonstra precache de PSOs orientado aos materiais e mesh state, não simples cache reativo. [Epic, 2025](https://www.unrealengine.com/tech-blog/game-engines-and-shader-stuttering-unreal-engines-solution-to-the-problem). Transferir princípios e testar, não copiar números, não atribuir técnicas não documentadas a jogos comerciais. A pesquisa encontrou mais evidência pública nos SDKs e engines do que em detalhes internos de jogos específicos.

## 9. Protocolo de implementação e validação

Ordem recomendada: A+B → C (queue experimental) → D (ownership/interop) → E (pacing) → F+G (frontend/binding) → H (grafo conhecido) → I (GL, trilha independente) → J (Flywheel) → K/L/M/N/O conforme perfil → recursos P/Q sob capability. Se A indicar outro caminho crítico, reordenar. Implementar uma hipótese por flag/commit, sem alteração global de qualidade. Preservar hybrid/GL baseline e configurações atuais; sem mudanças destrutivas em mixins.

Matriz: UHD630 prioritária, Intel Xe/Arc, AMD iGPU/discreta, NVIDIA Pascal/Turing se suportadas e RTX moderna; driver atual e um anterior estável quando viável. Em cada adapter, GL otimizado, DX12 híbrido e total quando compatíveis. Minecraft 1.21.1 NeoForge exclusivamente para validação local; versões exatas de mods e packs, mesma Raydiance. Vanilla sem shader, Lus e Solaris com presets idênticos entre A/B. Cenas fixas: planície/vista distante, floresta, caverna, base densa, água/vidro, entidades/partículas, GUI/menus, reload, exploração/teleporte, fábrica Create real e modpack real pesado. Janela/fullscreen, resize, VSync on/off e cap controlado.

Procedimento: mesma seed, posição/rota e replay de câmera, mesma resolução/distância, mesma lista de mods/JVM/driver, mesmo warmup, carga de servidor e chunks comparáveis. Alternar A/B ou ABBA em pelo menos 5 pares quando possível; reiniciar entre sessões para medir cache fria, separar execução quente. Registrar clocks, temperatura, GC e MSPT; não misturar rodada de servidor sobrecarregado com limpa. FPS = frames / tempo total; reportar p50/p95/p99/p99.9 frame time, distinguir 1% low de inverso do p99, mediana entre rodadas e dispersão. Usar tempo de apresentação quando disponível, não só CPU submit rate. Guardar raw data, git SHA, config e screenshot/diff. Comparar imagem em câmera/tempo fixos, mais testes temporais para movimento. Nenhum ganho anunciado antes de reprodução.

Critérios sugeridos (não resultados): melhoria consistente acima da variabilidade do baseline na métrica-alvo e sem regressão material de p95/p99, latência, memória, MSPT ou qualidade equivalente; reportar tradeoffs e hardware onde piora. Testes de equivalência existentes devem passar (reexecutar unit/graphics tests), incluir cenas modded e testes de device/resize/reload. Para recursos que mudam imagem, opção explícita, off por padrão até validação. Se apenas deslocar tempo de CPU para GPU ou vice-versa sem melhorar caminho crítico, não promover a mudança. Manter rollback por flag quando viável.

## 10. Evitar

Não adicionar filas por moda; waits por pass; CPU busy polling; glFinish em cada upload; copiar framebuffer inteiro para contornar toda incompatibilidade; ampliar frames em voo sem medir latência; converter todo mesh estático para UPLOAD; usar persistent map sem lifetime/fences; destruir batching com páginas pequenas demais; impor mesh shaders/SM 6.6 ao baseline; VRS ou resolução menor como suposto ganho sem perda; agressividade de culling que remove sombras/objetos válidos; alterar ordem de blend/GUI; reimplementar 17 otimizações existentes; importar código sem conferir licença; tratar FPS de mundo vazio como prova de desempenho de fábrica; confundir redução de draw count, uso de RAM ou MSPT com ganho de GPU; alegar superioridade geral sobre Sodium com uma cena.

**Conclusão de engenharia:** o maior candidato estrutural é tornar o caminho total realmente nativo em ownership, reduzir sincronizações entre terreno/backend/GL e diminuir trabalho duplicado; não apenas adicionar técnicas de culling. Em Solaris, medir custo de cada pass antes de alterar o shader. Em cenas CPU-bound, recuperar instancing do Flywheel e reduzir granularidade Java/JNI e binding. No GL, focar stutter de upload/crescimento e meshing, já que o FPS sustentado registrado está próximo de Sodium. Todas são hipóteses testáveis, não promessas.

## 11. Status da implementação (24/11/2026)

### A. Medição: feito o que destrava o resto

- **Causa do "0,00 ms" do Solaris no modo total.** Os timers do passe de mundo usavam o índice do slot de quadro (3 slots). O Solaris faz exatamente 3 envios por quadro (terreno, transparência e mundo), então o timer do mundo caía sempre no mesmo slot e era zerado antes da leitura: 600 de 600 leituras pendentes. Agora há um anel próprio de 6 timers (`kWorldTimers`, `dx12_gl_interop.cpp`), e o Solaris lê 600 de 600.
- **Ausente deixou de ser mostrado como zero.** A linha `Direct DX12 backend timing` diz "n/a" sem estágio de pack, "unmeasured" quando nenhuma leitura completou, ou o tempo por estágio medido. Ela conta as leituras ok, pendentes, inválidas e puladas.
- **Solaris no modo total, ms de GPU por quadro** (UHD 630, 1080p): passes do pack 8,2; exportação da cena 3,1 (duas vezes por quadro); importação 2,3 (duas vezes); composite do terreno 1,7; apresentação e limpezas 1,0; demais desenhos do backend ~2. As cópias com inversão de linhas entre backend e pack somam ~7 ms (28% do quadro de 24,8 ms). No Lus, ~3,6 ms. É a candidata estrutural de C e D.
- **Não feito:** timestamps por passe do pack, PIX, eventos JFR com identificador de quadro e os contadores de barreiras e descriptors.

### B. Contrato de draw e fallback de apresentação: feito

- **Contrato de draw.** `Dx12Shadow.draw` devolve se o DX12 gravou o desenho. Cada programa que o backend não consegue desenhar (sem shader, sem tradução HLSL, falha nativa) gera um aviso único no log ("Direct DX12 backend cannot draw …; that geometry is missing in DX12-only mode"). Os desenhos pulados por quadro e os principais programas entram na linha de timing. Antes eram só contados, nunca registrados.
- **Na cena do Solaris** não houve nenhum desenho pulado.
- **Fallback de apresentação.** Com três falhas seguidas do Present:
  - o OpenGL volta a apresentar a janela;
  - o interop do terreno reinicia no modo híbrido no limite de tick;
  - `config/direct-backend.properties` vira `dx12.only=false`, para o próximo lançamento começar no híbrido;
  - o motivo vai para o log.

  Teste com falha injetada (`-Ddirect.phase1.failPresentAfter=2000`): o jogo seguiu por 3 janelas de 60 s, com passes de mundo, transparência e sombra em todo quadro, e o arquivo de backend foi trocado. A imagem, porém, congelava até a correção descrita no item seguinte.
- **Não feito:** os estados Ready/Degraded/Resetting/Disabled, o DRED/device removed, o resize separado e o fallback por desenho desconhecido. Hoje um desenho desconhecido só é avisado: uma troca automática de sessão por causa de um shader de mod raro desligaria o modo total com frequência demais.
- **O "híbrido mais rápido" pós-fallback era um defeito, já corrigido.** O híbrido reiniciado pelo fallback parecia rodar a 35 FPS contra 27, com importação do mundo de 0,02 ms. A comparação de imagem mostrou a causa: as capturas de 1 em 1 s eram idênticas byte a byte, ou seja, o mundo congelava no quadro do fallback. O ganho de FPS era só o efeito disso.
  - **Causa.** O primeiro Present em pipeline do só-DX12 liga `directTerrainBackendOnly(true)` no renderer de terreno, e só a destruição do backend desligava a flag. No híbrido reiniciado ela continuava ligada. Assim, `bridgeEnd` deixava de devolver as imagens ao D3D11On12 e os passes do mundo pulavam a saída compartilhada. O OpenGL compunha um mundo velho e desenhava a GUI por cima.
  - **Correção.** `Dx12Shadow.presentFallback` chama `Dx12BackendNative.leaveBackendOnly()` antes de reiniciar o interop.
  - **Verificação.** Com o Solaris e a mesma cena congelada (`-Ddirect.capture.dir`, `GameCapture`), o híbrido pós-fallback difere do híbrido normal em média 0,07 por canal. A diferença entre quadros da mesma sessão é 0,08. A importação do mundo volta a 1,36 ms, e o FPS fica em 22, igual ao híbrido normal (21–25).
  - **Controle.** Sem pack, a mesma cena difere 17,8 em média, então o Solaris está aplicado no híbrido.
  - **Conclusão.** Não há atalho de transferência no híbrido.

### Próximo

### C/D, primeiro corte: último passe do mundo direto na cena do backend (24/11/2026)

**O que muda.** No modo só-DX12, o último passe do pack desenhava no alvo próprio do renderer de terreno, com linhas de cima para baixo. O backend importava esse resultado para a sua cena, de linhas de baixo para cima, com um shader de tela cheia. Agora o backend oferece a cena antes do quadro do mundo (`Dx12Shadow.offerWorldScene` → `directOfferWorldScene`), e o último passe desenha nela por uma variante com linhas invertidas (`buildFlippedWorldPass`, `dx12_gl_interop.cpp`).

**Como a imagem fica a mesma.**
- O pixel shader do pack continua vendo as coordenadas de cima para baixo. `SV_Position` vira um interpolador comum, que o vertex shader preenche com a posição lógica do pixel.
- `ddy` é negado. Com altura par, os quads 2×2 juntam as mesmas linhas, só que invertidas, então toda derivada mantém o valor absoluto e só o `ddy` troca de sinal.
- Passes com vertex shader próprio (`// direct:fullscreen-vertex`, como o do Lus) recebem um vertex shader envoltório. Ele chama `passVertex` e põe a posição real por último, para os registradores de entrada do pixel shader não mudarem.

**Quando continua a cópia.** O motivo aparece na linha `Direct DX12 last world pass: …` do log.
- Passe compute, passe HDR ou passe com mais de uma saída.
- `SV_Position` escrito de outro jeito.
- Altura ímpar com derivadas (`ddx`, `ddy`, `fwidth`, `.Sample`, `.SampleBias`, `.SampleCmp`, `CalculateLevelOfDetail`): os quads deixariam de coincidir.

Janela em modo janela costuma ter altura ímpar (1920×1061 no harness), e Solaris e Lus usam derivadas. Então o corte vale em tela cheia (1080) e em alturas pares. Para desligar: `-Ddirect.dx12.worldIntoScene=false`.

**Medição.** Solaris, só-DX12, 1600×900, mesma cena congelada (`-Ddirect.capture.dir`):

| | Desligado | Ligado |
| --- | --- | --- |
| Diferença média de imagem | — | 0,07 (entre quadros da mesma sessão: 0,07) |
| Linhas e colunas da borda | — | iguais (uma linha de deslocamento daria 5,3) |
| Importação na GPU | 1,30 ms | 0,96 ms |
| Listas do backend | 6,12 ms | 5,84 ms |
| Passes do pack | 5,79 ms | 5,63 ms |
| FPS | 56,8 | 56,3 |

O FPS não mudou porque nessa resolução o quadro é limitado pela CPU: 14,5 ms de "rest of CPU" contra cerca de 12 ms de GPU. Em 1080p, CPU e GPU ficam empatadas, cerca de 20 ms cada.

**Próximo.** As cópias que restam no Solaris em 1080p são:
- exportação 2,8 ms;
- importação da transparência, com profundidade, cerca de 1,5 ms;
- composição 1,5 ms.

Só vale atacá-las junto com a CPU do quadro, que hoje limita o mesmo tanto. A causa do "híbrido pós-fallback mais rápido" foi resolvida acima: era um defeito.
