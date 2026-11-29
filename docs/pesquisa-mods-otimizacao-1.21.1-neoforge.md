# Pesquisa: código dos maiores mods de otimização (1.21.1 NeoForge)

Pesquisa feita em 23/11/2026 lendo o código-fonte das versões 1.21.1 com NeoForge.
Os clones ficaram só na pasta temporária da sessão. Nenhum código foi copiado para o
Direct. Este documento descreve **técnicas**, não trechos para portar. Leia as
licenças antes de reaproveitar qualquer ideia literalmente.

| Mod | Ref. lida | Licença | Área |
| --- | --- | --- | --- |
| Sodium | tag `mc1.21.1-0.8.13` (common + neoforge) | PolyForm Shield 1.0.0 | terreno, render imediato, texturas |
| Embeddium | branch `21.1/neoforge` (1.0.15) | LGPL-3 | fork do Sodium 0.5.8 |
| Iris | branch `1.21.1` | LGPL-3 | shaderpacks, sombra, batching de entidades |
| ImmediatelyFast | branch `1.21` (MC 1.21.1, Neo 21.1.250) | LGPL-3 | render imediato, HUD, texto, mapas |
| EntityCulling | `main` (alvo `1.21.1-neoforge`) | tr7zw Protective | oclusão de entidades/BEs por raycast |
| MoreCulling | branch `1.21.1-multiloader` | GPL-3 | culling de faces, folhas, BEs |
| ModernFix | tag `5.26.1+1.21.1` | LGPL-3 | carregamento, memória, threads |
| FerriteCore | branch `1.21.1` | MIT | memória de BlockState e modelos |
| Lithium | tag `mc1.21.1-0.15.4` | LGPL-3 | simulação (servidor integrado) |
| Moonrise | branch `mc/1.21.1` | GPL-3 | chunks, luz (Starlight), colisões |
| BadOptimizations | branch `src/archive/1.21.1` | não verificada | lightmap, céu, lookups |

C2ME, Nvidium e Voxy não têm versão NeoForge 1.21.1 e ficaram fora.

---

## 1. Sodium 0.8.13 (1.21.1)

### 1.1 Grafo de visibilidade (`render/chunk/occlusion/OcclusionCuller.java`)
- Faz uma BFS com `DoubleBufferedQueue`. Cada seção guarda `lastVisibleFrame` e uma
  máscara de 6 bits `incomingDirections`. Ao entrar numa seção pela primeira vez no
  quadro, a máscara é zerada e a seção vai para a fila. Visitas seguintes só fazem OR
  das direções.
- A conectividade vem de `VisibilityEncoding.getConnections(visData, incoming)`.
  `visData` é um `long` de 6×6 bits (de cada face para cada outra face).
- **Máscara de ângulo:** se `|dx|>|dy|` ou `|dz|>|dy|`, o caminho UP↔DOWN é cortado.
  O mesmo vale para os outros eixos. Isso descarta caminhos que, desse ângulo, não podem
  ser vistos.
- `getOutwardDirections` só deixa a busca andar para longe da câmera.
  `adjacentMask` evita checar `null`.
- **Distância:** a AABB da seção é expandida 1 bloco (-1..17) e o fog é cilíndrico
  (`xz² < r²` e `|y| < r`). Com `useFogOcclusion`, a busca vai até a distância
  efetiva do fog, não até a render distance.
- **Frustum:** só uma bbox fixa por seção, a partir do centro. Um anel 3×3×3 em volta da
  câmera usa um frustum mais folgado, para modelos que saem dos 16³.
- **Câmera acima ou abaixo do mundo:** a camada do topo ou da base é semeada em espiral de
  diamante, um anel por troca de fila, sem ordenação.
- **Câmera numa seção inexistente:** usa `RemovableMultiForest` (árvore de bits das seções
  renderizáveis) e percorre por distância e frustum, sem oclusão.

### 1.2 Agendamento de builds (`RenderSectionManager.java`, `compile/estimation/*`)
- Há 4 filas. `ZERO_FRAME_DEFER` bloqueia o quadro atual. `ONE_FRAME_DEFER` é esperada
  no quadro seguinte. Depois vêm `ALWAYS_DEFER` e `INITIAL_BUILD`. O modo de adiamento
  é configurável.
