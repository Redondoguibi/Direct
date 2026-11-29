# Otimizações de CPU no render (pesquisa de 23/11/2026)

Seis otimizações novas, tiradas de [pesquisa-mods-otimizacao-1.21.1-neoforge.md](pesquisa-mods-otimizacao-1.21.1-neoforge.md).
Elas foram reimplementadas sobre o código vanilla 1.21.1 / NeoForge 21.1.265 e não copiam código dos mods de origem.

O sistema é o mesmo da 1.7.4: `config/direct-optimizations.properties`, um mixin config com `required: false`, e
cada opção é pulada sozinha quando o mod que a originou está instalado. Agora também existe uma lista de mods
**incompatíveis** (`conflictsWith`), em que a opção fica desligada com o motivo "incompatible with installed mod".
Um mixin auxiliar pode pertencer a mais de uma opção: ele aplica se qualquer uma delas estiver ligada.

Todas funcionam com o terreno do Direct ligado ou desligado. Nenhuma mexe em shader, preset ou resolução.

Depois deste trabalho veio a sétima opção do mesmo sistema, `direct.gl_terrain`: o terreno OpenGL compacto, usado
sempre que o terreno DX12 não está em uso. Ela é descrita em [terreno-gl.md](terreno-gl.md).

| Chave | Origem | Pulada se instalado | Desligada se instalado |
| --- | --- | --- | --- |
| `sodium.entity_culling` | Sodium `SodiumWorldRenderer.isEntityVisible` | sodium, embeddium, rubidium | — |
| `sodium.solid_neighbour_faces` | Sodium `BlockOcclusionCache` | moreculling | — |
| `modernfix.flat_gui_items` | ModernFix `perf.faster_item_rendering` | modernfix | — |
| `embeddium.model_part_lookups` | Embeddium `features.render.entity.remove_streams` | embeddium | entity_model_features |
| `sodium.animate_visible_textures` | Sodium `features.textures.animations.tracking` | sodium, embeddium, rubidium | flywheel |
| `sodium.angle_occlusion` | Sodium `OcclusionCuller.getAngleVisibilityMask` | sodium, embeddium, rubidium | — |

## O que cada uma faz

### Culling de entidades por seção visível
O vanilla só testa entidades contra o frustum. Uma entidade atrás de um morro ou dentro de uma caverna é
desenhada inteira mesmo assim.

Agora, no laço de entidades do `renderLevel`, uma entidade que já passou no frustum é pulada quando nenhuma seção
tocada pela caixa dela (inflada em 0,5) está em `visibleSections`. Essa lista é o resultado do grafo de oclusão do
próprio vanilla, e os blocos de entidade dessas seções já são escondidos por ela. Cada seção recebe um carimbo
com o número do quadro, escrito uma vez por quadro e só quando há entidade para testar. A consulta segue o caminho
de `isSectionCompiled`, pela `ViewArea`, e confere a origem porque a área "dá a volta".

Ficam sempre visíveis:
- entidades brilhando, com contorno, com nome visível (jogadores sempre), amarradas por coleira, com `noCulling`;
- anzóis de pesca, cuja linha termina na mão;
- caixas enormes, com NaN ou fora da altura do mundo;
- seções que a `ViewArea` não resolve;
- **qualquer renderer que sobrescreve `shouldRender`**, detectado por reflexão uma vez por classe. Isso cobre o
  raio do guardião, o feixe do cristal do End, o shulker e efeitos de mods, porque nesses casos a visibilidade não
  é descrita pela caixa.

Só o teste da câmera principal muda. Passes de sombra, outras câmeras e mods que chamam o dispatcher continuam
com a regra vanilla.

### Faces contra cubo sólido no meshing
`Block.shouldRenderFace` é chamado para cada face com cullface de cada bloco em cada rebuild de seção. A cada
chamada, o vanilla aloca uma `BlockStatePairKey`, consulta um `ThreadLocal`, calcula o hash e reorganiza o LRU de
2048 entradas.

O caso mais comum, vizinho sólido e cheio, agora é respondido antes da alocação: a face fica escondida se a
forma própria não for vazia. O atalho entra exatamente onde o vanilla criaria a chave, depois de
`skipRendering`, de `hidesNeighborFace` do NeoForge e do `canOcclude`. O resultado é idêntico ao vanilla em
todos os casos. `isSolidRender` lê o cache do estado, que é um campo.

