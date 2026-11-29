# Direct — Tarefa de evolução de desempenho

> Especificação de implementação para um agente de programação. Base auditada: Direct 1.9.7, Minecraft Java 1.21.1, NeoForge 21.1.265. A versão e o estado dos arquivos podem ter mudado: confirme no workspace antes de trabalhar.

## Objetivo

Evoluir o Direct como renderizador de alto desempenho, especialmente em modpacks pesados, exploração e shaderpacks. Priorize FPS real, estabilidade do frame time, latência de reconstrução de chunks, eficiência de memória e compatibilidade. O diferencial do projeto deve continuar sendo a arquitetura DirectX 12 e o caminho OpenGL otimizado, não a quantidade de mixins adicionados.

Implemente as tarefas em ordem de prioridade, em etapas independentes e verificáveis. Não se limite a criar um plano: examine o código, implemente soluções efetivas e valide-as. Se uma tarefa já estiver feita, confirme a implementação e aproveite-a; se não houver ganho demonstrável ou a solução provocar regressão, registre a evidência e não force sua inclusão.

## 0. Contexto e restrições

- Trabalhe na cópia correta do Direct Group; confirme `gradle.properties`, estado do Git e instruções locais. Preserve alterações preexistentes.
- O mod tem código Java/Mixins, JNI e backend gráfico C++/D3D12/OpenGL. Não concentre toda otimização em uma única camada.
- Direct e Raydiance são independentes. Preserve essa independência; qualquer alteração necessária no Raydiance deve ser tratada como integração separada, sem introduzir dependência obrigatória ou acoplamento circular.
- Preserve a qualidade visual, comportamento vanilla, compatibilidade com resource packs e segurança de threading. Não ganhe FPS reduzindo qualidade, distância de renderização, sombras, resolução ou frequência de simulação por padrão.
- Preserve fallback funcional em hardware, drivers e mods incompatíveis. Não dependa obrigatoriamente de recursos exclusivos de GPUs modernas.
- A UHD 630 é uma plataforma de referência importante. Priorize compatibilidade com iGPU/UMA, baixa largura de banda e CPU de poucos núcleos. Não presuma que uma técnica rápida em NVIDIA ou AMD será rápida nela.
- Não copie código de terceiros sem verificar a licença da versão exata e sua compatibilidade com a MPL-2.0 do Direct. Prefira implementação original baseada em conceitos, preservando atribuições exigidas.
- Não faça refatoração cosmética, substituição massiva de arquitetura ou novas dependências sem justificativa técnica. Não crie configurações para cada detalhe interno: mantenha opções úteis e defaults seguros.
- Não modifique mundos, modpacks instalados, arquivos do usuário ou outros projetos como efeito colateral. Use os ambientes de teste existentes.

## 1. Baseline: não repetir trabalho

O Direct já possui recursos que precisam ser preservados ou aprofundados, não reimplementados:

- Renderizador OpenGL de terreno com vértices compactos, agrupamento por faces e multi-draw.
- Renderizador de terreno DX12 com arena, culling de faces, filas de upload e chamadas indiretas (`ExecuteIndirect`).
- Culling angular do grafo de visibilidade, culling de entidades por seção e animação seletiva de texturas.
- Cache de cores do céu/biomas e amostragem de biomas durante meshing; otimização de partículas ambientes.
- Otimização de modelos de itens planos e lookups de partes de modelos animados.
- Otimizações de estruturas de entidades, deduplicação multipart/BlockState e prioridades de threads.
- Gating de mixins e desativação de recursos quando outro mod já os fornece.
- Profilers, métricas e harness de benchmark existentes.
- Culling de shadow casters, timers de passes e trabalho anterior para reduzir cópias/interoperabilidade.
- Rota Só DX12 sem D3D11On12, com fallback; no híbrido, não remover a ponte sem evidência de melhoria.
- OpenGL pode assumir a apresentação quando o DX12 está ocioso.

Âncoras úteis (busque os equivalentes caso os nomes tenham mudado):

- `src/main/java/com/redondoguibi/direct/PendingUploadQueue.java`
- `TerrainMeshStore.java`, `TerrainOwnership.java`, `TerrainFrameView.java`, `TerrainBufferPacker.java`
- `optimization/GlTerrain.java`, `GlTerrainArena.java`, `GlTerrainPacker.java`, `OptimizationSettings.java`, `OptimizationMixinPlugin.java`
- `compat/DirectMixinPlugin.java`, `compat/mixin/FlywheelShaderPackMixin.java`
- `backend/Dx12BackendNative.java`, `NativeDx12.java`, `Dx12GlInterop.java`, `RendererMetrics.java`, `GpuStageProfiler.java`
- `src/main/cpp/dx12_backend.cpp`, `dx12_gl_interop.cpp`, `terrain_packer.cpp`, `shadow_culling.h`