- Três estimadores online:
  - `JobDurationEstimator`: regressão linear 2D por tipo de tarefa (esforço → ns), com
    decaimento exponencial de 0,05 e estimativa inicial de 5 ms.
  - `MeshTaskSizeEstimator`: usa o último tamanho real da seção ou a média por categoria
    (acima ou abaixo do nível do mar).
  - `UploadDurationEstimator`: linear de bytes para ns, inicial de 100 µs.
- Orçamento de CPU por quadro = `threads × frameMédio − soma das durações na fila`.
- Orçamento de upload = `max(10% do frame médio, 2 ms)` em tempo e `≤ 80%` do staging
  buffer em bytes.
- **Apresentação imediata:** um resultado bloqueante, ou de uma seção a menos de 16
  blocos, ou a menos de 64 blocos e visível (ou vizinha de visível), entra na render list
  no mesmo quadro (`visitWithFlags`) sem esperar nova travessia. Isso evita buracos ao
  quebrar blocos e flicker com pistões.
- `filterChunkBuildResults` descarta saídas obsoletas
  (`submitTime < lastUploadFrame`) e duplicadas, ficando com a mais nova de cada seção.
- **Threads de build:** `clamp(max(N/3, N−6), 1, 10)`, com prioridade `NORM−2`. A thread
  principal rouba o job bloqueante (`tryStealTask`) em vez de ficar parada esperando.

### 1.3 Meshing (`compile/tasks/ChunkBuilderMeshingTask.java`, `compile/pipeline/*`)
- Percorre y → z → x e pula ar sem BE. Blocos sólidos (`isSolidRender`) entram no
  `VisGraph`. O cancelamento é checado a cada camada Y.
- `BlockOcclusionCache.shouldDrawSide` segue esta ordem:
  1. `skipRendering` ou `shouldSkipRender` (NeoForge);
  2. `!canOcclude`;
  3. shape própria vazia;
  4. shape vizinha vazia;
  5. ambas `Shapes.block()`;
  6. caso contrário, `joinIsNotEmpty` com cache LRU de 512 pares (hash de identidade).
- Fluido: oclusão pelo próprio bloco (waterlogged) e pelo vizinho. A face UP nunca é
  oclusa por shape.
- `ClonedChunkSection`: clona os `PalettedContainer` de blocos e biomas, copia os BEs e
  **referencia** o `DataLayer` de luz (não copia). Usa um cache LRU de 512 seções que
  expira em 5 s e é invalidado quando um bloco muda.
- **Slice reordering:** na hora do build, grava UNASSIGNED, depois as faces visíveis
  naquele momento e por último as invisíveis, e guarda a ordem em `facingList`. As faces
  visíveis ficam contíguas e viram um só comando de draw.
- Cor de bioma (`LevelColorCache`): por fatia Y, calcula a cor em grade (16+2·(2+raio))²
  e aplica `BoxBlur` separável. Isso substitui amostrar N×N vizinhos por bloco.
- Específico do NeoForge:
  - `MultiPartBakedModel.getQuads` com cache `BlockState → BakedModel[]` (StampedLock) e
    `canSkipRenderTypeCheck`;
  - `WeightedBakedModel` sem alocação;
  - `Biome.getGrassColor/getFoliageColor` cacheados.

### 1.4 Formato e GPU (`vertex/format/impl/CompactChunkVertex.java`, `region/*`, `gl/arena/*`)
- **Vértice de 20 B:**
  - posição 3×20 bits (origem 8, alcance 32, então vai de −8 a +24 blocos);
  - cor RGBA já multiplicada pelo AO;
  - UV 2×15 bits mais 1 bit de sinal de bias para o centróide do quad (o shader desfaz
    com epsilon mínimo, sem texture bleeding);
  - luz 2×8 bits com clamp [8,248], material 8 bits e índice da seção na região 8 bits.
- **Regiões de 8×4×8 = 256 seções.** Cada região tem uma arena de geometria e uma de
  índices (`GlBufferArena`): lista ligada de segmentos com best-fit e merge ao liberar.
  O resize compacta com `copyBufferSubData`. Há um pool global de 8 buffers livres,
  reaproveitados se forem até 1,4× o pedido.
- Staging persistente mapeado (`PERSISTENT|CLIENT_STORAGE|MAP_WRITE`, flush explícito),
  com regiões protegidas por fences.
- **Draw:** um `multiDrawElementsBaseVertex` por região e por passe. O batch de comandos
  fica **em cache por região** (`isFilled`) até a lista mudar.
