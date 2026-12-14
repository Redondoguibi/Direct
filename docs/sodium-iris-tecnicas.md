# Por que o Sodium + Iris rende tanto, e o que o Direct ainda não tinha (08/12/2026)

## Pergunta

Por que o Sodium (e o Sodium + Iris com shaderpack) otimiza tanto, por que ele parece otimizar mais que o Direct, por quais técnicas, e quais delas ainda faltam no Direct e no Raydiance.

## Resposta curta

- **O ganho do Sodium vem de quatro frentes.** No terreno: vértice compacto, malha agrupada por face e poucos draws. Na CPU do quadro: culling do grafo por ângulo, culling de entidades por seção, fog occlusion e animação só das texturas visíveis. No streaming: meshing próprio e agendamento por estimadores. Nos atalhos de render imediato: cuboides de modelo, partículas e `BufferBuilder` mais rápidos.
- **O Iris quase não otimiza por si.** Ele roda o pack dentro do renderizador do Sodium, sem ida e volta entre APIs. Também agrupa as entidades por `RenderType` (`batchedentityrendering`), recorta os casters de sombra pelo frustum e só executa os passes que o pack declara.
- **O Direct já tinha a maior parte disso.** A tabela abaixo mostra cada técnica com a evidência medida no repositório. Nas cenas do harness, o Direct já empata ou ganha:
  - Direct sem shader, terreno OpenGL: 325 FPS contra 327 do Sodium, com p95 e p99 menores ([terreno-gl.md](terreno-gl.md)).
  - Só DX12 + Lus: 79–100 FPS contra 70 do Sodium + Iris + Mellow ([fase4-dx12-total.md](fase4-dx12-total.md), PR #2).
- **O que faltava e entrou nesta versão (1.9.9):**
  - fog occlusion do Sodium;
  - entidades e block entities em lote, do Iris, com as plaquinhas de nome na ordem do vanilla;
  - chave de A/B para `ExecuteIndirect` contra desenho direto no terreno DX12;
  - chaves `-D` para todas as otimizações.
- **O que ainda falta:**
  - meshing próprio;
  - estimadores de build e upload;
  - ordenação translúcida por cruzamento de planos;
  - regiões com draws sem troca de buffer no DX12;
  - staging persistente.

  Nenhuma dessas é pequena. A ordem sugerida está no fim.

## Onde a diferença ainda aparece

As comparações do repositório são de cena parada, num mundo de bench sem mods pesados. O Sodium se destaca mais em três situações que o harness cobre pouco:

1. **Névoa curta: Nether, debaixo d'água, cegueira.** Sem fog occlusion, o vanilla desenha tudo até a distância de renderização, inclusive o que a névoa pinta de cor sólida. O Direct ainda não tinha isso. Agora tem.
2. **Muitas entidades e block entities (modpack, fazendas, bases).** No vanilla, cada troca de textura entre modelos fecha um draw. Com o Iris, as entidades do quadro viram um draw por tipo. No Só DX12, cada draw do Minecraft também é espelhado para o backend: JNI, pacote de uniforms e estado. Por isso o custo por draw pesa mais que no OpenGL. Agora existe a opção, ainda desligada por padrão.
3. **Exploração rápida.** O meshing do Sodium é mais barato que o `SectionCompiler` vanilla, e o Direct ainda empacota por cima dele. Isso não mudou nesta versão. Veja "O que ainda falta".

## Técnica por técnica

| Técnica | Origem | No Direct | Evidência |
| --- | --- | --- | --- |
| Vértice compacto (20 B) | Sodium `CompactChunkVertex` | Feito: GL e DX12 | [terreno-gl.md](terreno-gl.md) |
| Quads agrupados por face, grupos de costas não enviados | Sodium | Feito: GL e DX12 | [culling-faces-1.7.4.md](culling-faces-1.7.4.md) |
| Poucos draws: multi-draw (GL), `ExecuteIndirect` (DX12) | Sodium (região + multi-draw) | Feito; no GL, um multi-draw por camada | [terreno-gl.md](terreno-gl.md) |
| Ordem de perto para longe no opaco | Sodium | Feito (DX12 ordena; a lista GL já vem quase ordenada) | `collectVisibleSections` |
| Máscara de ângulo no grafo | Sodium `OcclusionCuller` | Feito (`sodium.angle_occlusion`) | [otimizacoes-cpu-render.md](otimizacoes-cpu-render.md) |
| **Fog occlusion** | Sodium `useFogOcclusion` | **Novo** (`sodium.fog_occlusion`) | abaixo |
| Entidades fora das seções visíveis | Sodium `isEntityVisible` | Feito (`sodium.entity_culling`) | [otimizacoes-cpu-render.md](otimizacoes-cpu-render.md) |
| Animar só texturas visíveis | Sodium | Feito | [otimizacoes-cpu-render.md](otimizacoes-cpu-render.md) |
| Amostras de bioma no meshing | Sodium `BiomeColorCache` | Feito (só a amostragem) | checklist, item 18 |
| Faces contra cubo sólido sem cache | Sodium `BlockOcclusionCache` | Feito | [otimizacoes-cpu-render.md](otimizacoes-cpu-render.md) |
| **Entidades em lote por `RenderType`** | Iris `FullyBufferedMultiBufferSource` | **Novo, ligado** (`iris.batched_entities`) | abaixo |
| Recorte de casters de sombra | Iris | Feito (`shadowCasterCulling`) | [fase4-dx12-total.md](fase4-dx12-total.md) |
| Pack sem ida e volta entre APIs | Iris (pack dentro do Sodium) | Feito no Só DX12 | [fase4-dx12-total.md](fase4-dx12-total.md) |
| Passes só quando a opção do pack usa | Iris | Feito (`whenAny` do Raydiance) | `shaderpacks-1.9.md` do Raydiance |
| Meshing próprio (sem `BufferBuilder` vanilla) | Sodium | Não | — |
| Estimadores de build e upload, apresentação imediata | Sodium | Não; baseline medido | `tarefa.md`, D03 |
| **Ordem translúcida fixa (tipos `NONE` e `STATIC`)** | Sodium translucency sorting | **Novo** (`sodium.translucent_sort`) | abaixo |
| Reordenação translúcida por cruzamento de planos (GFNI, tipo `DYNAMIC`) | Sodium | Não | `tarefa.md`, D06 |
| Arena por região, draws sem troca de VB/IB | Sodium | GL sim (uma arena); DX12 não (VB/IB por seção no comando indireto) | abaixo |
| Staging persistente mapeado | Sodium | Não | `tarefa.md`, D04 |
| Cuboides de modelo e partículas sem chamadas por vértice | Sodium | Não (o 1.21.1 já tem o caminho rápido do `BufferBuilder`) | — |

## O que mudou na 1.9.9

### Fog occlusion (`sodium.fog_occlusion`, ligado)

Uma seção deixa de ser desenhada quando todo ponto que a geometria dela alcança fica além do fim de uma névoa opaca. O alcance é a caixa da seção mais 1 bloco, porque modelos de bloco vão de −1 a +2 blocos. Vale no terreno OpenGL do Direct (sólido e cutout), no laço vanilla (inclusive translúcido e tripwire) e, depois das medições de 08/12, também no terreno DX12 (todas as camadas, só com o shader de terreno do próprio Direct: sem pack, passes de mundo, passes de extensão nem efeitos de terreno).

**Por que a imagem não muda:**
- O shader vanilla calcula a distância de névoa por vértice: comprimento na esfera, `max(comprimento(xz), |y|)` no cilindro.
- `linear_fog` devolve exatamente `fogColor.rgb` quando essa distância passa de `FogEnd` e `fogColor.a == 1`.
- As duas distâncias são convexas, então nenhum fragmento da seção fica mais perto que o ponto mais próximo da caixa.
- A seção inteira sairia pintada de cor de névoa. No lugar dela aparece o céu, que o vanilla também desenha com névoa.

É o mesmo caso que o Sodium recorta, com a mesma folga de 0,5 bloco no fim. O shader de terreno DX12 mede a mesma distância (esfera ou cilindro a partir da câmera) e, depois de `fogParams.y`, devolve `lerp(cor, fogColor, fogColor.a)`: o mesmo resultado. Uma seção recortada ali não vai para o DX12 nem volta para o vanilla.

**Quando fica desligado:**
- névoa com alpha < 1;
- névoa desligada por mod ou por `setupNoFog` (início depois do fim);
- shader do layer diferente da instância vanilla, ou arquivo de shader trocado por resource pack (log `Direct fog occlusion stays off for ...`);
- Raydiance, Iris ou Oculus instalados. O Iris desliga o fog occlusion do Sodium quando há shaderpack, e um pack ou pós-processamento pode ler a profundidade do terreno enevoado;
- Sodium, Embeddium ou Rubidium instalados, porque eles já fazem isso.

**Quanto pode tirar.** Simulação com a regra exata do vanilla para as colunas visíveis (`ChunkTrackingView.isInViewDistance`). É limite superior, antes da oclusão:

| Situação | Névoa | Seções recortadas |
| --- | --- | --- |
| Superfície, distância 8 / 12 / 16 / 24 | cilindro no fim da distância | 7,1% / 4,5% / 4,5% / 3,0% |
| Nether, distância 8 / 12 / 16 | esfera em metade da distância, até 96 | 77% / 75% / 86% |
| Debaixo d'água, distância 12 / 16 | esfera em 96 blocos | 74% / 85% |

No Overworld com o ar limpo, o ganho é o anel de seções que o teste vanilla por coluna deixa passar além da névoa. O grande ganho é no Nether e debaixo d'água.

**Testes:** `FogOcclusionTest`.
- 20.000 seções sorteadas com esfera e cilindro. Toda seção recortada tem cada ponto da caixa expandida em distância maior ou igual ao fim.
- Casos de borda.
- Névoa translúcida, desligada e sem fim.

**Diagnóstico:** `-Ddirect.fogOcclusionDebug=true` registra a cada 20 s quantos desenhos de seção foram pulados.

**Medido (08/12/2026, UHD 630, `84571b7`, ainda sem o terreno DX12).** A/B/B/A, FPS médio das janelas 2 e 3. O Roblox Studio ficou aberto e deixou as execuções A ruidosas:

| Cena | A (desligado) | B (ligado) | Ganho |
| --- | --- | --- | --- |
| Nether, GL | 161,6 e 100,8 | 291,4 e 309,1 | +86% contra a 1ª A (a 2ª A foi prejudicada pelo PC) |
| Debaixo d'água, GL | 152,2 e 188,4 | 197,9 e 212,8 | +21% |
| Debaixo d'água, Só DX12 | 113,0 e 112,6 | 118,6 e 119,7 | +6% (só a camada translúcida, que passava pelo laço vanilla) |

Seções puladas em regime: ~70% debaixo d'água e ~71% no Nether (GL). No Só DX12 do Nether, o log caía para "0 of 0" assim que o terreno DX12 assumia: daí a extensão ao terreno DX12.

**Medido no terreno DX12 (08/12/2026, `111339c`, Só DX12, mesmas cenas, outra rodada com menos carga de fundo; compare só dentro da rodada):**

| Cena | A (desligado) | B (ligado) | Ganho | p99 A → B |
| --- | --- | --- | --- | --- |
| Nether, Só DX12 | 114,3 e 132,3 | 222,3 e 220,7 | +80% | 10,7/10,2 → 8,1/8,3 ms |
| Debaixo d'água, Só DX12 | 186,9 e 186,1 | 225,4 e 227,0 | +21% | 10,1/10,2 → 8,0/7,9 ms |

Seções puladas em regime: ~71% no Nether e ~70% debaixo d'água. Capturas de A e B na mesma posição (cinco quadros por cena): as diferenças ficam em 0,00–0,16% dos pixels, só partículas e a animação da água, do mesmo tamanho que entre dois quadros da mesma execução. Nenhum erro do Direct.

### Entidades e block entities em lote (`iris.batched_entities`, ligado)

**Como o vanilla faz.** Ele dá um buffer compartilhado a todo `RenderType` sem buffer fixo, como texturas de entidade, texto e sombra. Pedir outro tipo desenha o anterior. Quando modelos de texturas diferentes se alternam, quase todo modelo vira um draw.

**O que a opção faz.** Durante as entidades e depois durante as block entities, cada tipo classificável ganha um buffer próprio. Os buffers são desenhados juntos antes de qualquer outro desenho, em três classes nesta ordem:
- opaco: sem blend, `<=`, cor e profundidade;
- decal: sem blend, com `==` ou deslocamento de profundidade;
- translúcido: o resto.

Dentro de cada classe vale a ordem do `BatchOrder`, uma reimplementação da ideia do `GraphTranslucencyRenderOrderManager` do Iris:
- Cada entidade ou block entity é um grupo.
- Dois tipos da mesma classe usados em sequência no mesmo grupo criam a relação "antes".
- Uma ordenação topológica que prefere o primeiro uso mantém essas relações entre todos os modelos do quadro.
- Assim, uma camada no mesmo plano continua depois da base: profissão do aldeão, marcas do cavalo, coleira. Esse foi o problema que o ImmediatelyFast teve que corrigir caso a caso por textura.
- Num ciclo (A antes de B num modelo, B antes de A em outro), fica a relação vista primeiro.

**O que preserva a imagem:**
- Geometria opaca com escrita de profundidade dá o mesmo resultado em qualquer ordem.
- Decais e camadas continuam depois do que cobrem.
- Um desenho translúcido agora sempre cai sobre todos os opacos, e não só sobre os desenhados antes dele. No vanilla essa ordem é a da lista de entidades, não a de profundidade.

**O que interrompe o lote:**
- Tipos que não dá para classificar: outra implementação de `RenderType`, strips e fans, ou outro alvo de saída. Eles são barreiras, e tudo o que veio antes é desenhado primeiro.
- Qualquer `endBatch` ou `endLastBatch` explícito.

Tipos com buffer fixo (folhas de blocos, glint, rachaduras) continuam com o vanilla, que já os adia. A janela fecha antes do `destroyProgress`. Se um desenho falhar, a opção se desliga até o fim da sessão.

**Ligada por padrão desde 14/12/2026.** Até a correção de 13/12 ela ficava desligada porque as plaquinhas de nome saíam mais escuras. Agora as plaquinhas saem iguais ao vanilla, e a cena com 160 entidades e 120 plaquinhas fez 50,5 FPS contra 31,4 do vanilla (+61%, medição abaixo).
- O risco que continua: mods que desenham por conta própria (Tesselator imediato) no meio do laço de entidades sem chamar `endBatch` antes podem mudar de ordem. É o mesmo risco do Iris e do ImmediatelyFast, que a desligam por padrão ou a declaram como incompatibilidade.
- `iris.batched_entities=false` no `config/direct-optimizations.properties`, ou `-Ddirect.opt.iris.batched_entities=false`, desliga.
- Uma instância que já rodou um jar de teste da 1.9.9 tem `iris.batched_entities=false` gravado nesse arquivo (o padrão de então), e lá ela continua desligada até a linha virar `true` ou sair do arquivo.

Fica desligada quando Iris, Oculus ou ImmediatelyFast estão instalados.

**Testes:** `BatchOrderTest` e `SeeThroughOrderTest` (plaquinhas, abaixo).
- Ordem de classes, camadas entre modelos, relações locais e ciclos.
- 500 cenas sorteadas: todo tipo sai uma vez, as relações acíclicas são respeitadas e as classes ficam em ordem.
- Regra de classificação.

`OptimizationMixinTargetsTest` confere no bytecode os pontos de injeção, os campos lidos por reflexão e os shards vanilla.

**Diagnóstico:** `-Ddirect.batchingDebug=true` registra a cada 20 s quantos draws saíram para quantos pedidos de buffer e, com plaquinhas, em quantas janelas, com quantas camadas e quantos vértices foram copiados ou esvaziados.

**Medido (08/12/2026, UHD 630, `84571b7`).** Cena com 80 mobs de 16 tipos, 80 armor stands com armadura encantada e nome visível, 240 molduras, 80 placas, 40 banners e block entities variados. A/B/B/A, FPS médio das janelas 2 e 3:

| Modo | A (desligado) | B (ligado) | Ganho | p99 A → B |
| --- | --- | --- | --- | --- |
| GL | 21,0 e 29,7 | 40,5 e 48,1 | +75% | 73,6/65,1 → 36,7/37,5 ms |
| Só DX12 | 31,1 e 33,2 | 53,1 e 57,1 | +71% | 48,9/41,2 → 30,4/23,1 ms |

~36 draws para ~2.430 pedidos de buffer por janela, sem barreiras e sem erros. Na comparação de capturas, brilho de encantamento, placas, banners, molduras, baús, shulkers, slime e creeper carregado saem iguais. **Uma diferença:** o fundo semitransparente das plaquinhas de nome fica mais escuro (luminância 83 → 72 num nome). Esse fundo não testa nem grava profundidade; no vanilla, as entidades desenhadas depois na lista cobrem parte dele, e no lote ele vem depois de todos os opacos.

#### Plaquinhas de nome na ordem do vanilla (13/12/2026)

**Por que escurecia.** A parte "através das paredes" da plaquinha (letras fracas e fundo preto de 25%) não testa profundidade. O vanilla a desenha logo depois da própria entidade, e as entidades seguintes na lista pintam por cima dela onde ficam na frente. No lote ela vinha depois de todas, e escurecia também o que o vanilla desenha depois.

**O que o Direct faz agora.** Quando a janela tem plaquinhas, ela é desenhada em camadas (`SeeThroughOrder`): entidades da camada 0, plaquinhas da camada 0, entidades da camada 1, e assim por diante.
- Cada pedido de buffer anota qual entidade escreveu quais vértices. Cada entidade e cada plaquinha ganha um retângulo na tela, com cada vértice projetado pelas mesmas matrizes dos shaders e meio pixel de folga (linhas ganham a largura delas).
- Só retângulos que se cruzam impõem ordem:
  - uma entidade depois de uma plaquinha que a cobre vai para a camada seguinte;
  - uma plaquinha depois de uma entidade que ela cobre fica na mesma camada ou depois;
  - plaquinhas que se cruzam mantêm a ordem da lista, e uma que cobre o texto de outra abre uma subfase;
  - translúcido continua depois do que cobre e veio antes, e decais continuam depois da própria entidade.
- Cada item vai para a camada mais tardia possível. Vértices de um tipo que caem em camadas diferentes são copiados à parte: a maior camada fica no lugar, e lá os copiados viram triângulos vazios.
- O que a entidade desenha depois do texto da plaquinha (sombra, corpo do carrinho) é uma unidade própria.

**Folga para a própria cabeça** (`-Ddirect.batchingTagSlack`, padrão 0,5). Vista de cima, a plaquinha encosta no topo da cabeça da própria entidade por alguns pixels (1 a 4 px num modelo geométrico da cena de bancada). Na ordem exata isso encadeia "plaquinha, entidade de trás, plaquinha dela..." e cada fileira vira uma camada. Com a folga, a plaquinha ignora a própria entidade quando a sobreposição é uma faixa de até metade da altura dela. Esses poucos pixels da cabeça deixam de escurecer (o vanilla escurece). Com a plaquinha no meio da entidade (câmera bem de cima), a ordem continua exata. `0` é exato em tudo. No jogo, a folga sozinha não cortou camadas (veja a medição abaixo).

**Sobreposição pelos triângulos** (`-Ddirect.batchingTagQuads=true`, desligada). O retângulo de uma entidade cobre cantos onde ela não desenha nada. Perto da borda da tela, uma perna ou um braço alto se inclina na perspectiva, e até o retângulo de um quad só cobre a inclinação toda. Agora uma entidade só conta como "debaixo" de uma plaquinha onde um dos dois triângulos de algum quad dela alcança o retângulo da plaquinha: primeiro pelo retângulo do quad, depois pelos eixos separadores do triângulo. A faixa da folga também é medida assim. Continua conservador: um triângulo que não alcança o retângulo não tem pixel em comum com a plaquinha.
- Num modelo da cena de bancada (entidades como caixas de 1/16 de bloco, câmera e fileiras do `scenes.py`), a cadeia mais longa passava pela coluna da borda. O retângulo das entidades ali (a espada do suporte, o braço do enderman) alcançava a plaquinha do vizinho sem nenhum triângulo alcançar.
- Com os triângulos, o modelo caiu de 6 para 5 camadas com a folga 0,5, e de 7 para 6 na ordem exata.
- O que sobra são ligações reais: a plaquinha baixa de um mob pequeno aparece sobre a entidade alta da fileira da frente, e a cabeça erguida do cavalo fica debaixo da própria plaquinha.
- Dividir o fundo da plaquinha em pedaços (de 1×2 até 16×4, e cada letra à parte) não resolve: no modelo, só tira mais uma camada. O que sobra passa por pixels em que a cabeça da própria entidade fica na frente da entidade de trás. Só a profundidade de cada pixel cortaria essa ligação, e isso a CPU não sabe.
- No jogo (`b458cdc`, medição abaixo), as camadas caíram de 8 para 5 e os draws por janela de ~125 para ~110, mas a CPU gasta nos testes de triângulo (+0,3 ms nos retângulos e +1,1 ms nas camadas por janela) passou do que os 15 draws a menos poupam. O FPS ficou em média 2 abaixo do retângulo inteiro (49,9 contra 52,1), por isso a opção saiu do padrão.

**Estado GL mantido entre os draws do lote** (`-Ddirect.batchingKeepState`, ligada). Como as camadas não caem muito, o custo de cada draw é o que pesa. No vanilla, cada `RenderType.draw`:
- termina com `ShaderInstance.clear`, que liga o programa 0 e desliga as texturas do shader;
- começa ligando tudo de novo;
- reenvia todos os uniforms (o `Uniform.upload` ignora a própria marca de "sujo"), a unidade de cada sampler e os dois filtros da textura (`AbstractTexture.setFilter`).

Os draws de uma janela do lote vêm um atrás do outro, sem nada no meio, e numa janela em camadas os mesmos programas e texturas voltam a cada camada. Dentro da janela:
- o `clear` espera o fim da janela, e então cada shader usado é limpo uma vez. Um draw com o mesmo programa do anterior não liga nada, e a textura que já está na unidade fica lá;
- um uniform só vai ao driver quando o valor muda em relação ao que a janela já mandou para aquele programa;
- a unidade de cada sampler vai uma vez por programa;
- os filtros de cada textura vão uma vez (a textura continua sendo ligada, como no vanilla).

O GL guarda os uniforms por programa e os filtros por textura, e nada além desses draws roda até a janela acabar. Então o driver termina no mesmo estado do vanilla: só as chamadas repetidas somem. Qualquer envio fora do `apply` (o deslocamento de chunk, efeitos de pós-processamento, outros mods) apaga a memória do uniform, e cada janela começa mandando tudo de novo. Os três mixins só entram com o lote ligado.

**Um envio de vértices por janela** (`-Ddirect.batchingOneUpload=true`, desligada, só no GL). Na medição de 13/12, cada draw em camadas custou ~30 µs de CPU na UHD 630, e metade do tempo nativo do lote foi no `glBufferData`: o `RenderType.draw` do vanilla manda os vértices de cada draw sozinhos para o buffer compartilhado do formato, e o driver precisa descartar e realocar esse buffer a cada vez. Agora os draws da janela entram numa fila, na ordem de sempre:
- os vértices de cada draw com índices sequenciais são copiados um atrás do outro num buffer por formato e modo, que vai ao driver uma vez só;
- cada draw então roda os passos do vanilla (`setupRenderState`, `setDefaultUniforms`, `apply`, draw, `clear`, `clearRenderState`), com `glDrawElementsBaseVertex` apontando para os próprios vértices;
- o rastreio de texturas animadas (`sodium.animate_visible_textures`) vê cada malha como veria no `BufferUploader.upload`, com as texturas do tipo já ligadas.

Mesmos vértices, mesmos índices, mesmo estado e mesma ordem; só muda de onde os vértices vêm. Draws com índices próprios (translúcidos ordenados) continuam no caminho do vanilla, e com o DX12 espelhando o quadro tudo continua no vanilla.

Medido em 14/12 (abaixo): no modo híbrido, onde ele se aplica, a janela passou a fazer 1 envio no lugar de ~53, mas o FPS não mudou (52,5/50,9 ligado contra 52,8/53,0 desligado). No modo padrão do Direct (só DX12, com o OpenGL desenhando quando não há shader pack nem efeito DX12), o `Dx12Shadow` está ligado e o envio único nunca se aplica. Por isso ficou desligado.

**Chaves:** `-Ddirect.batchingTagOrder=false` volta ao lote anterior (plaquinhas depois de tudo); `-Ddirect.batchingTagSlack=0` deixa a ordem exata; `-Ddirect.batchingTagQuads=true` liga a sobreposição pelos triângulos; `-Ddirect.batchingKeepState=false` volta às chamadas GL do vanilla em cada draw do lote; `-Ddirect.batchingOneUpload=true` liga o envio único de vértices.

**Diagnóstico** (`-Ddirect.batchingDebug=true`, a cada 20 s): tempo de CPU por janela em camadas, por etapa (malhas e retângulos, camadas, divisão, desenhos), e a janela com mais camadas descrita passo a passo. Para cada passo da cadeia mais longa, o log mostra a regra que o liga, a entidade, a camada, o retângulo em pixels e as texturas. Uma linha conta os uniforms, unidades, `clear` e filtros que não foram repetidos, e, com o envio único ligado, outra conta quantos envios de vértices substituíram quantos.

**Testes:**
- `SeeThroughOrderTest`, pixel a pixel numa grade 24×24: 500 cenas sorteadas saem iguais ao vanilla na ordem exata (unidades embaralhadas dentro de cada camada), e a ordem antiga difere em mais da metade. Com a folga, só mudam pixels onde a plaquinha cobre a própria entidade. As fileiras da bancada dão 8 camadas na ordem exata e 2 com a folga. Também cobre subfases, decais e translúcidos.
- Formas: outras 500 cenas com corpos de uma a três peças (um L, um T) continuam iguais ao vanilla com as formas, e com a folga só mudam pixels das peças da própria entidade. As formas nunca aumentam camadas nem arestas, e o caso do braço inclinado cai de 3 para 2 camadas. Uma mutação que ignora sobreposições finas de verdade quebra os três testes.
- Triângulo contra retângulo: 20.000 casos sorteados, inclusive lascas inclinadas e triângulos degenerados. Nenhum perde um ponto amostrado dentro dos dois, e mais de mil cujos retângulos se cruzam são rejeitados. Uma mutação no eixo separador quebra o teste.
- Na simulação local do `EntityBatching` com stubs, as 2.000 cenas continuam iguais ao vanilla com e sem os triângulos.
- `BatchedDrawStateTest`: um modelo das chamadas do vanilla por draw (`setFilter`, `apply`, draw, `clear`) e do estado que o driver guarda (programa ligado, uniforms por programa, textura por unidade, filtros por textura). Em 400 quadros sorteados, com draws do vanilla antes e depois da janela, cada draw vê o mesmo estado que no vanilla, o estado final é o mesmo e as chamadas do modelo caem para 38%. Outras 200 rodadas mudam o GL por fora entre duas janelas: o vanilla do meio e a segunda janela mandam tudo de novo. Mutações (comparar sem os valores, não guardar o shader, reaproveitar entre janelas, ignorar se a janela está aberta) quebram os testes.
- Verificação local, fora do repositório: o `EntityBatching` real rodou com stubs que se comportam como o 1.21.1 (buffers nativos, malhas, draws). Foram 2.000 cenas iguais ao vanilla na ordem exata, mais 600 de estresse (mais de 64 tipos, multidões densas). Cada quad saiu desenhado uma vez e sem corrupção, e nenhuma malha ficou aberta. O layout da bancada deu 36 draws na ordem exata e 8 com a folga, para 520 pedidos.
- Envio único, na mesma simulação: os stubs ganharam o `VertexBuffer` (cópia no envio, índices sequenciais do modo), o `glDrawElementsBaseVertex` (lê os vértices a partir do base vertex e exige tipo, shader e buffer certos) e o rastreio de texturas. As 2.600 imagens saem idênticas com e sem o envio único, nas três configurações (folga 0,5, exato, com e sem triângulos): ~63 mil draws pelo buffer compartilhado e ~4 mil (ordenados) pelo vanilla, e o rastreio viu cada malha do caminho novo.
- `OptimizationMixinTargetsTest.batchedUploads` confere no bytecode do 1.21.1 que o `RenderType.draw`, o `BufferUploader._drawWithShader` (o que o `drawWithShader` roda na thread de render), o `VertexBuffer._drawWithShader` e o `draw` fazem exatamente os passos que o envio único repete, que ligar um `VertexBuffer` faz o `BufferUploader` religar o dele e que o envio sequencial liga o buffer de índices compartilhado.

**Medido (13/12/2026, UHD 630, GL, 1920×1080, cena `ents` do `scenes.py`: 8 fileiras de 20 entidades, 120 plaquinhas).**

| | FPS | p99 (ms) | Draws por janela | Camadas | Luminância das plaquinhas |
| --- | --- | --- | --- | --- | --- |
| Sem lote (vanilla) | 36,2 / 35,7 | | | | 98,7 / 96,7 |
| Lote antigo (`batchingTagOrder=false`) | 63,4 / 63,0 | 21,6 / 20,5 | 36 | 1 | 78,2 / 76,5 |
| Camadas, folga 0,5 (`7dfaa1a`) | 52,0 / 51,7 | 25,1 / 25,3 | 125 | 8 | 98,4 / 97,5 |
| Camadas, exato | 48,0 / 48,7 | | 167,5 | 8 | 98,7 / 97,2 |

- A imagem ficou certa: diferença de pixels contra o vanilla no nível do ruído na ordem exata, e só na metade de baixo das plaquinhas (a faixa da própria cabeça) com a folga.
- O ganho caiu de +76% para +44%. No Só DX12: +62%, +31% e +19%. Sem plaquinha na tela nada muda, porque a janela sem plaquinhas não passa pelas camadas.
- As 8 camadas são as 8 fileiras, com e sem folga, então a cadeia não passa só pela própria cabeça. O exato custa 42 draws a mais por janela que a folga, nas mesmas 8 camadas, e perde 1,6 ms. Isso dá uns 15 µs por draw a mais na UHD 630, o que explica a maior parte da diferença para o lote antigo.
- Depois disso (`62d2ed2`): a divisão em camadas passou a O(registros) e entrou o diagnóstico acima.

**Segunda medição (13/12/2026, `b458cdc`, mesma cena, duas rodadas de cada).** B é o lote antigo, C o padrão de então (com triângulos), Q sem triângulos (o padrão de agora).

| | FPS | p99 (ms) | Camadas | Draws por janela | Vértices copiados | CPU por janela em camadas (retângulos / camadas / divisão / draws) |
| --- | --- | --- | --- | --- | --- | --- |
| B, lote antigo | 62,7 / 62,8 | 22,0 / 21,8 | 1 | 36 | | |
| C, triângulos | 50,3 / 49,4 | 25,3 / 26,9 | 5 | ~110 | ~7.300 | 1,01 / 1,22 / 0,11 / 3,32 ms |
| Q, retângulo inteiro | 51,6 / 52,6 | 25,1 / 25,0 | 8 | ~125 | ~14.000 | 0,72 / 0,10 / 0,19 / 3,93 ms |

- Cerca de uma janela em camadas por quadro. Os draws custam ~30 µs cada (3,93 ms / 125), e são o maior pedaço.
- JFR (C): o `flush` do lote é 24% das amostras Java da thread de render. Dentro dele, os testes de triângulo (`growUnit` 42%, `quadTouches` 32%, `overlapBand` 9%) dominam. Nas amostras nativas, `glBufferData` é 50%, `glDrawElements` 12,5% e `glGetUniformLocation` 12,5%.
- Daí as três mudanças seguintes: triângulos fora do padrão, estado GL mantido entre draws (`d6c4110`) e um envio de vértices por janela (`b40ac5d`).

**Terceira medição (14/12/2026, `cb9f99d`, mesma cena, modo padrão, ordem N U K B V V B K U N).** O PC estava mais carregado (Roblox Studio a 26–45% de um núcleo e o Epic Games Launcher abertos), e o vanilla caiu de ~36 para ~31; o segundo B e o segundo K pegaram carga de fundo.

| | FPS | p99 (ms) | Draws da janela em camadas (ms de CPU) | Plaquinhas (luminância) |
| --- | --- | --- | --- | --- |
| N, padrão novo | 50,1 / 50,8 | 32,6 / 28,5 | 3,26 | 97,2 / 97,1 |
| U, `batchingOneUpload=false` | 49,0 / 50,3 | 29,5 / 29,3 | 3,19 | 98,1 / 97,1 |
| K, `batchingKeepState=false` | 47,5 / 44,4 | 30,6 / 32,4 | 4,03 | |
| B, lote antigo (`batchingTagOrder=false`) | 55,5 / 46,1 | 29,8 / 34,8 | | 79,6 / 76,1 |
| V, sem lote (vanilla) | 31,0 / 31,7 | 52,4 / 48,5 | | 97,5 / 96,1 |

- O lote com as plaquinhas certas ficou 61% acima do vanilla (50,5 contra 31,4). O lote antigo, já com o estado mantido, fez 55,5 na rodada sem carga de fundo, com as plaquinhas escuras.
- Estado GL mantido: o passo dos draws cai de 4,03 para 3,26 ms por janela em camadas, e o FPS sobe de 47,5 para 50,1 no par sem carga. Em 20 s, 1,42 milhão de envios de uniform pulados (85 mil enviados), 423 mil unidades de sampler, 252 mil `clear` adiados e 185 mil filtros. Fica ligado.
- Envio único: veja acima, sem ganho; ficou desligado.
- Imagem: N contra V difere em 970/536 pixels dentro das plaquinhas, e duas capturas do próprio V diferem em 746/394. N contra U fica no nível de duas capturas do mesmo caso, com as diferenças só no que se anima (redemoinho do creeper carregado, brilho de encantamento, partículas). Nenhum erro do lote no log.
- Em todos os casos: 125 draws e 8 camadas por janela com plaquinhas, 0 barreiras. CPU por janela em camadas no N: retângulos 0,69 ms, camadas 0,10, divisão 0,18, draws 3,26.
- JFR do N: o `flush` do lote é 11% das amostras Java da thread de render. Dentro dele, o laço que projeta cada vértice para os retângulos (`growUnit`) é 51% e a ordenação de quads translúcidos (`MeshData.sortQuads`) 25%; essa ordenação fica mais barata com o radix sort do PR #4. Nas amostras nativas (74), `glBufferData` 46%, `glDrawElements` 30%, `glUseProgram` 9% e `glGetUniformLocation` 6,5% (este último some com o cache de locais do PR #4).

### Ordem translúcida fixa (`sodium.translucent_sort`, ligada)

- **O problema.** A cada bloco que a câmera anda, o vanilla reordena os quads translúcidos de até 15 seções visíveis: uma ordenação por distância dos centros num worker e um upload de índices na render thread (no Só DX12, mais uma chamada JNI). Ele faz isso seja qual for o conteúdo da seção. Na superfície do mar, toda reordenação é desperdício.
- **O que o Direct faz agora.** Ao montar a seção, o Direct olha a geometria translúcida (tipos `NONE` e `STATIC_NORMAL_RELATIVE` do Sodium):
  - **Um plano só** (mar, lago, um vidro isolado): nenhuma ordem muda a imagem. A seção mantém a ordem do vanilla e nunca é reordenada.
  - **Planos paralelos** (gelo sobre água, pisos de vidro): o Direct grava uma ordem que vale de qualquer posição da câmera. As faces voltadas para `+n` vão do plano mais baixo ao mais alto; as voltadas para `−n`, do mais alto ao mais baixo. A seção também nunca é reordenada.
  - **Qualquer outra coisa** (janelas, blocos de vidro, água corrente em rampa) continua com o vanilla.
- **Por que é exato.** A camada translúcida usa back-face culling. Em planos paralelos, uma face voltada para `+n` só aparece com a câmera do lado `+n` do plano dela, e ao longo de qualquer raio o plano de `d` maior é o mais próximo. Duas faces visíveis voltadas para lados opostos deixam a câmera entre os planos, e nenhum raio passa pelas duas. A ordem por distância dos centros, a do vanilla, pode errar nessas sobreposições; esta não erra.
- **Ganho esperado.** Menos trabalho de ordenação e upload ao andar perto de água. As 15 vagas por bloco passam a ir para as seções que de fato precisam de nova ordem, então a translucência perto da câmera fica correta mais rápido. Não espero diferença de FPS fora de cenas com muita água ou vidro.
- **Quando fica desligada.** Com Raydiance, Iris ou Oculus, porque packs podem mover os vértices da água (ondas). Também fica desligada quando um resource pack troca `rendertype_translucent.json` ou `.vsh`; a checagem é refeita a cada recarga. Sodium e Embeddium já fazem isso.
- **Testes.** `TranslucentSortTest` lança raios contra 400 seções aleatórias de planos paralelos (alinhados e inclinados), de câmeras aleatórias. Ao longo de cada raio, as faces atingidas têm que estar na ordem de trás para frente; uma ordem invertida falha o teste. Também há casos de mar, gelo sobre água, quads degenerados, dobrados e não planares. `OptimizationMixinTargetsTest` confere os alvos no bytecode do 1.21.1.

**Diagnóstico:** `-Ddirect.translucentSortDebug=true` registra a cada 20 s quantas malhas ficaram `none`, `static` e `dynamic`, e quantas reordenações foram puladas.

**Medido (08/12/2026, UHD 630, `5296931`, rota de exploração sobre oceano morno).** FPS empatado: 181,5/187,8 desligado, 183,0/183,2 ligado. Puladas 1.250–2.415 reordenações a cada 20 s. Malhas por 20 s: `none` 97–186, `static` 0–8, `dynamic` 287–696 (contam seções que nunca ficam visíveis). Imagem igual; a cena de vidro (piscina, gelo sobre água, pisos de vidro empilhados, paredes e painéis) saiu idêntica pixel a pixel.

### `ExecuteIndirect` contra desenho direto no terreno DX12

- **O que muda.** `-Ddirect.dx12.executeIndirect=false` grava um `DrawIndexedInstanced` por grupo de faces, no lugar do `ExecuteIndirect` (o padrão). `=true` força o indireto. O log registra a escolha.
- **Por que testar.** O Sodium envia o terreno com multi-draw direto. No caminho GL do Direct, o indireto foi o mais lento na UHD 630: 1,75 ms contra 1,22 ms de GPU para os mesmos desenhos ([terreno-gl.md](terreno-gl.md)).
- **O que nunca foi medido.** No DX12, o comando indireto do Direct troca VB, IB e constantes a cada desenho, e as duas formas nunca foram comparadas nessa GPU. A opção `useExecuteIndirect` já existia no painel. A chave serve só para o A/B no harness.
- **Medido (08/12/2026, Só DX12 + Lus, vista fixa).** Empate: 95,0/94,1 FPS com o indireto, 94,9/94,9 sem; GPU das listas do backend 4,06–4,18 ms nos dois. Nessa GPU, trocar VB/IB por comando não custa o bastante para justificar os draws em região no DX12.

### Chaves `-D` para as otimizações

- **O que fazem.** `-Ddirect.opt.<chave>=true|false` sobrepõe `config/direct-optimizations.properties`, e `-Ddirect.opt.enabled=false` desliga todas. Por exemplo: `-Ddirect.opt.sodium.fog_occlusion=false` e `-Ddirect.opt.iris.batched_entities=true`.
- **Limite.** A chave não passa por cima de um mod instalado que já faz a mesma coisa ou que é incompatível.
- **Log.** O motivo aparece no log `Direct optimizations` do início.

## Como medir (A/B no harness)

Mesmo mundo, mesma rota e execuções alternadas (A, B, B, A), com `docs/bench/run-case.ps1 -JvmArgs ...`:

| Técnica | Cena | A | B |
| --- | --- | --- | --- |
| Fog occlusion | Nether ou debaixo d'água, sem Raydiance | `-Ddirect.opt.sodium.fog_occlusion=false` | sem chave |
| Entidades em lote | Muitas entidades (fazenda), GL e Só DX12 | `-Ddirect.opt.iris.batched_entities=false` | sem chave (e `-Ddirect.batchingDebug=true` numa execução) |
| `ExecuteIndirect` | Só DX12 + Lus, rota fixa | sem chave | `-Ddirect.dx12.executeIndirect=false` |
| Ordem translúcida fixa | Rota de exploração sobre o mar, sem Raydiance | `-Ddirect.opt.sodium.translucent_sort=false` | sem chave (e `-Ddirect.translucentSortDebug=true` numa execução) |

Registrar FPS, p95 e p99 das janelas 2 e 3 e as linhas de diagnóstico (`Direct batched entities`, `Direct static translucent sort`). A regra do projeto vale: só fica ligado por padrão o que ganhar acima da variação.

## O que ainda falta, em ordem sugerida

1. **Medições:** feitas em 08/12 (acima). Fog occlusion e lote ganham; `ExecuteIndirect` e ordem translúcida empatam no FPS.
2. **Draws sem troca de VB/IB no DX12, como as regiões do Sodium.** Adiado: o A/B do `ExecuteIndirect` empatou, então a troca de VB/IB não pesa nessa GPU.
3. **Reordenação translúcida por cruzamento de planos (GFNI, D06).** Os tipos `NONE` e `STATIC` já entraram. Falta o `DYNAMIC`: reordenar uma seção só quando a câmera cruza um dos planos dela, no lugar do gatilho de 1 bloco do vanilla.
4. **Estimadores de build e upload (D03).** Primeiro medir a latência entre a seção ficar suja e aparecer. A medição já existe: `-Ddirect.sectionLatency=true` (rota de exploração e edição de blocos, ver `tarefa.md`).
5. **Meshing próprio.** Maior ganho em exploração, e o maior trabalho. O Direct empacota em cima do `SectionCompiler` vanilla.

## Raydiance

O Raydiance não desenha terreno nem entidades. Ele monta o pack e entrega as fontes ao Direct, que executa tudo. As técnicas do Iris que cabem no lado do pack já estão lá:
- passes só quando a opção os usa (`whenAny`);
- buffers com escala e `clear` declarados;
- histórico só onde o pack pede;
- recorte de sombra (PR #1 do Raydiance, no caminho GL).

As duas técnicas do Iris que faltavam (lote de entidades e fog occlusion com pack desligado) são do renderizador, e por isso entraram no Direct. O fog occlusion fica desligado com o Raydiance instalado, como o Iris faz com shaderpack. Para ligar com o Raydiance sem pack ativo, falta um sinal público do Raydiance para o Direct dizendo que nenhum passe lê a profundidade. É uma mudança de API, deixada para depois.

## Limites

- Nada foi medido no jogo nesta sessão: sem GPU e sem Minecraft na nuvem. O CI compila e roda os testes unitários e os de alvo dos mixins; os testes gráficos (`graphicsTest`) precisam da máquina do usuário.
- Os percentuais do fog occlusion são de uma simulação de visibilidade, não de FPS.
- Nenhum código do Sodium, Iris ou ImmediatelyFast foi copiado; as técnicas foram reimplementadas a partir da descrição e do comportamento.