## 2. P0 — Correção, compatibilidade e gargalos arquiteturais

### [ ] D01 — Compatibilidade por capacidade, não apenas por modid

- Auditar `DirectMixinPlugin`, `OptimizationMixinPlugin` e integrações de Sodium, Embeddium, Iris, Create/Flywheel e Raydiance.
- Separar conflitos reais de renderização das otimizações independentes que podem coexistir. Desativar apenas os hooks incompatíveis, mantendo o caminho seguro.
- Detectar dependências ausentes, versões incompatíveis, capacidades efetivas do driver e pipeline ativo; diagnosticar claramente por que um modo/recurso foi desativado.
- Não simular classes/APIs ausentes para contornar dependências de terceiros. O crash anterior de Iris sem Sodium, se ainda reproduzível, deve ter diagnóstico correto; não atribuir automaticamente a causa ao Direct.
- Verificar transições de modo, entrada/saída de mundo, reload de recursos, troca de pack, resize, alt-tab e encerramento.
- Aceite: não introduzir crash, corrupção gráfica, dupla aplicação de mixins ou perda silenciosa de funcionalidade. Testar combinações representativas e fallback.

> **Status (2026-11-27): parcial, implementado e validado para Flywheel/Create.**
> - Problema: `FlywheelShaderPackMixin` é `@Pseudo` com `defaultRequire 0`. Num Flywheel sem `ShadersModHelper.isShaderPackInUse()Z`, o hook falharia em silêncio, o Flywheel continuaria desenhando pelo próprio OpenGL (invisível no Só DX12) e `OptimizationMixinPlugin` ainda ativaria `animate_visible_textures` achando que o Flywheel estava "off".
> - Correção: `Dx12Mode.flywheelUnsupported()` lê o class file do Flywheel instalado (`ModFile.findResource`) e confere o método estático `()Z` com um leitor próprio da tabela de métodos (sem depender da versão do ASM). Sem o contrato, o Só DX12 fica no híbrido com conflito `flywheel <versão>` no log e no painel. `DirectFlywheelMixinPlugin.postApply` registra quando o hook é aplicado.
> - Evidência: `Dx12ModeTest` (5 testes, inclui classes sintéticas sem o método, com assinatura errada ou não estático, e bytes inválidos); checagem positiva no `ShadersModHelper.class` real do Flywheel 1.0.6 (Create 6.0.10); caso `d01-fw` no jogo: Só DX12 ativo, log `Flywheel switched to its 'off' backend (FlywheelShaderPackMixin applied ...)`, sem erros do Direct.
> - Auditado sem mudança: `DirectMixinPlugin` desliga os hooks de terreno com Sodium/Embeddium/Iris/Oculus/OptiFine, e com eles o renderizador do Direct também fica indisponível (`DirectEnvironment`), então não há hook útil a manter. As otimizações independentes já são decididas por feature em `OptimizationSettings`. O ramo "Flywheel não suportado" só foi testado em unidade, não no jogo.
> - Pendente: transições de modo, reload de recursos/pack, resize, alt-tab e encerramento com mods representativos.

### [ ] D02 — Reduzir sincronização e transferências no caminho gráfico

- Reavaliar o estado atual de filas DX12, fences, ownership, GL/DX12 e D3D11On12. Usar métricas existentes antes de alterar o pipeline.
- Isolar esperas necessárias de waits redundantes, serialização Java/JNI, drenagens de filas, cópias de textura/targets, recreação de recursos e dependências entre o backend e o terreno.
- Se o perfil justificar, experimentar uma direct queue compartilhada com gravação de listas independente; evitar ping-pong de ownership e manter dependências explícitas.
- Consolidar a autoridade de texturas/targets e reutilizar recursos. Evitar ida e volta entre APIs para dados que já estão no lado correto.
- Ajustar ring de frames/slots, backpressure e pacing sem aumentar desnecessariamente latência de input.
- Aceite: reduzir tempo do caminho crítico ou p95/p99 mantendo imagens e sincronização corretas. Não considerar reduzir o número de fences ou cópias um sucesso por si só.

> **Status (2026-11-28): medido. Sem ganho disponível na sincronização; a instrumentação foi mantida.**
> - Instrumentação nova no backend (`dx12_backend.cpp`, log `Direct DX12 backend sync` a cada 600 quadros): espera do CPU pela fence do slot, tempo dentro de `Present`, intervalo de GPU do primeiro ao último list do quadro e GPU ociosa entre quadros.
> - Só DX12 + Lus, UHD 630, 1920×1061, câmera parada: quadro de 10,9 ms; intervalo de GPU de 10,85 ms; 0,03 ms ociosos entre quadros; CPU espera o slot 5,65 ms e passa 0,3 ms no `Present`. Na GPU: listas do backend 4,3 + passes do pack 2,7 + terreno ~3,1 = ~10,1 ms. Na exploração: quadro de 12,3–12,7 ms com intervalo de GPU de 12,2–12,5 ms.
> - Conclusão: o caminho é limitado pela GPU, que fica ocupada o quadro inteiro. As bolhas entre as duas filas somam no máximo ~0,75 ms por quadro (~7%), parte delas trocas de fila legítimas. Uma fila compartilhada ou menos fences não reduziria o tempo crítico de forma mensurável. O que pesa é trabalho de GPU, em especial o export da cena (1,4–1,7 ms, passe de tela cheia que inverte as linhas para o pack) e o blit do present (0,8 ms). Os dois ficam para a D12.