- **Face culling por seção** (`getVisibleFaces`): sem branches, com margem de 3 blocos,
  pula as slices ±X/±Y/±Z que estão de costas. Os índices de quads vêm de um índice
  compartilhado global (opaco). O translúcido usa índice local ordenado.

### 1.5 Translucência (`translucent_sorting/*`)
- GFNI: o movimento da câmera que cruza planos de face (por normal, em árvores de
  intervalo) dispara reordenação só das seções afetadas.
- Tipos de dado: NONE, STATIC, DYNAMIC (topo ou BSP). Seções a menos de 25 blocos têm
  prioridade.

### 1.6 Fora do terreno (`mixin/features/*`, `mixin/core/*`)
- **Animações sob demanda:** `SpriteContents.Ticker.tickAndUpload` só sobe sprites
  marcados como ativos. São marcados quando uma seção visível usa o sprite, por
  `getSprite`, pela GUI ou por partículas. Os inativos só avançam o contador.
- **Culling de entidades:** a AABB vira as seções que ela cobre, e a entidade é cortada se
  nenhuma estiver visível no grafo. Exceções: entidades brilhando, com nametag ou de
  volume grande.
- `ModelPart.Cube.compile` grava o cuboide direto (`EntityVertex`).
  `ModelPart.translateAndRotate` tem atalhos para zero e usa `rotateZYX`.
- `PoseStack` reaproveita `Pose` num pool em push e pop.
- `SingleQuadParticle` usa os vetores left/up da câmera, sem quaternion.
- `BufferBuilder.push`: faz memcpy em bloco quando o formato é igual e usa serializador
  gerado quando é diferente. `VertexSorting` também foi reescrito.
- Mipmap ponderado por alpha em espaço linear. Também reescreve nuvens, céu, fog,
  glifos e outlines.

## 2. Embeddium 1.0.15 (fork do Sodium 0.5.8)
- **Render pass optimization** (ligado por padrão, desligado com shaders). Ao carregar,
  cada sprite é classificado como OPAQUE, TRANSPARENT (alpha só 0 ou 255) ou
  TRANSLUCENT:
  - quad TRANSLUCENT cujo sprite só tem alpha binário vai para CUTOUT_MIPPED;
  - quad CUTOUT com sprite opaco vai para SOLID.

  Só se aplica se a lista de quads do modelo não piora a ordem dos níveis. Resultado:
  menos geometria translúcida, menos sort e blend, menos `discard`.
- `remove_streams`: `HierarchicalModel.getAnyDescendantWithName` passa a usar um mapa em
  cache (o vanilla cria uma `Stream` por entidade por quadro). A lista de partes e o
  `Optional` também ficam em cache.
- `TranslucentQuadAnalyzer` só ordena dinamicamente quando há normais distintas.
  `ForgeLightPipeline` dá compat com a luz do NeoForge. Inclui workarounds para driver
  NVIDIA.

## 3. Iris 1.21.1
- **Frustum de sombra apertado** (`shadows/frustum/advanced/AdvancedShadowCullingFrustum`,
  baseado em L. Spiro). Usa os planos do frustum da câmera voltados para a luz mais
  planos de aresta extrudados na direção da luz, até 13 planos. Só passam os objetos que
  podem projetar sombra no que a câmera vê.
  - `BoxCuller` limita pela `shadowDistance × renderMul` do pack.
  - Distância 0 usa `CullEverything`. Distância ≥ render distance usa `NonCulling`.
  - Entidades têm frustum próprio com `entityShadowDistanceMul`.
- **Sombra integrada ao Sodium** (`MixinRenderSectionManagerShadow`):
  - render lists e task lists separadas;
  - cada região troca o cache de batches entre regular e sombra;
  - a lista de sombra só é recalculada quando a câmera muda;
  - oclusão desligada na sombra;
  - `disableCull` para não vazar luz.
- Evita regenerar nuvens a cada quadro no shadow pass, o que custava até 10% do quadro.
- **Vértice sob medida para o pack** (`FormatAnalyzer`): parte dos 20 B do COMPACT e soma
  4 B para cada atributo usado (blockId, normal, midUV, midBlock), chegando no máximo a
  36 B.
- **Uniforms:** frequências ONCE, PER_TICK, PER_FRAME e CUSTOM. Cada uniform guarda o
  último valor e só envia quando muda.
