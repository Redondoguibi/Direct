# Terreno OpenGL do Direct e DX12 em espera sem shaders (23/11/2026)

## Pergunta

O usuário mediu cerca de 130 FPS com o Sodium sozinho, sem shaders, e cerca de 90 com o Direct sozinho.

## Diagnóstico

As medições usaram o harness de sempre (`docs/bench/run-case.ps1`) com os seguintes parâmetros:
- **Mundo e máquina:** mundo `bench`, UHD 630, 1080p, distância 12.
- **Mods:** sem Raydiance.
- **Execuções:** alternadas.
- **Métrica:** FPS das janelas 2 e 3.

| Configuração | FPS | p95 | p99 |
| --- | ---: | ---: | ---: |
| Vanilla | 247 | 8,9 ms | 10,1 ms |
| Sodium | 315 | 6,4 ms | 8,6 ms |
| Direct, DX12 desligado | 266 | 5,7 ms | 6,7 ms |
| Direct, só DX12 (fase 3) | 147 | 11,5 ms | 13,2 ms |
| Direct híbrido (terreno DX12 ligado, sem pack) | 45–67 | — | — |

Sem pack, o terreno DX12 só custa:
- **Composite:** a imagem do terreno precisa ser composta no OpenGL a cada quadro.
- **Esperas:** o render thread espera o DX12 em toda troca entre as duas APIs.

Os 90 FPS do usuário são o modo híbrido.

O perfil do quadro com o DX12 desligado (`-Ddirect.gpuProfile=true`, detalhado abaixo) mostrou as duas metades. Os dois quadros são limitados pela GPU: 94% de uso no Direct e 96% no Sodium, pelo contador de GPU do Windows.

**GPU, 4,06 ms por quadro no total:**
- terreno sólido: 1,18 ms;
- terreno cutout: 0,36 ms;
- apresentação: 0,75 ms;
- cópia para a tela: 0,52 ms;
- GUI: 0,45 ms;
- translúcido: 0,20 ms.

O Sodium só muda o terreno, e o terreno dele custa perto de 0,8 ms.

**CPU (JFR):** 19% do render thread ia para o `glDrawElements` do terreno (um por seção), mais 3,5% em trocas de VAO. O Sodium passa 24% do tempo esperando a GPU num fence.

## O que mudou

### 1. DX12 em espera sem shaders

Com `enableDx12Preview` ligado, o Direct só desenha o terreno em DX12 quando algo o usa. Conta como uso qualquer um destes:
- programas de terreno de um pack;
- passes de mundo, pedidos no último segundo;
- passes de extensão;
- efeitos de terreno ou de material;
- `dx12Translucency`;
- o modo só DX12;
- o modo de sobreposição de diagnóstico;
- a opção nova `dx12TerrainWithoutShaders`, que fica desligada por padrão. No painel, ela está em Avançado, como "Terreno DX12 sem shaders".

Sem nenhum uso, o quadro vai inteiro para o OpenGL, e o status mostra "Terreno OpenGL • DX12 em espera sem shaders".

As malhas continuam capturadas e enviadas ao DX12. Um pack ligado depois é desenhado em DX12 desde o primeiro quadro. Já a seleção por seção (quatro consultas de camada por seção visível) só roda quando há uso. Também deixam de rodar no modo de espera:
- os `glFlush` por estágio;
- o atlas;
- o lightmap;
- a submissão do quadro DX12.

### 2. Terreno OpenGL (`direct.gl_terrain`)

Enquanto o terreno DX12 não está em uso, as camadas sólida, cutout-mipped e cutout são desenhadas por um caminho OpenGL próprio. É a técnica do renderizador de chunks do Sodium, reimplementada sobre o vanilla 1.21.1. É uma opção de `config/direct-optimizations.properties`, pulada se Sodium, Embeddium ou Rubidium estiverem instalados.

- **Vértice de 20 bytes** (o vanilla usa 32). Composição:
  - posição em três `ushort`, com passos de 1/2048 de bloco a partir de −8, cobrindo [−8, 24) por seção;
  - luz de bloco e de céu num `ushort`;
  - cor RGBA8 inalterada;
  - UV em dois `float` inalterados, para a amostragem do atlas continuar exata em atlas grandes.

  O empacotamento roda nas threads de meshing (`SectionCompiler.compile`). Uma camada que não cabe (posição fora da faixa, luz acima de 255) fica com o vanilla.