## 3. P1 — Terreno, meshing, streaming e submissão

### [ ] D03 — Agendador adaptativo de reconstruções e uploads

Referência conceitual: Sodium (`RenderSectionManager`, estimadores de custo/tamanho e agendamento).

- Manter coalescência, ownership e descarte de tarefas obsoletas; evoluir o FIFO/limites fixos para uma política adaptativa.
- Estimar tempo de build e upload por tipo de trabalho, bytes e complexidade usando dados reais (ex.: EWMA/estimadores robustos).
- Priorizar seções visíveis, próximas, recém-editadas, relevantes para a direção/velocidade da câmera; aplicar aging para impedir starvation.
- Ajustar orçamento por frame time observado, backlog e pressão de memória. Preservar limites máximos de segurança; evitar oscilações.
- Publicar rebuilds próximos imediatamente quando prontos e seguros, sem aguardar atualização global desnecessária de visibilidade.
- Aceite: menos stutter e menor latência até aparecerem chunks/blocos editados, sem buracos, pop-in incorreto, deadlock ou aumento excessivo de memória.

> **Status (2026-11-28): baseline medido; nada implementado ainda.**
> - Harness: o `benchfps` 1.1.0 (`docs/bench/benchfps`, script `docs/bench/build-benchfps.ps1`) ganhou `-Dbenchfps.route=explore`. O jogador voa em espectador, em linha reta, a 11 blocos/s; a posição depende do número de ticks, então todas as pilhas veem o mesmo trajeto. O CSV ganhou p99.9, quadro máximo, quadros acima de 50 ms, rota e posição.
> - Só DX12 + Lus, exploração (5 rodadas de 3×60 s): 76–95 FPS, p99 23–29 ms, 1–16 quadros acima de 50 ms por janela. Duas travadas de ~1 s apareceram numa rodada e não se repetiram nas outras quatro, sem causa encontrada (GC ≤ 30 ms; o JFR não gravou nesse harness, nem com `dumponexit` nem com `duration`). O servidor integrado atrasa até 2,3 s gerando terreno.
> - Upload no Só DX12: ~520–640 ms por 60 s (~0,1 ms por quadro) e fila pendente vazia em todas as amostras. Um orçamento adaptativo de upload não tem o que ganhar nessa cena. O agendamento que importa é o de compilação do vanilla.
> - Próximo passo: medir a latência entre a seção ficar suja e aparecer (por seção, p50/p95) antes de mudar a prioridade de compilação.

### [ ] D04 — Arenas gráficas eficientes e staging

- Auditar a fragmentação do first-fit em `GlTerrainArena`, a expansão/cópia de buffers e alocadores DX12.
- Experimentar arenas paginadas/segmentadas por região, pools de blocos por tamanho e separação de geometria estática/dinâmica quando os dados justificarem.
- Empregar staging persistentemente mapeado quando suportado; manter fallback de `glBufferSubData` e caminhos adequados ao driver.
- Proteger reutilização de ranges e rings por fences; não escrever em memória ainda usada pela GPU. Evitar espera global e cópia integral desnecessária.
- Investigar compactação incremental, limites de residência, pressão de VRAM/UMA e política de crescimento/encolhimento. Em UHD 630, medir também custo de largura de banda; não presumir que uma heap específica será sempre melhor.
- Aceite: reduzir picos de CPU/upload, fragmentação e falhas de arena em exploração e rebuilds intensivos, sem vazamentos nem uso de offsets inválidos.

