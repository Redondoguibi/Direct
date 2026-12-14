# Perfil no jogo e otimizações de CPU: entidades, translúcidos e servidor (12/12/2026)

Pedido: "Faça meu mod otimizar mais FPS e cálculos internos." Base: `38c7331` (PR #3, 1.9.9). Máquina de sempre: UHD 630, 1920×1080 com a janela oculta, distância 12.

## Resposta curta

- **Antes de mexer, medi onde o tempo vai**, com um perfil JFR em seis cenas e o contador de uso da GPU do Windows:
  - cena GL parada;
  - Só DX12 + Lus;
  - entidades;
  - 360 mobs com IA;
  - exploração GL e exploração Só DX12.
- **Só onde a CPU limita um ganho de CPU vira FPS.**
  - O GL parado usa a GPU a 89–99%, e o Só DX12 + Lus é limitado pela GPU (D02).
  - Na cena de entidades a GPU fica em ~58%: ela é limitada pela CPU.
  - No servidor integrado, o que conta é o MSPT.
- **Quatro otimizações novas.** Todas são exatas, com o mesmo resultado do vanilla bit a bit, e têm chave `-Ddirect.opt.<chave>=false` para A/B:
  1. `direct.radix_quad_sort`: ordenação dos quads translúcidos por radix sort, com a ordem exata do merge sort do vanilla.
  2. `direct.model_cube_corners`: cubos de modelo de entidade transformam os 8 cantos, não os 24 vértices.
  3. `immediatelyfast.sampler_locations`: o shader usa as localizações de sampler guardadas no link, sem perguntar ao driver a cada aplicação.
  4. `lithium.entity_collisions`: mobs em movimento deixam de varrer as entidades vizinhas atrás de colisão "dura" (barco, shulker) quando não há nenhuma por perto.
- **Resultados:**
  - cena de entidades, limitada pela CPU: +2,9% de FPS e p95 0,8 ms menor, na média de duas rodadas A/B/B/A;
  - fazenda de mobs apertada: MSPT 9% menor (item 4);
  - 360 mobs soltos: empate dentro da variação, embora o perfil mostre que a varredura sumiu;
  - nas cenas limitadas pela GPU (GL parado, Só DX12 + Lus), nada muda.

  Detalhes e tabelas abaixo.
- **14/12: quinta otimização, `direct.dx12_unused_gl`.** No Só DX12 + Lus com a cena de entidades a GPU fica em 78% e o perfil mostrou ~40% do tempo nativo da render thread em chamadas GL que não servem para nada enquanto o DX12 apresenta: os desenhos do GL já são cancelados, mas o programa, os uniforms, os filtros e os buffers imediatos continuavam indo ao driver. A chave corta só essas chamadas.
  - Entidades, Só DX12 + Lus: B acima de A nas 12 execuções de três rodadas A/B/B/A (+14% a +27% por rodada; a CPU do quadro cai 4–8 ms);
  - vista parada com Lus (limitada pela GPU): empate (96,6 contra 96,9 FPS);
  - imagem do DX12 com e sem a chave: diferença só nas animações, menor que entre duas execuções A.

## Como medi

- **Perfil.** `docs/bench/profile-case.ps1` roda o caso pelo `run-case.ps1` e liga o JFR com `jcmd <pid> JFR.start settings=profile duration=60s` depois da primeira janela.
  - Pela linha de comando do Java, o JFR nunca gravou arquivo neste harness. Pelo `jcmd`, grava.
  - O JFR amostra poucas threads por período: comparei distribuições dentro de uma thread, nunca contagens entre threads.
- **GPU.** Usei o contador `\GPU Engine(*engtype_3D)\Utilization Percentage` (soma), amostrado a cada 2 s na segunda janela.
- **MSPT.** O `benchfps` 1.2.0 grava, por janela, o tempo médio e o p95 do tick do servidor integrado (colunas `ticks`, `msptMean`, `msptP95`), medido entre `ServerTickEvent.Pre` e `Post`.
- **Cenas.** `docs/bench/scenes.py` monta numa cópia do mundo `bench`:
  - entidades: 80 armor stands com armadura encantada e nome, 80 mobs de 16 tipos, 240 molduras, 80 placas, 40 banners, baús, shulkers e cabeças;
  - 360 mobs com IA num cercado de 41×31;
  - a mesma tropa, invulnerável, num cercado de 20×15 (fazenda).
- **A/B.** Um jar só, alternando A, B, B, A com uma chave `-D`. FPS, p95, p99 e MSPT são a média das janelas 2 e 3.
- **Ruído.** O Roblox Studio estava aberto (0,3–0,9 núcleo).

## Onde vai o tempo

| Cena | FPS | Limite | Maior custo no perfil |
| --- | ---: | --- | --- |
| GL parado | 240–300 | GPU (89–99%) | Na render thread (Java), a lista de seções visíveis é percorrida 4–5 vezes por quadro: `collectOpaqueSections` 24%, translúcido/tripwire 7%, block entities ~15%, `compileSections` 6%. No tempo nativo: `glDrawElements` 28%, multi-draw do terreno 14%, `idleFrame` do DX12 ocioso 14% |
| Só DX12 + Lus | 81 | GPU | Igual a D02/D12: export da cena e blit do present |
| Entidades (lote ligado) | 56–63 | CPU (GPU 58%) | `BufferBuilder.addVertex` 34% da render thread: cubos de modelo 21%, itens das molduras (`putBulkData`) 22%. Ordenação translúcida 8%, texto 7%. No nativo: `glDrawElements` 32%, `glBufferData` 20%, `glGetUniformLocation` 4% |
| 360 mobs com IA (servidor) | — | MSPT | `Brain` 31%, movimento 24% (colisão com entidades 7%, com blocos 10%), POI dos aldeões 5%, pulo das cabras 10% |
| Exploração | 150–240 | CPU dos workers | Workers: geração de mundo 70%, meshing 18% |

## O que mudou

### 1. Ordenação translúcida por radix sort (`direct.radix_quad_sort`)

- **O caso.** Todo `VertexSorting.byDistance` do vanilla calcula a distância de cada quad e ordena os índices com `IntArrays.mergeSort` e um comparador `Floats.compare`. Isso vale para o lote de entidades translúcidas e para cada `endBatch` com tipo ordenado. Vale também para a camada translúcida das seções, na montagem e nas reordenações (threads de worker).
- **O que faz.** `QuadSorting.descending` produz a mesma permutação em tempo linear: radix sort LSD estável de 4 passes sobre uma chave inteira que segue a ordem total de `Float.compare` (−0,0 < 0,0; todo NaN igual e acima de tudo). Abaixo de 48 quads, usa ordenação por inserção estável.
- **Exato.** O vanilla é estável, e empates ficam na ordem dos índices nos dois.
- **Testes.** `QuadSortingTest`:
  - 3.000 entradas aleatórias contra o merge sort do vanilla, com empates, sinais, zeros, NaN, infinitos e bits quaisquer;
  - 300 rodadas contra `VertexSorting.byDistance` e `ORTHOGRAPHIC_Z`;
  - a ordem das chaves.
- **Como entra.** O mixin troca o retorno de `byDistance(DistanceFunction)`, a fábrica por onde passam as outras duas e as duas constantes.

### 2. Cubos de modelo com 8 cantos (`direct.model_cube_corners`)

- **O caso.** `ModelPart.Cube.compile` transforma a posição de cada vértice de cada face: 24 produtos de matriz para os 8 cantos de um cubo. As faces compartilham os próprios vetores de canto do cubo.
- **O que faz.** No primeiro uso, encontra os cantos distintos por identidade, transforma cada um uma vez por chamada e escreve os vértices na mesma ordem.
- **Exato.** As operações por valor são as mesmas (`pos / 16f`, depois `Matrix4f.transformPosition`). Posições, UVs e normais continuam sendo lidos do cubo a cada chamada.
- **Testes.** `ModelCubesTest` compara o fluxo de vértices bit a bit com o `compile` do vanilla em 2.000 cubos aleatórios (faces escolhidas, espelhados, com grow, escala negativa).
- **Quando fica desligado.** Com Sodium, Embeddium ou Rubidium (substituem o desenho de cubos) e com Entity Model Features (reconstrói partes em tempo de jogo).

### 3. Localização de samplers guardada (`immediatelyfast.sampler_locations`)

- **O caso.** `ShaderInstance.apply()` chama `glGetUniformLocation` para cada sampler a cada aplicação do shader. No entanto, `updateLocations()` já guardou essas localizações no link, na mesma ordem de `samplerNames`, e as localizações de um programa linkado não mudam.
- **O que faz.** Devolve a localização guardada no lugar da chamada ao driver.
- **Peso.** Era 4% do tempo nativo da render thread na cena de entidades e 1,8% no GL parado.
- **Compatibilidade.** O espelho DX12 (`ShaderInstanceShadowMixin`) lê só o `samplerMap`, sem as localizações.
- **Quando fica desligado.** Com ImmediatelyFast.

### 4. Colisão com entidades sem varrer mobs (`lithium.entity_collisions`)

- **O caso.** A cada tick, cada entidade que se move pede a `getEntityCollisions` as entidades que a caixa do movimento toca. O vanilla testa cada uma com `canBeCollidedWith()`, que `Entity` responde `false`. No 1.21.1, só barco e shulker o sobrescrevem, além de alguns mobs de mod. É a ideia do grupo `MINECART_BOAT_LIKE_COLLISION` do Lithium.
- **O que faz.** Cada `EntitySection` conta as entidades cuja classe sobrescreve o método. Quando nenhuma seção acessível do alcance da consulta tem uma, a resposta é a lista vazia que o vanilla montaria.
- **Exato:**
  - as seções olhadas são as mesmas da consulta do vanilla (mesma caixa, inflada em 1e-7);
  - entidades que sobrescrevem `canCollideWith` seguem o caminho do vanilla (barco e minecart também colidem com mobs empurráveis);
  - níveis com entidades de partes (dragão, mobs de mod com partes, que ficam fora das seções) também seguem o vanilla;
  - cobre `Entity.collide`, `noCollision` e `getCollisions`, que passam pelo mesmo método padrão de `CommonLevelAccessor`.
- **Testes.**
  - `EntityCollisionsTest`: quais classes contam;
  - alvos no bytecode: nenhum nível sobrescreve o método, e o vanilla infla a caixa e consulta `getEntities` uma vez.
- **Quando fica desligado.** Com Lithium, Canary ou Radium.

### 5. Chamadas GL que o Só DX12 não usa (`direct.dx12_unused_gl`, 14/12/2026)

Quando o DX12 desenha e mostra o quadro sozinho (Só DX12 com shader pack ou efeito DX12, `SKIP_GL && presenting()`), o Direct já cancela `VertexBuffer.draw`, `_clear` e os blits do GL. O resto do caminho do vanilla continuava falando com o driver GL, e nada disso chega à tela:

- `ShaderInstance.apply` e `clear` ligam e desligam o programa a cada desenho (`glUseProgram`, 19,9% do tempo nativo da render thread no perfil);
- os uniforms vão por `glUniform*` (~5%);
- os buffers imediatos do `BufferUploader` reenviam vértices e índices com `glBufferData` (6,4%);
- `AbstractTexture.setFilter`, chamado por todo render type, manda dois `glTexParameteri` (4,1%).

Com a chave ligada (padrão), essas chamadas não vão ao driver enquanto o DX12 apresenta:

- **Programa.** O `glUseProgram` de `apply` e o `glUseProgram(0)` de `clear` são pulados. O cache do vanilla (`lastProgramId`) é zerado antes do próximo `apply` se o GL voltar a desenhar.
- **Uniforms.** Só a chamada GL dentro de `uploadAsInteger`, `uploadAsFloat`, `uploadAsMatrix` e `Uniform.uploadInteger` é pulada. `Uniform.upload()` continua rodando, com os injetores do lote de entidades. O espelho do DX12 lê os valores dos buffers da CPU, como antes. O vanilla reenvia todos os uniforms a cada `apply`, então o GL os recebe de novo assim que voltar a desenhar.
- **Buffers.** Só o buffer imediato do formato (`VertexFormat.immediateDrawVertexBuffer`, que recebe upload antes de todo desenho) deixa de mandar o `glBufferData`. O espelho do DX12 copia do `MeshData` no começo do `upload`. Seções e buffers de outros mods, que recebem upload uma vez e desenham várias, continuam indo ao GL.
- **Filtros.** Só os dois `glTexParameteri` de dentro de `setFilter` são pulados. O espelho do DX12 continua vendo o parâmetro no começo de `_texParameter`. Como todo render type chama `setFilter` ao ser montado, o GL recebe os filtros de novo assim que voltar a desenhar; parâmetros postos em outros lugares (criação de textura) continuam indo.
- **Ficam como estão:** binds de textura e de unidade (os uploads de textura dependem deles e o cache do `GlStateManager` precisa bater com o GL), `glEnable`/`glDisable` e o resto do estado com cache.

O DX12 apresenta até o fim da sessão depois que algo pede o DX12 (`Dx12Shadow.afterDisplay`). Só uma falha do backend devolveria o desenho ao GL, e os pontos acima cobrem esse caso.

Testes: `OptimizationMixinTargetsTest.dx12UnusedGl` confere no bytecode do 1.21.1 cada chamada embrulhada (um `glUseProgram` em `apply` e um em `clear`, um `glBufferData` em cada upload, dois `_texParameter` em `setFilter`, um `glTexParameteri` em `_texParameter`) e os campos `lastProgramId` e `immediateDrawVertexBuffer`.

## Medições

### Cena de entidades, GL, lote de entidades ligado (`-Ddirect.opt.iris.batched_entities=true`)

Rodada 1: A = radix sort e cubos de 8 cantos desligados, B = ligados.
Rodada 2 (jar com as quatro): A = as quatro desligadas, B = ligadas.

| Rodada | Execução | FPS | p95 (ms) | p99 (ms) |
| --- | --- | ---: | ---: | ---: |
| 1 | 1 A | 63,2 | 18,57 | 22,13 |
| 1 | 2 B | 64,8 | 17,81 | 21,67 |
| 1 | 3 B | 65,6 | 17,58 | 20,00 |
| 1 | 4 A | 61,9 | 19,30 | 23,00 |
| 2 | 1 A | 64,1 | 18,17 | 21,49 |
| 2 | 2 B | 64,1 | 18,29 | 22,33 |
| 2 | 3 B | 65,7 | 17,47 | 20,23 |
| 2 | 4 A | 63,7 | 18,45 | 21,19 |

Média das oito execuções:
- **FPS:** A 63,2, B 65,1 (+2,9%);
- **p95:** A 18,6 ms, B 17,8 ms.

Nenhuma B ficou abaixo de uma A. Os samplers guardados não aparecem à parte: a rodada 2, com os quatro, não ganhou mais que a 1.


### Servidor integrado (MSPT, média e p95 do tick nas janelas 2 e 3)

A = `-Ddirect.opt.lithium.entity_collisions=false`, B = ligada.

| Cena | Execução | MSPT médio (ms) | MSPT p95 (ms) | FPS |
| --- | --- | ---: | ---: | ---: |
| Fazenda: 360 mobs invulneráveis em 20×15 | 1 A | 18,60 | 24,12 | 78,0 |
| | 2 B | 16,69 | 21,95 | 78,3 |
| | 3 B | 16,56 | 22,18 | 76,8 |
| | 4 A | 18,09 | 23,64 | 76,9 |
| 360 mobs soltos em 41×31 | 1 A | 9,34 | 12,83 | 129,7 |
| | 2 B | 9,25 | 13,31 | 127,7 |
| | 3 B | 9,53 | 13,63 | 127,2 |
| | 4 A | 9,22 | 12,78 | 127,8 |

- **Fazenda.** O MSPT cai 9% (18,3 → 16,6 ms em média) e o p95 cai ~1,8 ms.
- **Mobs soltos.** Empate dentro da variação, embora o perfil JFR de uma execução B mostre que a varredura sumiu: `getEntityCollisions` caiu de 7,3% do tick (perfil sem a chave, no começo da cena, com os mobs ainda juntos) para 1,3%, quase todo na contagem por seção.
- **Em geral.** O ganho aparece onde muitos mobs se encostam (fazendas, currais, aldeias cheias). Com eles espalhados, a varredura já era barata.
- **FPS.** Não muda: o servidor roda em outra thread e não limita o quadro aqui.

### Só DX12 + Lus: chamadas GL não usadas (`direct.dx12_unused_gl`, 14/12)

Mundo `bench`, Lus, flags do Só DX12 do harness (`-Ddirect.phase1.shadow=true -Ddirect.phase1.present=true -Ddirect.phase1.skipGl=true`). A = `-Ddirect.opt.direct.dx12_unused_gl=false`, B = ligada. Versão 1: programa em `apply`, uniforms e buffers imediatos. Versão 2: também o `glUseProgram(0)` de `clear` e os filtros de `setFilter`.

O Roblox Studio estava aberto e usou a GPU de forma variável. Registrei o uso da GPU por processo a cada 10 s nas rodadas da versão 2 (`docs/bench/gpulog.ps1`). "CPU do quadro" é o "rest of CPU" do log `Direct DX12 backend timing`.

| Cena | Rodada | Execução | FPS | p95 (ms) | p99 (ms) | CPU do quadro (ms) |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| Entidades | 1 (v1) | 1 A | 33,9 | 34,49 | 39,04 | 29,39 |
| | | 2 B | 38,9 | 30,27 | 35,00 | 25,60 |
| | | 3 B | 39,5 | 29,69 | 35,25 | 25,15 |
| | | 4 A | 27,6 | 51,89 | 63,27 | 36,55 |
| | 2 (v1) | 1 B | 35,4 | 34,79 | 41,55 | 28,15 |
| | | 2 A | 26,1 | 53,08 | 69,22 | 36,99 |
| | | 3 A | 29,3 | 42,39 | 52,43 | 33,99 |
| | | 4 B | 33,8 | 38,32 | 45,94 | 29,59 |
| | 3 (v2) | 1 A | 23,0 | 55,68 | 68,59 | 42,94 |
| | | 2 B | 27,0 | 48,85 | 56,39 | 36,81 |
| | | 3 B | 26,2 | 51,96 | 63,03 | 37,28 |
| | | 4 A | 23,8 | 54,44 | 62,68 | 41,22 |
| Vista parada | v1 | 1 A | 86,5 | 16,44 | 18,08 | 4,52 |
| | | 2 B | 81,9 | 17,42 | 19,44 | 4,53 |
| | | 3 B | 81,7 | 17,53 | 19,65 | 4,56 |
| | | 4 A | 85,5 | 16,64 | 18,71 | 4,50 |
| | v2 | 1 B | 96,6 | 12,34 | 13,30 | 3,68 |
| | | 2 A | 96,9 | 12,37 | 13,21 | 3,88 |
| | | 3 A | 80,5 | 17,63 | 19,97 | 4,94 |
| | | 4 B | 49,3 | 37,29 | 42,48 | 7,23 |

- **Entidades (limitada pela CPU).** Nas três rodadas, toda B ficou acima de toda A da mesma rodada. Média por rodada: +27% na 1 (com a A 4 perturbada; contra a A 1 só, +16%), +25% na 2, +14% na 3. A CPU do quadro cai 4–8 ms. A rodada 3 rodou com o Roblox Studio usando 50–85% da GPU, por isso os números absolutos são menores.
- **Vista parada (limitada pela GPU).** Na rodada v1, B ficou 5% abaixo, com a GPU mais lenta nas duas B (quadro de GPU 11,5 → 12,1 ms) e a CPU igual. O Studio usava ~19% da GPU naquela hora. Na v2, em ordem B/A/A/B, as duas primeiras, sem o Studio na GPU, empatam (96,6 contra 96,9). A partir das 12h07 o Studio passou a usar até 71% da GPU, e as duas últimas caíram para 80,5 e 49,3. Leio como empate: a chave não mexe em nada da GPU.
- **v1 contra v2.** Com esse ruído, não dá para separar o ganho do `glUseProgram(0)` e dos filtros.
- **Imagem.** Com o `benchfps` 1.2.1 (`-Dbenchfps.screenshots=25,30,35,40`), capturei o alvo principal pelo DX12 (`Dx12Shadow.readback`, o que o DXGI mostra) aos 25, 30, 35 e 40 s, com a chave desligada, com a v1 e com a v2. A diferença média é 0,6/255 (0,5–0,6% dos pixels acima de 24) entre A e v1, e 1,2–1,3/255 (1,4%) entre A e v2. Entre duas execuções A ela é 1,1/255 (1,3%). Nas três comparações, os pixels que mudam são os creepers carregados, o fogo dos blazes, os banners e os itens girando nas molduras.

## O que o perfil mostrou e ficou para depois

- **GL parado.** Juntar as passadas pela lista de seções visíveis numa só e guardar as listas entre quadros iguais cortaria ~40% do Java da render thread. Mas a cena é limitada pela GPU: só vale em CPUs mais fracas ou com a GPU folgada.
- **`idleFrame` do DX12 ocioso.** No GL do modo padrão (só DX12 sem pack), o backend ainda envia por quadro os uploads espelhados. Foi 14% do tempo nativo da render thread no GL parado e 3% nas entidades. Adiar o espelho até o DX12 ser pedido exige ressincronizar texturas e malhas.
- **Itens nas molduras.** `putBulkData` do NeoForge aloca dois arrays, um `MemoryStack` e uma view de buffer por quad. Uma versão direta tiraria parte dos 22% de `putBulkData`, mas o grosso é o próprio `addVertex`.
- **`glBufferData` (20% do nativo nas entidades).** Os buffers imediatos são reenviados a cada desenho. Staging persistente é D04. No Só DX12 enquanto o DX12 apresenta, o item 5 já corta esse envio.
- **Servidor:**
  - colisão com blocos (10% do tick): o caminho rápido do Lithium para caixas alinhadas;
  - POI dos aldeões (5%);
  - pulo longo das cabras (10%, `WeightedRandom.getTotalWeight` recalculado por candidato).
- **Exploração.** Os workers passam 70% na geração de mundo, e o meshing são 18%. Ganho real aqui é Noisium/C2ME (D15), com cuidado para não mudar o mundo gerado.