### Itens planos em inventários
Um item gerado (`item/generated`) é visto de frente numa projeção ortográfica dentro da GUI. Cada borda de pixel
transparente vira um quad perpendicular à tela, de área zero, que não produz nenhum pixel. Esses quads são a
maior parte da malha do item.

Com `SimpleBakedModel`, transform de GUI nulo, fora do render do mundo, projeção ortográfica e pose/modelview sem
rotação (com o +Z do modelo apontando para a tela), o item envia só os quads que têm área vista de frente. Frente
e verso continuam, então culling e translucência não mudam. A lista fica em cache no próprio modelo, que é
recriado no reload de recursos.

O ModernFix desenha só a face SOUTH. Aqui o critério é a normal geométrica, para não perder faces giradas de
modelos 3D com transform nulo.

### Busca de partes de modelos animados
Animações por keyframe (sapo, camelo, warden, sniffer, tatu, breeze, morcego e muitos mobs de mods) procuram cada
osso por nome em todo quadro, e o vanilla responde com uma `Stream` sobre a árvore inteira. Além disso,
`root().getAllParts().forEach(resetPose)` monta streams recursivos por entidade por quadro.

A resposta agora fica em cache por modelo e nome, invalidado se `root()` mudar. A lista pré-ordem das partes também
fica em cache, invalidada se o número de filhos mudar. A ordem é a mesma do vanilla, porque é calculada pelo
próprio método vanilla. Fica desligada com Entity Model Features, que troca árvores de partes em tempo de execução.

### Animar só texturas visíveis
O vanilla sobe um quadro novo de cada textura animada do atlas de blocos a cada tick, com `glTexSubImage2D` por
nível de mip, mistura de interpolação na CPU e, no Direct, a cópia espelhada para o DX12. Isso vale também para
texturas que ninguém está vendo.

Um sprite animado só sobe quadros enquanto algo na tela o usa. A detecção é mais ampla que a do Sodium:
- **Terreno.** Ao montar a malha de uma seção, o centróide UV de cada quad de cada camada é procurado entre os
  retângulos dos sprites animados (grade 64×64 sobre o atlas, teste de retângulo exato). Isso cobre fluidos,
  texturas conectadas e renderers de `AddSectionGeometryEvent` sem saber como escolhem sprites. Em cada tick, as
  seções em `visibleSections` marcam seus sprites. A varredura roda na thread do chunk.
- **Tudo que é desenhado em modo imediato:** itens na mão, no chão e na GUI, block entities, blocos caindo,
  renderers de mods. No quadro seguinte a cada tick, todo upload de `BufferUploader` cujo sampler 0 é o atlas de
  blocos tem os UVs procurados do mesmo jeito. Isso acontece uma vez por tick, não por quadro.

Um sprite pulado avança o contador de quadros exatamente como o vanilla, só não envia. Quando volta a ser visto, o
quadro atual é enviado antes do tick normal, então nunca mostra por mais de um tick um quadro que o vanilla não
mostraria naquele momento. Um estado de um atlas antigo não corresponde ao índice novo e anima normalmente.

Limite conhecido: renderers instanciados que leem o atlas sem passar pelo upload vanilla (Flywheel) não são
observáveis, por isso a opção desliga com `flywheel`. Se o caminho de GUI do Direct passar a gerar geometria sem
`BufferUploader` (direção DX12 total), essa detecção precisa de um gancho equivalente.

### Máscara de ângulo no grafo de seções
O BFS de seções do vanilla (`SectionOcclusionGraph.runUpdates`) só pergunta se duas faces de uma seção se
conectam pela geometria dela. O resultado desse BFS é a `visibleSections` que o vanilla desenha e que o terreno
DX12 do Direct captura.

Agora ele também recusa a travessia **reta** (de uma face para a oposta) quando nenhuma linha de visão da câmera
pode fazê-la. Para atravessar 16 blocos de cima a baixo, um raio se move no máximo 16 para o lado, então
precisa de `|ry| ≥ |rx|` e `|ry| ≥ |rz|`. Todo ponto da seção está a até 8 blocos do centro em cada eixo. Por
isso, quando `max(|dx|,|dz|) − |dy| > 16` (deslocamento câmera → centro), nenhum raio atravessa reto na
vertical. O vanilla reaproveita o grafo enquanto a câmera fica na mesma célula de 8 blocos, o que soma até 16, e
a margem usada é 32.

O Sodium compara só os centros (`|dx| > |dy|`), poda mais e pode errar perto da câmera. Esta versão é exata: só
remove arestas que nenhuma linha de visão real percorre. Arestas que viram (de cima para o lado) nunca são
tocadas, então todo caminho de uma linha de visão continua no grafo.

