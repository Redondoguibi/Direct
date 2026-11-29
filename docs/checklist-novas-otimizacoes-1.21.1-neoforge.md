# Direct — próximas otimizações (1.21.1 NeoForge)

Base: Direct 1.9.5, HEAD d9b7e70 + alterações locais em 24/11/2026. Checklist de candidatos, não implementação. Derivada da [pesquisa técnica já presente no projeto](pesquisa-mods-otimizacao-1.21.1-neoforge.md), da conferência da árvore atual e de consultas adicionais a páginas oficiais. O resultado integral do aplicativo Pesquisa Aprofundada não estava acessível nesta sessão. As refs abaixo dos mods previamente pesquisados vêm do documento local; não foram novamente auditadas linha a linha. Confirmar ausência de cada técnica no Java, C++ e Raydiance antes de codificar.

## P0 — implementar primeiro (baixo a médio risco)

| | Otimização / origem | O que acrescentar ao Direct | Ganho alvo | Teste mínimo |
|---|---|---|---|---|
| [ ] | 01. Lightmap sob demanda — BadOptimizations | Evitar cálculo e upload redundantes de LightTexture, invalidando por entradas efetivamente usadas, inclusive interpolação, efeitos, flicker, dimensão, gamma e shaderpack. Não confundir com a captura existente. | CPU, p99 | Comparar cada lightmap com vanilla em transições, efeitos e relâmpagos; fallback para hooks customizados. |
| [ ] | 02. Estimadores de build/upload — Sodium | Em PendingUploadQueue e agendamento de rebuilds, estimar custo por tipo/bytes e tempo de frame; ajustar orçamento sem substituir os limites atuais. | p95/p99, exploração | Telemetria de previsão/tempo real; medir fila e starvation com câmera em movimento. |
| [ ] | 03. Apresentar rebuilds próximos imediatamente — Sodium | Atualizar render list na publicação segura da malha mais recente visível, sem esperar nova BFS. Manter sincronização de fences. | p99, latência visual | Quebrar blocos continuamente e operar pistões; nenhum buraco ou malha obsoleta. |
| [ ] | 04. Pool de PoseStack — Sodium | Reutilizar poses por instância, copiando matrizes e flags corretamente; não reter poses expostas a mods. | alocações, GC, p99 | Push/pop aninhado, escalas e modelos modificados. |
| [ ] | 05. Cache do céu — BadOptimizations | Reusar amostragem de cor do céu enquanto posição, bioma e demais entradas relevantes forem equivalentes. | CPU, FPS | Fronteiras de biomas, movimento e ciclo dia/noite; comparação visual. |
| [ ] | 06. Early exits e lookup de renderers — BadOptimizations | Pular listas vazias de partículas/toasts e cachear renderer por tipo com invalidação em reload/registro. | CPU | Reload de resources, entidades de mods e cenas vazias. |
| [ ] | 07. Partículas: culling conservador e cache de luz — Flerovium | Testar AABB contra frustum antes de montar geometria; cachear luz somente durante período válido e com invalidação de posição/luz. Adicionar caminho padrão para partículas customizadas. | FPS em partículas | Fazenda Create, partículas grandes, iluminação dinâmica; sem pop-in. |
| [ ] | 08. Culling exato de decorações — MoreCulling | Omitir costas realmente ocultas de molduras/pinturas e texto traseiro de placas quando apropriado; testar frustum de beacon e colunas de chuva. | FPS em bases | Molduras, mapas, placas, chuva e modelos de mods; preservar faces de sombra necessárias. |
| [ ] | 09. Espera eficiente do servidor integrado — ModernFix | Verificar spin antes de substituir por espera interrompível com prazo monotônico, sem atrasar tarefas acordadas. | CPU, p99 | MSPT, latência de tarefas e fechamento do mundo. |

## P1 — renderização GL / DX12, após perfil