- **Grupos por face.** Os quads são agrupados pela orientação exata, testada nos dois triângulos com as posições quantizadas, em sete grupos: +X, +Z, sem alinhamento, +Y, −Y, −Z, −X. Por quadro, um grupo que só tem faces de costas não é enviado. O teste de orientação é o mesmo do terreno DX12: um determinante homogêneo sobre a matriz de projeção vezes visão, que cobre o balanço da câmera.
- **Uma chamada por camada.** É um `glMultiDrawElementsBaseVertex` com um índice de quads compartilhado de 16 bits, no lugar de um envio de uniforme, uma troca de VAO e um desenho por seção. O deslocamento de cada seção é lido por `gl_DrawID` num storage buffer.
- **Shaders vanilla.** Os shaders são os `rendertype_solid`, `rendertype_cutout_mipped` e `rendertype_cutout` do 1.21.1, com `fog.glsl` e `light.glsl` embutidos. Só a entrada muda. O caminho fica desligado se um resource pack substituir qualquer um desses arquivos (o log diz qual).
- **Consistência.** A cópia compacta de uma camada é presa ao `VertexBuffer` vanilla no mesmo `upload` que o preenche, então sempre corresponde ao que o vanilla desenharia. Uma seção visível sem cópia é desenhada pelo vanilla na mesma passagem. Exemplos: arena cheia, malha fora da faixa, compilada antes de o caminho ligar. As seções compiladas antes são reconstruídas aos poucos, no máximo 24 por quadro e as mais próximas primeiro, como na ativação do DX12. Nunca há `allChanged`, que trava o jogo.
- **Uma passagem por quadro.** A lista visível do vanilla é quase toda de seções de ar. Ela é filtrada uma vez por quadro com `hasNoRenderableLayers` e uma máscara de camadas guardada no `CompiledSection`, e os três buffers de cada seção ficam guardados no `RenderSection`. Antes, as três camadas percorriam a lista inteira e consultavam o conjunto de camadas de cada seção, o que dava **26% do render thread**.
- **Falha.** Um erro de desenho desliga o caminho pelo resto da sessão. O vanilla assume sem reconstruir nada, porque os buffers dele continuam preenchidos.

## Decisões medidas

Cada linha é uma execução com o perfil de GPU ligado (o perfil custa alguns FPS). A GPU do terreno é a soma das camadas opacas.

| Variante | FPS | GPU do terreno opaco | Desenhos |
| --- | ---: | ---: | ---: |
| Vanilla | 257 | 1,49 ms | um por seção e camada |
| `glMultiDrawElementsIndirect` (primeira versão) | 262 | 1,75 ms | 568 |
| Um `glDrawElementsInstancedBaseVertexBaseInstance` por desenho | 294 | 1,43 ms | 568 |
| Indireto sem culling de faces | 256 | 1,90 ms | 564 |
| `glMultiDrawElementsBaseVertex` + `gl_DrawID`, juntando lacunas até 256 quads | 290 | 1,34 ms | 569 |
| O mesmo, lacunas até 32 quads | 299 | 1,22 ms | 667 |
| **O mesmo, sem juntar lacunas (padrão)** | **303** | **1,22 ms** | 744 |

- **Indireto é o mais lento na Intel.** Cada comando indireto faz a GPU parar para ler os parâmetros, e com cerca de 570 comandos por camada isso apaga o ganho. Fica como diagnóstico (`-Ddirect.glTerrainDraw=indirect|loop`).
- **Não juntar lacunas.** Com desenhos diretos, um desenho a mais sai mais barato que sombrear faces de costas. O DX12 continua juntando até 256 quads, porque lá cada desenho custa mais.
- **Ordenar as seções por distância não ajudou:** 326 FPS contra 331 sem ordenar. A lista vanilla já vem quase de perto para longe, e a ordenação foi removida.

### Driver Intel: buffer indireto redefinido

No driver da UHD 630 (31.0.101.2140), um buffer de comandos indiretos que já foi lido por um desenho falha com `GL_INVALID_OPERATION` em todo `glMultiDrawElementsIndirect` seguinte depois de ser redefinido com `glBufferData`. O primeiro desenho funciona e os outros não. O `GlTerrainRenderTest` reproduz o problema. Por isso:
- o anel de comandos indiretos e o anel de deslocamentos são criados uma vez e só escritos com `glBufferSubData`;
- um quadro maior que o anel ganha um buffer novo.

