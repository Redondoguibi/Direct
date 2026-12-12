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

## O que o perfil mostrou e ficou para depois

- **GL parado.** Juntar as passadas pela lista de seções visíveis numa só e guardar as listas entre quadros iguais cortaria ~40% do Java da render thread. Mas a cena é limitada pela GPU: só vale em CPUs mais fracas ou com a GPU folgada.
- **`idleFrame` do DX12 ocioso.** No GL do modo padrão (só DX12 sem pack), o backend ainda envia por quadro os uploads espelhados. Foi 14% do tempo nativo da render thread no GL parado e 3% nas entidades. Adiar o espelho até o DX12 ser pedido exige ressincronizar texturas e malhas.
- **Itens nas molduras.** `putBulkData` do NeoForge aloca dois arrays, um `MemoryStack` e uma view de buffer por quad. Uma versão direta tiraria parte dos 22% de `putBulkData`, mas o grosso é o próprio `addVertex`.
- **`glBufferData` (20% do nativo nas entidades).** Os buffers imediatos são reenviados a cada desenho. Staging persistente é D04.
- **Servidor:**
  - colisão com blocos (10% do tick): o caminho rápido do Lithium para caixas alinhadas;
  - POI dos aldeões (5%);
  - pulo longo das cabras (10%, `WeightedRandom.getTotalWeight` recalculado por candidato).
- **Exploração.** Os workers passam 70% na geração de mundo, e o meshing são 18%. Ganho real aqui é Noisium/C2ME (D15), com cuidado para não mudar o mundo gerado.