> **Status (2026-11-27): parcial. A arena GL foi implementada e validada em simulação, sem regressão no jogo; o ganho no jogo ainda não foi medido.**
> - `GlTerrainArena`: first-fit linear trocado por best-fit indexado por tamanho (`LongRBTreeSet` de `tamanho<<32|início`), O(log n) por alocação e liberação, com empate no menor offset. `release` passou a rejeitar sobreposição com um range livre seguinte antes de alterar a contabilidade. O resumo de diagnóstico mostra o maior range livre.
> - Simulação de exploração (janela deslizante de 25×25 colunas, 200 rebuilds por passo, 3 sementes): mesmo número de crescimentos do buffer (3), pico de fragmentos livres 6.350 → 3.400 e tempo por operação ≈25 µs → ≈0,8 µs.
> - Testes: `GlTerrainLogicTest` com best-fit, sobreposição e comparação diferencial contra referência força-bruta (20.000 passos); `GlTerrainRenderTest` (graphicsTest) passa.
> - Jogo, cena GL estática (2×60 s): antes 200/254 FPS, p99 13,0/8,3 ms; depois 203/265 FPS, p99 13,0/8,0 ms. Dentro do ruído: a cena tem 1 fragmento livre, então ela só confirma ausência de regressão.
> - Jogo, rota de exploração GL (2 rodadas por variante, 3×60 s, jars com a mesma instrumentação `-Ddirect.glTerrainDebug=true`). Tempo de alocação na render thread nos últimos 20 s: first-fit 138 e 424 ms, best-fit 19,6 ms. O first-fit piora conforme a arena fragmenta; o best-fit fica estável em 12–35 ms a cada 20 s. Fragmentos no fim: 1.370/1.761 contra 1.102. A capacidade final é igual (215 MiB). O FPS por janela variou entre 155 e 233 nas duas variantes, porque a geração de terreno domina o ruído. Fica comprovada a redução de CPU, não um ganho de FPS.
> - Não feito: staging persistente, alocadores DX12, compactação e política de encolhimento.

### [ ] D05 — Cache de batches e comandos de desenho

- Evoluir o multi-draw GL e o `ExecuteIndirect` existente, sem duplicar o pipeline.
- Cachear batches por região, passe, material/layout, visibilidade e versão dos buffers; invalidar somente quando mudar a dependência.
- Reutilizar comandos, offsets, descriptors e bindings estáveis. Evitar reconstruir listas completas quando só uma região mudou.
- Respeitar a ordenação de transparência, mudanças de shader e lifetime dos recursos. Invalidar corretamente em unload, compactação, reload e troca de modo.
- Avaliar separadamente GL multi-draw por base vertex e indirect na UHD 630: o código registra que indirect pode ser mais lento nesse driver.
- Aceite: menor tempo de preparação/submissão CPU sem aumentar GPU time ou causar desenhos de geometria obsoleta.

### [ ] D06 — Ordenação translúcida e classificação de materiais

- Investigar ordenação de transparência guiada por cruzamento de planos e mudanças relevantes da câmera, em vez de resort integral redundante.
- Separar quads estáticos, relações de ordenação estáveis e grupos que realmente exigem atualização; prever fallback para casos não suportados.
- Classificar materiais por alpha real somente se modelo, textura, animação e semântica do passe permitirem; preservar ordem de composição e compatibilidade com shaderpacks. Manter desabilitado para packs desconhecidos enquanto não validado.
- Aceite: redução de tempo de sort/meshing e blend desnecessário; água, vidro, superfícies cruzadas, transparência de mods e resource packs corretos.

> **Correção encontrada pela rota de exploração (2026-11-28): implementada e validada.** A otimização da ordenação continua não iniciada.
> - Bug: no Só DX12, seções translúcidas (água, vidro) sumiam durante a exploração (`cannot draw core/rendertype_translucent (native draw failed: index count beyond index buffer)`, 3–64 desenhos por 600 quadros, em 2 de 2 rodadas de baseline). No vanilla 1.21.1, o buffer de um `ResortTransparencyTask` iniciado antes de um rebuild pode entrar na fila de uploads depois da malha nova, ainda com a contagem de quads antiga. O OpenGL lê além do buffer em silêncio; o desenho nativo recusa a seção inteira.
> - Correção: `Dx12Shadow.uploadIndices` ignora um buffer reordenado cujo tamanho não seja `indexCount × bytes do tipo` da malha atual e mantém os índices válidos dela até a próxima reordenação (log uma vez). Pelo bytecode do 1.21.1, `MeshData.SortState` herda o tipo de índice do `DrawState`, então uma reordenação da malha atual sempre passa.
> - Evidência: `StaleResortTest` (2 testes); 3 de 3 rodadas de exploração com a correção sem nenhum desenho translúcido perdido, cada uma com 1 buffer obsoleto ignorado.

### [ ] D07 — Meshing e snapshots de dados

- Examinar o hot path de compilação: alocações, acesso a BlockState, luz, biomas, modelos e emissão de vértices/índices.
- Evoluir a amostragem de biomas já existente com snapshots consistentes de seções e, se equivalentes, blur separável/cache local de amostras.
- Avaliar fila primitiva/bitsets para `VisGraph` e meshing incremental somente após identificar custo relevante.
- Otimizar emissão de geometria contígua e empacotamento quando não modificar precisão ou layout exigido.
- Evitar qualquer leitura assíncrona de estruturas mutáveis do mundo sem snapshot/contrato de threading.
- Aceite: menor custo/GC de meshing, com equivalência visual em bordas de biomas, mudanças de luz, reload e edição concorrente.

## 4. P1 — Renderização imediata e modpacks