| | Otimização / origem | O que acrescentar ao Direct | Ganho alvo | Teste mínimo |
|---|---|---|---|---|
| [ ] | 10. Batching HUD e entidades — ImmediatelyFast/Iris | Agrupar por RenderType e estado efetivo; flush em barreiras de ordem e RenderSystem externo. No DX12, evitar trocas de PSO e root redundantes. | CPU, draws, FPS | HUD modificado, transparência, armor trims, texto, Create e shaderpacks. |
| [ ] | 11. Frustum de sombra extrudado — Iris | Restringir casters à região que pode sombrear o frustum visível, considerando direção da luz. Distinguir do cache de seleção já existente. | GPU/FPS com shaders | Lus/Solaris, sol baixo, sombras de objetos fora da câmera; imagens A/B. |
| [ ] | 12. Cache de batches/indirect commands — Sodium | Reusar comandos por região/passe até mudanças de visibilidade, offsets, versão de arena ou material; manter fence ownership. | CPU, draw setup | Teleporte, rebuilds, compactação de arena e troca de shader. |
| [ ] | 13. Formato de vértice específico por shaderpack — Iris | Especializar atributos realmente exigidos pelo pack com chave de layout/PSO; fallback para pack desconhecido. Não repetir compactação já feita. | VRAM, largura de banda | Lus/Solaris, normais, IDs, UVs e troca de pack. |
| [ ] | 14. Atlas de mapas/glifos e texto de placas — ImmediatelyFast | Agrupar texturas compatíveis; cache de placas com invalidação por texto, estilo, idioma, reload e recursos. | draws, FPS em bases | Lotes de mapas/placas, texto editado e fontes customizadas. |
| [ ] | 15. Geometria imediata rápida — Sodium/Flerovium | Emitir cuboides em buffers contíguos e calcular quads de partículas com vetores de câmera, preservando formato e transformações. | CPU, alocações | Modelos animados, normais, espelhamento e partículas rotacionadas. |
| [ ] | 16. Culling por material real — Embeddium | Classificar alpha dos sprites e promover passe apenas quando todas as condições do modelo/material permitem; inicialmente desligado com shaders. | blend, sort, FPS | Folhas, vidro, animação e resource packs; comparar profundidade e imagem. |
| [ ] | 17. Sorting translúcido por cruzamento de planos — Sodium | Invalidar sort somente ao cruzar limites relevantes; caminho vanilla para quads não suportados. Distinto do cache de câmera parada. | CPU, p99 | Água, vidro cruzado, câmera atravessando superfícies. |
| [ ] | 18. Blur separável de cores de biomas + snapshots — Sodium | Cache de amostras por fatia, blur com equivalência de arredondamento; snapshots de seções com invalidadores de bloco/bioma/luz e reload. | meshing, p99 | Fronteira de biomas, edição concorrente, unload e resource reload. |

## P2 — memória / servidor integrado

| | Otimização / origem | O que acrescentar ao Direct | Ganho alvo | Teste mínimo |
|---|---|---|---|---|
| [ ] | 19. Deduplicação de VoxelShapes e dados de quads — FerriteCore | Canonicalizar somente objetos imutáveis; não repetir dedup de multipart/arrays de BlockState. | heap, GC | Hash/igualdade, reload e mods que alteram quads. |
| [ ] | 20. Colisões com formas especializadas — Lithium | Atalhos precisos para formas vazias/cuboides e redução de alocação em interseções. | MSPT | Colisões em escadas, água, pistões e formas customizadas. |
| [ ] | 21. Sleeping de block entities — Lithium | Suspender polling de BEs comprovadamente ociosas, reativando por mudanças/eventos. Começar por vanilla; não cancelar ticks arbitrários de mods. | MSPT em bases | Funis, fornalhas e crafter com redstone/inventário. |
| [ ] | 22. VisibilityGraph compacta — Moonrise | Se o profiler apontar VisGraph de meshing, usar bitsets e fila primitiva mantendo conectividade exatamente igual. Não repetir a máscara angular do grafo de render. | meshing, GC | Comparação diferencial de todas as conexões em seções aleatórias. |
| [ ] | 23. Reduzir custo de busca de receitas — FastSuite | Investigar estratégia da versão 1.21.1 específica antes de desenvolver índice de candidatos com fallback de receitas dinâmicas e invalidação no datapack reload. | MSPT em modpacks | Receitas customizadas, Polymorph, JEI, reload; preservar prioridade. **Pendente fixar ref da versão.** |

## P3 — alto risco / manter experimental

| | Otimização / origem | O que acrescentar ao Direct | Ganho alvo | Teste mínimo |
|---|---|---|---|---|
| [ ] | 24. Oclusão precisa de BEs — EntityCulling | Raycasts conservadores sobre snapshot publicado pela thread proprietária, com prazo de validade; nunca ler coleções vivas em worker. | FPS em bases | Objetos móveis, glow, nametags, teleporte, shaders e Create. |
| [ ] | 25. Carregamento preguiçoso de modelos — ModernFix | Só após mapear hooks NeoForge e medir memória; cache limitado de variantes, warmup e invalidação no reload. | RAM, startup | Modelos customizados, overrides, atlas e primeira aparição. |
| [ ] | 26. Redstone por rede — Alternate Current | Avaliar propagação batelada e eliminar notificações equivalentes; ordem de updates pode mudar, portanto não integrar por padrão nem prometer paridade. | MSPT em circuitos | Comparar circuitos sensíveis à ordem, observadores, pistões, modded redstone. **Pendente fixar ref do código da versão.** |

## Referências para implementação

Refs da pesquisa local (ver documento original para classes e licenças); confirmar URL/ref e commit antes de portar. Os links de projetos apontam ao código, não garantem que o branch padrão seja o alvo.