Na versão com `glBufferData`, o jogo gerava cerca de 2,4 erros por quadro e o terreno não aparecia.

## Verificação

- **`GlTerrainRenderTest` (graphicsTest):** desenha a mesma seção aleatória numa janela OpenGL oculta, duas vezes. A primeira é como o vanilla: vértice BLOCK, shaders vanilla e um `glDrawElements` com `ChunkOffset` por seção. A segunda é pelo caminho do Direct, com `baseInstance` e também com `gl_DrawID`. São duas seções, quatro vistas, camada sólida e cutout, com névoa, lightmap e modulador de cor. **Nenhum pixel difere** além de uma unidade por canal. O teste também registra o comportamento do driver descrito acima.
- **`GlTerrainLogicTest`:** cobre três partes.
  - Agrupamento e ordem do empacotador, recusas (fora da faixa, NaN, luz acima de 255) e as pontas da faixa.
  - O alocador da arena, com 20 mil operações aleatórias sem sobreposição.
  - O culling, com 2000 câmeras aleatórias contra a força bruta: nenhum grupo que pode estar de frente é cortado, e grupos claramente de costas são.
- **`OptimizationMixinTargetsTest`:** confere os alvos contra o bytecode do jogo:
  - o único `isEmpty` do laço de desenho;
  - o `dispatchRenderStage` do fim da camada;
  - o `upload` de `uploadSectionLayer`;
  - o único `hasBlocks.add`, antes de `setCompiled`;
  - os campos usados.
- **No jogo:** todos os mixins aplicam, sem erro de GL no caminho. A suíte completa tem 86 testes unitários e 58 de gráficos, todos passando.

## Resultado

As execuções alternaram as configurações no mesmo harness e foram feitas sem perfil de GPU. A tabela mostra as janelas 2 e 3 de duas rodadas, quatro janelas no total.

| Configuração, sem shader | FPS por janela | Média | p95 | p99 |
| --- | --- | ---: | ---: | ---: |
| Direct, terreno vanilla (rodada anterior) | 280 / 281 / 282 / 286 | 282 | 5,3 ms | 5,9 ms |
| **Direct, terreno OpenGL (DX12 desligado)** | 322 / 326 / 325 / 327 | **325** | 5,1 ms | 6,1–6,2 ms |
| **Direct, DX12 ligado, sem pack (em espera)** | 325 / 314 / 318 / 322 | **320** | 5,0–5,2 ms | 5,8–6,4 ms |
| Sodium 0.8.13 sozinho | 328 / 329 / 327 / 323 | **327** | 6,1–6,2 ms | 8,3–8,7 ms |

- **Terreno OpenGL.** Ganha 15% sobre o terreno vanilla.
- **DX12 em espera.** É o caso do usuário. Antes rodava a 45–67 FPS no harness; agora roda a 320.
- **Contra o Sodium.** Na média é um empate técnico: −0,6% nesta rodada, +1,3% na anterior (331 contra 327). Na cauda o Direct é melhor, com p95 17% menor e p99 27% menor.

Uma rodada feita enquanto outro jogo usava a GPU (Roblox aberto) foi descartada: todos os casos caíram para 120–250 FPS, com picos de 200 ms.

## Limites

- **Uma cena e uma máquina:** UHD 630, janela oculta, sem VSync. Na instância do usuário, a proporção pode ser outra.
- **Só três camadas.** O translúcido e o tripwire continuam vanilla.
- **Memória.** A cópia compacta soma 20 bytes por vértice opaco aos 32 do vanilla, que continuam enviados para servir de reserva. Com DX12 ligado e em espera, a malha também fica no DX12.
- **Requisitos.** O caminho precisa de OpenGL 4.3 com `ARB_shader_draw_parameters`. Sem `gl_DrawID`, ele desenha seção por seção. Sem 4.3, fica com o vanilla.
- **Arena.** Começa com 64 MiB e cresce até 1 GiB. O que não couber fica com o vanilla.
- **Imagem.** A posição quantizada em 1/2048 de bloco pode deslocar em menos de meio pixel modelos com coordenadas fora da grade (plantas com deslocamento aleatório, elementos girados). Os blocos comuns ficam em múltiplos de 1/16, que são exatos.