### [ ] D08 — Batching avançado Java/JNI/C++ e estado gráfico

Referências conceituais: ImmediatelyFast, Iris e otimizações de render imediato do Sodium.

- Agrupar desenhos de entidades, partículas, block entities, HUD, itens e texto por RenderType e estado efetivo, respeitando dependências de ordem, profundidade, blend, stencil, framebuffer e comandos externos.
- Consolidar chamadas JNI em buffers de comandos compactos e reduzir alocações/serialização/deserialização; evitar batching através de barreiras semânticas.
- Manter state shadow com invalidação explícita, evitar rebinds de PSO/root signatures, descritores e uploads de uniforms idênticos.
- Avaliar atlas compatíveis de mapas/glifos, cache de texto de placas e emissão eficiente de cuboides/partículas somente quando o profiler mostrar oportunidade.
- Aceite: menos custo de CPU e draw setup em cenas com entidades, máquinas e HUD; não regredir transparência, armor trims, fontes, GUI de mods ou shaderpacks.

### [ ] D09 — Recuperar instancing do Flywheel/Create em Só DX12

**Importante:** o código auditado força o backend Flywheel para `off` nesse modo, fazendo Create recorrer à renderização convencional. Isso é funcional, mas perde seu instancing especializado.

- Mapear a versão efetivamente suportada do Flywheel e seus contratos de instancing, materiais, geometria, transforms, culling e lifecycle.
- Desenvolver, quando viável, um backend/adapter DX12 que preserve atualização incremental de instâncias, agrupamento de desenhos e animações, sem interceptar APIs instáveis desnecessariamente.
- Reutilizar estruturas do Direct, reduzir transferências por instance e evitar alocações/draws por bloco.
- Conservar o fallback convencional até o novo caminho comprovar correção; não ativar instancing indiscriminadamente com shaders incompatíveis.
- Validar em uma fábrica Create real: grande quantidade de eixos, engrenagens, belts, contraptions e máquinas animadas. Um mundo vazio apenas com Create instalado não valida esta tarefa.
- Aceite: melhora real em cena pesada, sem modelos/instâncias faltando, deformados ou com animação incorreta; compatibilidade híbrido/GL/DX12 e shaderpack conforme capacidades.

### [ ] D10 — Block entities e objetos estáticos

Referências conceituais: Enhanced Block Entities, EntityCulling e MoreCulling.

- Separar componentes estáticos de componentes animados/dinâmicos em block entities suportadas; pré-processar/reutilizar geometria estática em vez de reconstruí-la a cada quadro.
- Começar com objetos vanilla de contrato conhecido; preservar resource packs, modelos customizados, iluminação, animação e renderers de mods.
- Complementar culling por seção com oclusão mais precisa e conservadora, preferencialmente usando snapshots seguros. Nunca descartar entidade/BE que deva aparecer (incluindo sombras, emissivos, nametags e objetos grandes).
- Investigar culling exato de costas de molduras, pinturas e placas apenas quando visualmente equivalentes.
- Aceite: redução mensurável de custo em bases densas e objetos ocluídos; sem flicker, desaparecimento indevido ou problemas de concorrência.

## 5. P1/P2 — Shaderpacks e pipeline DX12

### [ ] D11 — Especialização por shaderpack e cache de pipeline

- Analisar o contrato Direct/Raydiance e os atributos, uniforms, samplers e render targets efetivamente consumidos pelos shaders.
- Especializar layout de vértices conforme atributos necessários; usar chave de cache composta por layout, pack/programa, pass, formato, flags e capacidades relevantes.
- Reutilizar descriptor tables/PSOs/pipelines válidos; investigar precache e compilação fora do caminho crítico quando a API e a segurança permitirem.
- Reutilizar buffers de constantes e evitar atualizações de uniforms redundantes com invalidação correta.
- Preservar fallback para packs não reconhecidos, shaders customizados e troca/reload do pack.
- Aceite: menor largura de banda e custo de CPU/GPU ou menos stutter na troca de pack, sem diferenças visuais indevidas.

### [ ] D12 — Render graph incremental e passes do mundo

- Reavaliar o caminho crítico de Lus, Solaris e Mellow no Só DX12 e híbrido; separar custo intrínseco do pack de overhead introduzido pelo Direct.
- Mapear dependências reais de leitura/escrita, lifetimes, estados e transições de recursos.
- Eliminar cópias e passes intermediários comprovadamente redundantes, reutilizar targets com lifetimes independentes, reduzir barriers conservando correção e explorar early-Z/overdraw quando adequado.
- Preservar profundidade, transparência, efeitos de água, sombras, pós-processamento, GUI e compatibilidade de packs.
- Considerar que o culling de shadow casters já foi implementado: reduzir mais draws só é prioridade se reduzir o tempo crítico; preservar casters fora do frustum que afetem sombras visíveis.
- Aceite: reduzir tempo real dos passes, não apenas o número de comandos. Sem alteração de preset, resolução ou efeitos para maquiar resultados.