- Sodium — [código](https://github.com/CaffeineMC/sodium), ref local `mc1.21.1-0.8.13`; `compile/estimation`, `translucent_sorting`, `RenderSectionManager`.
- Embeddium — [código](https://github.com/embeddedt/embeddium), ref local `21.1/neoforge` (1.0.15).
- Iris — [código](https://github.com/IrisShaders/Iris), ref local `1.21.1`; `AdvancedShadowCullingFrustum`, `FullyBufferedMultiBufferSource`.
- ImmediatelyFast — [código](https://github.com/RaphiMC/ImmediatelyFast), ref local `1.21`; `BatchableBufferSource`.
- EntityCulling — [código](https://github.com/tr7zw/EntityCulling), ref local `main`, alvo `1.21.1-neoforge`; fixar commit do alvo.
- MoreCulling — [código](https://github.com/fxmorin/MoreCulling), ref local `1.21.1-multiloader`.
- ModernFix — [código](https://github.com/embeddedt/ModernFix), ref local `5.26.1+1.21.1`.
- FerriteCore — [código](https://github.com/malte0811/FerriteCore), ref local `1.21.1`.
- Lithium — [código](https://github.com/CaffeineMC/lithium), ref local `mc1.21.1-0.15.4`.
- Moonrise — [código](https://github.com/Tuinity/Moonrise), ref local `mc/1.21.1`.
- BadOptimizations — [código](https://github.com/Thosea/BadOptimizations), ref local `src/archive/1.21.1`; conferir licença.
- Flerovium — [código](https://github.com/MoePus/Flerovium), [release 1.1.2 NeoForge 1.21.1](https://modrinth.com/mod/flerovium/version/oU1q3eIj), [descrição oficial](https://www.curseforge.com/minecraft/mc-mods/flerovium). Técnicas descritas pelo autor; commit e detalhes internos ainda a confirmar.
- FastSuite — [página oficial](https://modrinth.com/mod/fastsuite). Suporte a NeoForge e 1.21.1 indicado; confirmar arquivo específico e algoritmo dessa versão antes de implementar.
- Alternate Current — [release 1.9.0 NeoForge 1.21–1.21.1](https://modrinth.com/mod/alternate-current/version/neoforge-mc1.21-1.9.0), [descrição oficial](https://www.curseforge.com/minecraft/mc-mods/alternate-current).

## Regras de aceite

- Uma feature flag por técnica; desativar apenas otimizações conflitantes quando o mod equivalente estiver presente. Sem dependência obrigatória de Sodium/Iris/ImmediatelyFast para implementar caminhos próprios de DX12.
- Não repetir o que já existe: temperatura de biomas, identity maps/sets, prioridades, cache de BlockState, tabela vazia de vizinhos, dedup multipart, culling por seções, faces sólidas, itens GUI planos, lookup de model parts, animações visíveis, máscara angular, GL terrain, captura nativa, arenas, indirect draws, orçamento fixo de upload, descarte de uploads obsoletos, cache de sombra/uniforms e recursos protegidos por fences.
- Medir A/B no mesmo mundo e percurso, com configuração visual igual, em GL, híbrido e só DX12 quando suportado. Usar harness em docs/bench, FPS, frame time p95/p99, MSPT, heap, VRAM quando disponível e contagem de draws/uploads. Não extrapolar números dos mods.
- Implementação independente; revisar licenças antes de reutilizar código. Não aceitar mudança visual ou lógica silenciosa. Reescrita de motor de luz, chunk system e instancing completo de Create ficam fora desta checklist.

## Status (24/11/2026)

Medido nos perfis JFR das cenas do harness: GL sem pack, e só DX12 com Lus e Create (`docs/bench`). Feito só o que tem custo medido e uma variante exata.

| Item | Status | Evidência |
| --- | --- | --- |
| 01. Lightmap | **Não feito, sem ganho a ganhar** | `LightTexture.updateLightTexture` pesa 0–0,6% do render thread e já só roda por tick. |
| 05. Cache do céu | **Feito, variante exata** (`badoptimizations.sky_color_cache`) | 2,3–2,5% do render thread; ver [otimizacoes-cpu-render.md](otimizacoes-cpu-render.md). |
| 05b. Partículas ambiente de bioma (novo) | **Feito** (`direct.ambient_particle_biomes`) | `doAnimateTick` pesa 3,5–10% do render thread, metade em `getBiome`. |
| 06. Early exits e lookup de renderers | **Não feito** | `getRenderer` <1% e toasts 0% nas cenas. |
| 07. Partículas | **Culling já existe no NeoForge** (`ParticleEngine.render` testa `getRenderBoundingBox` contra o frustum). Cache de luz não feito. | Render de partículas pesa 0,4–2,3%. Um cache exato de luz precisa de invalidação por mudança de luz. |
| 09. Espera do servidor | **Não feito, sem spin** | Os 13–17% do server thread em `waitUntilNextTick` são trabalho real de chunks dentro de `pollTask`, não espera ativa. |
| 18. Cores de bioma | **Feita a parte de amostragem** (`sodium.biome_blend_samples`); blur separável e snapshots não feitos | 15% das threads de meshing, 74% disso em `getNoiseBiome`. |
| 11. Frustum de sombra extrudado | **Feito, variante exata** (`shadowCasterCulling`, C++) | Desenhos de sombra do Solaris 127 → 74 por quadro; FPS quase igual, porque os passes de mundo do pack limitam o quadro. Ver [fase4-dx12-total.md](fase4-dx12-total.md). |
| 02, 03, 04, 08, 10, 12–17, 19–26 | Não iniciados | Itens 08 e 24 precisam de cenas com molduras, placas e block entities, que o mundo do harness não tem. Item 04 já foi rejeitado antes por risco de `Pose` reaproveitada. |