O teste roda na thread de atualização completa do grafo e na de render. É uma função pura. Vale só com o smart
cull, o único modo em que o vanilla consulta a conectividade.

O ganho aparece onde há túneis e poços vistos de lado: cavernas sob o terreno, minas, construções ocas. Lá,
menos seções entram na lista: menos draws, menos entidades e menos block entities. Numa cena aberta e plana o
efeito é pequeno.

## Verificação

- Suíte unitária completa: 79 testes, sem falhas nem ignorados. Destes, 33 estão em `com.redondoguibi.direct.optimization`.
- Cada alvo de mixin é conferido contra o bytecode 1.21.1 / NeoForge 21.1.265: descritores, campos e finalidade,
  número exato de chamadas envolvidas, ordem `canOcclude` → `new BlockStatePairKey`, e os dois locais `BlockState`
  usados pelo `@Local(ordinal = 1)`.
- Testes de lógica:
  - grade de seções, carimbo por quadro, coordenadas negativas;
  - renderers com `shouldRender` próprio (guardião, cristal, shulker, classe de mod);
  - quads de borda, frente, verso, girados, degenerados e com NaN;
  - matrizes de GUI, de rotação e de perspectiva;
  - busca de sprite com borda compartilhada, centróide de quad cujos cantos tocam o vizinho, primitiva incompleta;
  - decisão de upload por tick;
  - estado de atlas antigo;
  - conflitos e mixins compartilhados nas configurações;
  - máscara de ângulo: 400 mil raios aleatórios que atravessam uma seção de face a face, com a câmera deslocada
    dentro da célula de 8 blocos; nenhum é recusado.

## Medição

Harness `docs/bench/run-case.ps1`, com o mod de teste `benchfps`, no mundo `bench`:
- Intel UHD 630, 1920×1080, render distance 12, cliente dev oculto;
- Direct + Raydiance sem pack (o caso limitado por CPU; com Lus a cena fica presa na GPU, a ~30 FPS);
- cada caso é uma cópia nova do mesmo modelo, com duas janelas de 60 s;
- a ordem desligado/ligado é alternada duas vezes no mesmo jar.

A única diferença entre os casos são as chaves da tabela acima em `direct-optimizations.properties`.

**As cinco primeiras opções juntas**, desligadas vs ligadas (FPS e frame time em ms, 1ª / 2ª janela):

| Caso | FPS | p50 | p95 | p99 |
| --- | --- | --- | --- | --- |
| desligadas 1 | 55,7 / 59,9 | 15,8 / 15,0 | 25,9 / 21,0 | 34,2 / 24,3 |
| ligadas 1 | 63,3 / 67,4 | 15,0 / 14,7 | 20,7 / 16,1 | 25,3 / 18,6 |
| desligadas 2 | 56,8 / 60,2 | 15,3 / 15,0 | 24,3 / 20,5 | 33,3 / 23,8 |
| ligadas 2 | 64,4 / 67,0 | 15,0 / 14,9 | 19,6 / 15,7 | 24,9 / 16,5 |

Na 2ª janela, a cena já estabilizada:
- o FPS sobe de cerca de 60,0 para 67,2 (+12%);
- o p95 cai de 20,7 para 15,9 ms;
- o p99 cai de 24,0 para 17,5 ms.

As duas rodadas concordam, com diferença entre réplicas menor que 1 FPS. O p50 muda pouco: o ganho está
sobretudo nos picos, que é onde o upload de animações por tick e a CPU de entidades aparecem.

**Atribuição.** Mesmo harness, sempre com as outras opções ligadas, desligando uma de cada vez (FPS e p99 na 2ª
janela, duas rodadas):

| Opção desligada vs ligada | FPS sem | FPS com | p99 sem | p99 com |
| --- | --- | --- | --- | --- |
| `sodium.animate_visible_textures` | 59,9 / 61,0 | 67,4 / 66,3 | 23,9 / 23,8 | 16,3 / 16,5 |
| `sodium.entity_culling` | 66,9 / 68,3 | 68,5 / 67,1 | 16,4 / 16,2 | 18,3 / 16,5 |
| `sodium.angle_occlusion` | 67,7 / 67,5 | 66,7 / 67,2 | 16,5 / 16,2 | 16,6 / 16,3 |