> **Status (2026-11-29): parcial. Os passes do pack leem a profundidade direto da cena (Só DX12); ligado por padrão.**
> - Por que o export custava 1,4–1,7 ms: ele move 32,6 MB por quadro em 1920×1061, e não ~16 (lê cor e profundidade, grava as duas). Uma sonda temporária alternou variantes do passe quadro a quadro, na mesma sessão (300 quadros por variante em cada linha): completo 1,49–1,53 ms; só cor 0,69; só profundidade 0,70; gravar os dois sem ler 0,76–0,81; gravar só a cor 0,30; sem desenho 0,000; barreiras de cor, profundidade e ponte 0,011, 0,001 e 0,001. O timer não inclui espera: o piso é zero, e a espera da entrega entre filas acontece antes de a lista começar. A descompressão da profundidade também não aparece (ela custa o mesmo que a cor). O custo acompanha os dados movidos, o que combina com limite de banda (DDR4-2667 em dois canais, dividida com a CPU) e de preenchimento. A sonda não separa os dois.
> - Mudança: `exportWorldScene` exporta só a cor, e cada passe de mundo que lê `t1` usa uma variante compilada que lê a profundidade D32 da própria cena, com a linha espelhada (`height - 1 - y`, uma soma inteira). Não há filtro, então cada texel é o mesmo da cópia. `buildSceneDepthPasses` troca a declaração de `t1` por um objeto que só aceita `Load(int3)`. Qualquer outro uso (`Sample`, `[]`, `GetDimensions`, passar como argumento) deixa de compilar, e a reflexão confirma que nada mais lê `t1`. Se um passe não puder, o pack inteiro continua com a cópia, e o motivo sai no log `Direct DX12 last world pass`. Só vale no Só DX12 sem D3D11On12. O híbrido, o modo sombra e a transparência continuam exportando. `-Ddirect.dx12.sceneDepthInPlace=false` desliga (não há opção nova para o usuário).
> - Pular a gravação da profundidade quando o pack não a lê não ajudaria o Lus nem o Solaris: os dois a leem.
> - Imagem: `SceneDepthInPlaceTest` (4 testes) compara byte a byte a cena com a cópia e sem ela, com altura par e ímpar, e confere os bits contra a cena conhecida. Cobre compute, HDR, vértice próprio, leitura fora da borda, derivadas, usos que devem recusar e os passes reais do Lus e do Solaris (`DIRECT_TEST_PACKS`). Passou também com a camada de depuração do D3D12 (`DIRECT_TEST_D3D12_DEBUG=1`), sem mensagens além de falta de pipeline na biblioteca em disco. Com um erro proposital de uma linha, 2 dos 4 testes falham. No jogo, uma sonda temporária rodou os passes três vezes no mesmo quadro (cópia, direto, cópia) em 1920×1061: 169 quadros (104 Lus, 65 Solaris) sem nenhum pixel diferente nos 4 canais, e o controle também sem diferença. Para o Solaris, a sonda fixou o número do quadro, que ele usa no ruído.
> - Capturas de execuções separadas não servem para essa comparação. Elas diferem por horário, animações e itens soltos. Na cópia do mundo com horário, clima e drops congelados, `world-ground` e `world-breaking` ficaram idênticas em todos os pares. Nas cenas com animação, a comparação entre execuções não foi conclusiva; por isso a checagem no mesmo quadro.
> - Desempenho: Só DX12 + Lus, UHD 630, 1920×1061, distância 12, câmera parada, 3×60 s por rodada, mesmo jar, só a propriedade muda. Média por rodada; os dois primeiros registros dos timers (carregamento) saem em todas as rodadas.
>   - Jar original, 3 rodadas (duas delas intercaladas no bloco 1): 84,8 FPS (81,2–89,5), export 1,52 ms, present 0,87 ms.
>   - Bloco 1 (A desligado, B ligado; ordem A B B A A B, com o jar original no meio; Chrome em uso em parte dele): FPS 88,2 → 95,8 (+8,6%); p95 16,4 → 14,6; p99 19,8 → 17,9; export 1,47 → 0,67 ms; intervalo de GPU do quadro 11,13 → 10,24 ms. O ganho no p95/p99 não passou do desvio entre rodadas (1,84 e 2,71 ms). Pelo critério, isso ainda não bastava para ligar por padrão.
>   - Bloco 2, que decide (3 rodadas de cada lado, ordem B A A B B A, PC ocioso; critério fixado antes: ganho acima do maior desvio em FPS, p95, p99 e export, sem terceiro bloco):
>
> | | A (desligado) | B (ligado) | Diferença | Maior desvio |
> | --- | ---: | ---: | ---: | ---: |
> | FPS médio | 91,99 | 99,87 | +8,6% | 0,24 |
> | p95 | 14,75 ms | 13,16 ms | −10,8% | 0,20 ms |
> | p99 | 17,19 ms | 15,54 ms | −9,6% | 0,35 ms |
> | Export (GPU) | 1,451 ms | 0,634 ms | −56% | 0,018 ms |
> | Intervalo de GPU do quadro | 10,68 ms | 9,84 ms | −7,9% | 0,03 ms |
> | Passes do pack | 2,718 ms | 2,720 ms | igual | 0,003 ms |
> | Present | 0,754 ms | 0,751 ms | igual | 0,009 ms |
>
> - Testes (29/11, sem cache do Gradle): `gradlew build` com 99 testes unitários, 0 falhas e 1 pulado (`GlTerrainLogicTest.runsBridgeSmallGapsOnly`, sem relação); `nativeSmokeTest` 1/1; `direct_shadow_culling_test` 120.000 caixas e 0 violações; `graphicsTest` 64/64.
> - Não medido: FPS com Solaris, exploração, tela cheia, outras GPUs e o FPS do híbrido (ele recebe as duas opções desligadas). A variante inclui a altura, então redimensionar a janela recompila os passes; o tempo dessa recompilação também não foi medido. O Mellow é GLSL e não usa os passes nativos.
> - Falta: o export da cor (0,63 ms) e o blit do present (0,75 ms). Eliminar o da cor exige trocar a textura da cena entre quadros, porque o último passe grava nela enquanto lê a cópia. Nos packs que usam `SampleLevel` na cor, também é preciso provar que a filtragem espelhada dá o mesmo resultado. Nenhum dos dois foi tentado.