- **Batched entity rendering** (`FullyBufferedMultiBufferSource`):
  - 32 `SegmentedBufferBuilder` com afinidade LRU de RenderType para buffer;
  - acumula todas as entidades do quadro e desenha agrupado por RenderType, numa ordem
    resolvida por um grafo de translucência;
  - `setupRenderState` roda uma vez por tipo;
  - opacos e translúcidos são desenhados separados.

## 4. ImmediatelyFast (1.21.1)
- `BatchableBufferSource`: guarda os buffers pendentes de cada RenderType (alocadores vêm
  de um pool) e adia o desenho até `draw()`. Ordena opacos antes dos translúcidos
  (+1e8), com exceções para camadas sobrepostas (cavalo, lobo, aldeão, armor trims,
  texto). Resultado: um setup de estado por tipo por lote.
- **HUD batching:**
  - cada camada do `LayeredDrawer` termina com `context.draw()`;
  - itens de GUI entram no lote com o `LightingState` capturado num `WrappedRenderLayer`;
  - `gui_overlay` é fundido com `gui`;
  - telas de inventário são desenhadas em lote do fundo até `drawForeground`;
  - quando algum mod chama `RenderSystem` direto, força o flush salvando e restaurando o
    `RenderSystemState`.
- `fast_buffer_upload`: o `VertexBuffer` usa `glBufferSubData` quando cabe no storage
  atual, em vez de realocar a cada quadro.
- Atlas de glifos passa de 256 para 2048. O `Drawer` de texto guarda o último
  RenderType, VertexConsumer e FontStorage (sem `getBuffer` por glifo).
- **Mapas:** 128² empacotados em atlas de 4096 (1024 por atlas), uma textura para todos.
  **Placas:** o texto é renderizado uma vez num framebuffer-atlas e reaproveitado, com
  cache de 5 s.
- Opção experimental: `glGetError` devolve sempre NO_ERROR.

## 5. EntityCulling (tr7zw)
- Roda numa thread própria: dorme 10 ms, faz `park` se a câmera não mudou e lê listas
  copiadas, tolerando CME e NPE sem lock.
- Expande cada AABB em 0,5 e em velocidade×5 (limitado a 10 blocos).
  - Só testa os voxels das faces voltadas para a câmera.
  - Usa até 14 pontos-alvo por voxel.
  - Faz raycast DDA na grade usando `isOpaqueFullCube`.
  - Mantém um cache por voxel (0 desconhecido, 1 visível, 2 oculto) zerado a cada
    passada. `allowWallClipping` deixa o raio sair de dentro de uma parede.
- Limites: 128 blocos para entidades, 64 para BEs, hitbox de no máximo 50. Ficam sempre
  visíveis: entidades brilhando, com nametag ou na whitelist.
- **Tick culling:** `ClientLevel.tickNonPassenger` é cancelado para entidades ocultas ou
  fora da câmera, mantendo só um `basicTick`. Exceções: jogador, câmera,
  passageiros e veículos, minecarts, whitelist e uma caixa em volta do jogador.
- O Sodium acusa explicitamente o EntityCulling de corromper a iteração de BEs. Mexer
  em coleções do mundo fora da thread principal é arriscado.

## 6. MoreCulling (1.21.1)
- Substitui `shouldRenderFace`. Permite culling entre blocos não oclusores quando o
  **modelo** é opaco naquela face. Para isso, varre os quads de cada face, testa
  translucência pelos limites UV no sprite sem mipmap e guarda as faces vazias e a cull
  shape do modelo. Usa o `OCCLUSION_CACHE` vanilla (2048).
- Dá cull shapes a tochas, end rod, velas, fogueira e para-raios. O JSON de modelo
  aceita `cullshapes`.
- **Folhas**, por modo:

  | Modo | Quando a face é cortada |
  | --- | --- |
  | FAST | folha vizinha cercada |
  | CHECK | interna, cercada nas 6 faces |
  | GAP / DEPTH | N folhas em sequência |
  | RANDOM | 1 em N, ao acaso |

- **Item frames:**
  - o fundo some quando há um bloco cheio atrás;
  - o mapa só aparece do lado da frente;
  - o item no frame só desenha as faces voltadas para a câmera;
  - mesma lógica nas pinturas;
  - o texto da placa some quando visto de trás.