- **Animações.** Quase todo o ganho vem delas. Desligar só essa opção já devolve o caso ao nível base (60 FPS,
  p99 de 24 ms). No Direct, cada quadro animado enviado também vira uma cópia espelhada para o DX12, então pular
  sprites invisíveis economiza dos dois lados.
- **Culling de entidades.** Neutro aqui: a cena tem poucas entidades.
- **Máscara de ângulo.** Neutra a ligeiramente negativa (−0,3 a −1,1 FPS nas duas rodadas, na ordem do ruído
  entre réplicas). A cena é aberta, na superfície, sem túneis ou poços vistos de lado, então não há nada para
  podar e só sobra o custo do teste no BFS.

Estas três precisam de cenas próprias: muitos mobs, uma área de cavernas e minas, e um inventário cheio para os
itens planos. Esse benchmark ainda não existe.

O log do caso ligado mostra todos os mixins novos aplicados (`Applied … to …`), sem erro de injeção.

O resultado vale para esta cena e esta máquina. Não é uma comparação com Sodium, e não deve ser projetado para
outras cenas ou modpacks sem medir.

## Pendente

- Conferência visual no modpack, jogando, que o harness (janela oculta) não cobre. Pontos a observar:
  - texturas animadas congeladas em algum caminho de renderização não detectado (renderers de mods sem
    `BufferUploader`);
  - entidades que somem atrás de terreno quando deveriam aparecer;
  - itens em inventários de mods que giram itens na GUI.
- Cenas de benchmark para entidades, cavernas e inventários.

## Consultas de bioma no cliente (24/11/2026, itens 05 e 18 da checklist)

Os perfis JFR mostraram a mesma consulta `getBiome` repetida em três lugares:

| Lugar | Peso medido | O que se repete |
| --- | --- | --- |
| `ClientLevel.doAnimateTick` | 3,5–10% do render thread; 47% disso é `getBiome` | ~1300 posições aleatórias por tick, só para perguntar pela partícula ambiente do bioma |
| Cor do céu e da névoa | 2,3–2,5% do render thread | duas amostragens gaussianas de 216 células por quadro, quase sempre as mesmas |
| Mistura de cor de bloco no meshing | 15% das threads de meshing; 74% disso é `getNoiseBiome` | 25 amostras por bloco no raio 2, que blocos vizinhos compartilham |

Três opções novas, todas com o resultado do vanilla:

| Chave | O que faz |
| --- | --- |
| `direct.ambient_particle_biomes` | `getBiome` devolve sempre a célula de um dos 8 cantos em volta de (pos − 2) / 4 (verificado em 50 mil posições contra o `BiomeManager` real). Se nenhuma seção que guarda esses cantos pode ter um bioma com partícula, o que a paleta responde de forma conservadora com `maybeHas`, a consulta é pulada. No lugar dela vai um bioma sem partícula, porque o chamador só lê a partícula e a consulta não usa aleatoriedade. |
| `badoptimizations.sky_color_cache` | No render thread, as células consultadas por `getNoiseBiomeAtQuart` no nível do cliente ficam em cache. A soma gaussiana continua sendo a do vanilla. |
| `sodium.biome_blend_samples` | O bioma de cada posição amostrada pela mistura fica num cache por thread de meshing. A conta da mistura continua sendo a do vanilla. |

Os caches valem por geração. A geração muda quando:
- um chunk entra, sai ou é trocado no armazenamento do cliente (`ClientChunkCache$Storage.replace`, o único lugar que escreve nele, conferido no bytecode);
- um chunk carregado é preenchido de novo por pacote;
- os biomas são trocados por pacote;
- um novo nível de cliente é criado.

Um valor calculado durante uma troca leva a geração lida antes do cálculo e nunca é servido depois dela.

**Medição** (A/B alternado, todos os mixins aplicados, sem erros):

| Cena | Desligadas | Ligadas |
| --- | --- | --- |
| GL sem pack (limitada pela GPU) | 322 / 325 / 327 / 327 FPS | 322 / 322 / 323 / 322 FPS |
| Só DX12 + Lus + Create | 79,1 / 80,6 FPS; CPU 5,38 / 5,54 ms | 81,0 / 80,7 FPS; CPU 5,25 / 5,45 ms |

- O ganho é marginal nas duas cenas, porque as duas são limitadas pela GPU.
- A economia de CPU (0,1–0,2 ms por quadro) só deve virar FPS em cenas limitadas pela CPU, como modpacks grandes, e isso não foi medido.
- A mistura de cor afeta a velocidade de montar chunks, não o FPS, e não houve medição de tempo de meshing.