### [ ] D13 — Culling GPU-driven e compactação indireta (experimental)

- Construir a partir de `ExecuteIndirect` já implementado; avaliar HZB conservativo, compactação de draws e geração de comandos na GPU em cenas ocluídas/grandes.
- Evitar readback síncrono de visibilidade para a CPU. Tratar oclusão temporal com cautela, invalidando em movimento rápido, teleportes e mudanças de geometria.
- Avaliar overhead de fazer o próprio culling, barreiras, GPU bandwidth e ganhos por GPU/cena. Manter caminhos CPU e GL existentes.
- Mesh shaders, VRS, async compute e enhanced barriers: somente experiments opcionais e capability-gated; não são objetivos obrigatórios. Não sacrificar a UHD 630 nem qualidade visual.
- Aceite: melhoria mensurável em cenas favoráveis, sem popping de terreno ou regressão significativa no caminho normal.

## 6. P2 — Memória, simulação e carregamento

Não transformar o Direct em um clone de Lithium, FerriteCore, ModernFix, Moonrise ou C2ME. Priorizar interoperabilidade e preencher lacunas que realmente afetam o Direct; implementar somente se houver benefício adicional demonstrável.

### [ ] D14 — Memória, alocações e inicialização

- Avaliar heap, memória nativa, memória gráfica e churn de alocações separadamente.
- Estudar canonicalização/deduplicação de VoxelShapes, dados imutáveis de quad e estruturas adicionais de BlockState/modelos, sem repetir deduplicação existente.
- Investigar carregamento preguiçoso de modelos, caches de recursos limitados e invalidação em reload; não mover custos excessivos para a primeira aparição de um modelo.
- Avaliar pools de objetos apenas com ownership explícito; não reciclar poses/objetos que possam escapar para mods.
- Desativar recursos equivalentes quando FerriteCore/ModernFix estiverem fornecendo a mesma otimização.
- Aceite: menos heap retido, alocação, GC ou tempo de startup, sem leaks, alteração de comportamento ou degradação da primeira renderização.

### [ ] D15 — Simulação e geração de mundo (condicional)

- Investigar somente hotspots relevantes em modpacks/servidor integrado: colisões simples precisas, sleeping de block entities vanilla comprovadamente ociosas com wakeup por eventos, busca de receitas com invalidação e ordem preservada.
- Não cancelar ticks arbitrários de entidades/mods. Não alterar semântica de redstone, RNG, ordem de updates ou geração de mundo.
- Avaliar técnicas de Noisium no preenchimento de paletas durante geração, C2ME no agendamento concorrente e Moonrise/Starlight em chunks/iluminação apenas como referências. Preferir compatibilidade com esses mods a reescrever seus subsistemas inteiros.
- C2ME e Moonrise podem disputar a mesma infraestrutura de chunks; não ativar dois sistemas concorrentes incompatíveis. Validar versões exatas do NeoForge.
- Aceite: redução comprovada de MSPT, tempo de geração/carregamento ou GC; resultados do mundo e comportamento equivalentes. Não apresentar ganho de MSPT como ganho de FPS.

## 7. O que não priorizar