- Feixe do beacon e do end gateway testados contra o frustum. **Chuva e neve:** colunas
  fora do frustum são puladas (AABB até o heightmap).

## 7. ModernFix 5.26.1
- **Em jogo:**
  - `SectionCompiler` troca `BlockPos.betweenClosed` (iterador Guava) por um iterador
    dedicado;
  - item `SimpleBakedModel` na GUI só desenha os quads da face voltada para a câmera;
  - servidor integrado e ForkJoin com prioridade 4 (`thread_priorities`);
  - servidor integrado faz `parkNanos` até o próximo tick em vez de spin
    (`fix_loop_spin_waiting`);
  - `Bat.isHalloween` e `ChunkAccess.getAllReferences` sem alocação;
  - cache de temperatura de bioma removido.
- **Carregamento e memória:**
  - modelos dinâmicos (assados sob demanda, `SoftReference` no BlockState, cache de 1000
    entradas por 3 min);
  - stitcher STB com 100 sprites ou mais;
  - deduplicação de Selector, MultiVariant e Property;
  - `compact_bit_storage`, DFU dinâmico e árvore de busca preguiçosa.

## 8. FerriteCore (1.21.1): memória, menos GC
1. Lambda do `KeyValueCondition` captura o valor desembrulhado, não o `Optional`.
2. **FastMap:** vizinhos de estado ficam num array multidimensional por bloco. O
   `BinaryFastMapKey` guarda cada propriedade como um campo de bits, então trocar um valor
   é aplicar uma máscara (cerca de 600 MB economizados).
3. Propriedades num `ImmutableMap` próprio baseado no FastMap.
4. Predicados de multipart em cache.
5. `ModelResourceLocation` sem split. Variant deduplicado.
6. Instâncias de multipart deduplicadas (200 mil viram 1,5 mil).
7. Cache de shapes do BlockState canônico.
8. `int[]` dos BakedQuads deduplicado.
9. `ThreadingDetector` vira um campo leve.

## 9. Lithium 0.15.4 (149 mixins, simulação)
No singleplayer o servidor integrado divide a CPU com o render. Os mixins que mais pesam:
- **Block entities:** sleeping de fornalha, funil, brewing, fogueira, crafter e shulker;
  funil com cache e notificações.
- **Colisões:** de entidades e de VoxelShape (formas especializadas cuboide ou vazia,
  arrays pré-computados, merge rápido).
- **IA:** busca de POI, sensores inúteis desligados, streams trocados por loops.
- **Chunks e blocos:** `chunk.palette`, `no_locking` e `no_validation`;
  `world.inline_block_access` (método pequeno para o JIT inlinar, atalho `hasOnlyAir`);
  heightmap combinado.
- **Agendamento e outros:** `tick_scheduler` com ticks empacotados; game events sob
  demanda; fastutil e menos alocação.

Padrão recorrente: trocar polling por notificação (block tracking por seção, entity
movement tracking).

## 10. Moonrise (1.21.1)
- Sistema de chunks reescrito com thread pool priorizado.
- **Starlight** como motor de luz: luz atualiza mais rápido, então as seções são
  reconstruídas com menos atraso.
- Também otimiza colisões, entity tracker, `fast_palette` e `getblock`.
- Muda o executor de compilação de seções vanilla (`SectionRenderDispatcher`) para o pool
  próprio.
- `VisibilityGraph` reescrita: bitset `long[64]`, BFS com fila de `int` (12 bits de índice
  e 6 de direção) e tabelas pré-computadas das faces de borda.
- Incompatível com C2ME. Desliga sozinho as partes conflitantes de Lithium e FerriteCore.

## 11. BadOptimizations (1.21.1)
- **Lightmap só quando sujo.** Recalcula quando passa o tempo configurado, ou mudam
  gamma, dimensão, visão noturna (incluindo o flicker do fim), darkness, conduit,
  skyDarkness ou a transição debaixo d'água. O vanilla recalcula e sobe a lightmap todo
  quadro.
- **Cor do céu em cache.** Só recalcula se o tick mudou e o bioma nas pontas do box mudou,
  ou se passou o tempo configurado. O vanilla faz amostragem gaussiana 6×6×6 todo quadro.
- `renderSky` reaproveita `getTimeOfDay`, que o vanilla chama 3 vezes.
- `ParticleEngine.render` e `ToastComponent` saem cedo quando estão vazios.
- O renderer fica num campo do `EntityType` ou `BlockEntityType` (sem `HashMap.get` por
  entidade por quadro).