- Não repetir culling de faces/seções, animação visível de sprites, cache do céu, compactação de vértices, multi-draw ou `ExecuteIndirect` já existentes.
- Não recriar uma lightmap inteligente como prioridade: a medição histórica registrou apenas 0–0,6% da render thread em `LightTexture.updateLightTexture`. Reavaliar apenas se o perfil atual contrariar esse resultado.
- Não remover D3D11On12 no híbrido por princípio: a rota alternativa previamente testada não apresentou ganho.
- Não aumentar threads indiscriminadamente, desativar sleeps úteis ou usar concorrência em mundo mutável sem contrato.
- Não perseguir micro-otimizações de métodos abaixo do ruído do profiler.
- Não substituir renderizadores inteiros quando uma alteração localizada e segura for suficiente.

## 8. Método de trabalho e validação

1. Ler código e documentação existentes, especialmente:
   - `docs/pesquisa-otimizacoes-fps.md`
   - `docs/pesquisa-mods-otimizacao-1.21.1-neoforge.md`
   - `docs/checklist-novas-otimizacoes-1.21.1-neoforge.md`
   - `docs/opengl-quando-dx12-ocioso.md`
   - `docs/so-dx12-sem-d3d11on12.md`
   - `docs/terreno-gl.md`, `docs/fase4-dx12-total.md` e `docs/bench/`
2. Estabelecer baseline reproduzível e identificar dependências entre as tarefas. Aproveitar harness, timers e testes existentes; adicionar instrumentação somente quando necessária.
3. Implementar cada etapa em alterações pequenas e coerentes. Aplicar primeiro as soluções de menor risco e maior efeito; não paralisar em planejamento.
4. Executar os testes Java, nativos e gráficos relevantes, além do build. Validar comportamento real do jogo quando o ambiente permitir. Não alegar sucesso de testes não executados.
5. Comparar A/B na mesma máquina, versão, resolução, distâncias de render/simulação, seed, rota de câmera, shaderpack/preset, Java, heap e conjunto de mods. Repetir rodadas e controlar aquecimento, tick do servidor integrado e variação do driver.
6. Medir FPS médio, frame time p50/p95/p99, 1% lows, CPU/GPU por estágio, latência de upload/rebuild, waits, memória heap/nativa/gráfica, GC e MSPT conforme a tarefa. Distinguir CPU-bound de GPU-bound.
7. Usar cenas distintas: mundo sem pack, exploração de chunks novos, edição/rebuild, água/vidro, bases com entidades/placas/molduras, fábrica Create, Lus/Solaris/Mellow e modpack pesado real (AEM + Mundo Eterno quando disponível em ambiente de teste).
8. Aceitar uma mudança somente quando houver correção, ganho acima da variabilidade das medições ou melhoria funcional comprovada. Reverter/desativar experimentos que causem regressão; manter opção experimental quando ainda não houver dados suficientes.
9. Atualizar as caixas deste arquivo e registrar, quando pertinente, evidência curta (arquivo/implementação, teste, resultado antes/depois e ressalvas). Distinguir implementado, validado, sem ganho, já existente e bloqueado.

Medições históricas não são metas garantidas: o Direct GL otimizado registrou 325 FPS/p95 5,1 ms contra Sodium 327 FPS/p95 6,1 ms em uma cena específica. O culling de sombras do Solaris reduziu 127 para 74 draws sem ganho substancial de FPS. Use esses resultados como hipóteses e contexto, não como prova de superioridade geral.

## 9. Referências técnicas

Use a branch/tag correspondente a Minecraft 1.21.1 e NeoForge sempre que possível; ao consultar versões recentes, confira se o mecanismo realmente existe na versão alvo. Os documentos locais já contêm análise e referências específicas.

- Sodium: https://github.com/CaffeineMC/sodium
- Embeddium: https://github.com/embeddedt/embeddium
- Iris: https://github.com/IrisShaders/Iris
- ImmediatelyFast: https://github.com/RaphiMC/ImmediatelyFast
- EntityCulling: https://github.com/tr7zw/EntityCulling
- Enhanced Block Entities: https://github.com/FoundationGames/EnhancedBlockEntities
- ModernFix: https://github.com/embeddedt/ModernFix
- FerriteCore: https://github.com/malte0811/FerriteCore
- Lithium: https://github.com/CaffeineMC/lithium
- C2ME NeoForge: https://github.com/RelativityMC/C2ME-neoforge
- Noisium: https://github.com/Steveplays28/noisium
- Moonrise: https://github.com/Mottle/Moonrise
- Nvidium: https://github.com/MCRcortex/nvidium
- DirectX 12: https://microsoft.github.io/DirectX-Specs/

## Resultado esperado

Um Direct mais rápido, consistente e compatível, com vantagens reais em exploração, renderização dinâmica, modpacks e shaderpacks. As otimizações devem se complementar, não disputar os mesmos recursos ou duplicar lógica. Priorize os gargalos reais acima da implementação de uma lista de features por si só.