---

## Cruzamento com o Direct (estado em d9b7e70)

O que o Direct já tem e foi conferido no código:
- vértice de terreno de 16 B (`TerrainBufferPacker.OUTPUT_VERTEX_SIZE`);
- `ExecuteIndirect` (`dx12_gl_interop.cpp`);
- dedup de multipart (`optimization/MultipartDeduplication`);
- prioridade de threads (`optimization/ThreadPriorities`, `UtilExecutorMixin`,
  `IntegratedServerMixin`);
- cache de BlockState (`BlockStateCacheMixin`);
- temperatura de bioma (`BiomeTemperatureMixin`);
- captura da lightmap (`LightTextureMixin`).

A visibilidade continua sendo o `visibleSections` vanilla (`LevelRendererMixin`), e o
meshing continua sendo o `SectionCompiler` vanilla.

Técnicas que o Direct ainda **não** tem:

| Técnica | Origem | Custo que ataca | Observação |
| --- | --- | --- | --- |
| Animar só sprites visíveis | Sodium | upload de atlas por tick | **feito**: `sodium.animate_visible_textures` ([otimizacoes-cpu-render.md](otimizacoes-cpu-render.md)) |
| Lightmap só quando sujo | BadOptimizations | cálculo e upload 16×16 por quadro | o Direct já intercepta `LightTexture`, ponto natural |
| Cor do céu em cache | BadOptimizations | amostragem gaussiana de bioma por quadro | barato, client-side |
| Face culling por seção com reordenação de slices | Sodium | vértices de faces de costas e número de draws | **já existia** desde a 1.7.4 no backend DX12 ([culling-faces-1.7.4.md](culling-faces-1.7.4.md)); esta linha estava errada |
| Renderizador de chunks próprio sem shaders (vértice compacto, grupos por face, multi-draw) | Sodium | um draw, VAO e uniforme por seção; 32 bytes por vértice | **feito**: `direct.gl_terrain`, com o DX12 em espera quando nenhum pack o usa ([terreno-gl.md](terreno-gl.md)) |
| Máscara de ângulo e fog occlusion na BFS | Sodium | seções atrás de terreno ou além do fog | exige grafo próprio no lugar do vanilla |
| Apresentação imediata de rebuilds próximos | Sodium | buracos e flicker ao editar blocos | política de upload |
| Estimadores de duração e tamanho para orçar builds e uploads | Sodium | stutter de upload | o `PendingUploadQueue` atual usa orçamento fixo |
| Rebaixar passe pelo alpha real do sprite | Embeddium | geometria translúcida e `discard` | desligar com shaderpack, como o Embeddium faz |
| Vértice sob medida para o pack | Iris | banda de VRAM | relevante para Lus/Solaris: só atributos usados |
| Frustum de sombra apertado (L. Spiro) e listas de sombra em cache | Iris | casters inúteis no shadow pass | sem baixar qualidade ou preset do pack para ganhar FPS |
| Uniforms só quando mudam | Iris | escrita de constant buffer | — |
| Batching de entidades e HUD por RenderType | Iris, ImmediatelyFast | trocas de estado e draws pequenos | no DX12 total, reduz PSO e root changes |
| Atlas de glifos maior, mapas em atlas, texto de placa em cache | ImmediatelyFast | texturas trocadas e flush de texto | — |
| Culling de entidades por seções visíveis (barato) ou raycast em thread (preciso) | Sodium, EntityCulling | entidades e BEs ocultos | **feito** o barato: `sodium.entity_culling`; o raycast em thread é arriscado com BEs (aviso do Sodium) |
| Culling de folhas, item frames, beacon e chuva | MoreCulling | geometria e BEs | as opções de folhas mudam o visual, então devem ser opcionais |
| Lookup de renderer num campo do tipo | BadOptimizations | `HashMap.get` por entidade | trivial |

Itens marcados como feitos estão em [otimizacoes-cpu-render.md](otimizacoes-cpu-render.md), junto com o atalho de faces sólidas (Sodium `BlockOcclusionCache`), os itens planos na GUI (ModernFix) e o cache de partes de modelos (Embeddium). Os demais não foram implementados. Cada item precisa de benchmark no harness de
comparação com Sodium (docs/comparacao-sodium-iris.md) antes de qualquer afirmação de ganho.
