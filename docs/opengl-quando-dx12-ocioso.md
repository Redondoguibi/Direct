# Só DX12: OpenGL apresenta enquanto nada usa o DX12 (25/11/2026)

Antes: [terreno-direto-na-cena.md](terreno-direto-na-cena.md), que tornou o só DX12 o padrão.

## Resumo

O só DX12 virou o padrão em 24/11, medido só com shaderpacks. Sem pack, ele ficava bem atrás do híbrido. No harness, na mesma sessão:

| Sem pack (harness) | FPS janelas 2 / 3 |
| --- | ---: |
| só DX12, antes | 145 / 141 |
| híbrido (terreno OpenGL do Direct) | 251 / 240 |

Sem pack, o DX12 não tem nada a ganhar: o Direct espelha cada desenho do Minecraft pelo JNI e grava tudo de novo em D3D12. A CPU limitava o quadro: 6–7 ms de CPU, contra cerca de 3,7 ms de GPU nas listas do backend e 0,4–0,7 ms de espera no present.

Agora, no modo só DX12, o OpenGL desenha e apresenta o quadro, com o [terreno OpenGL do Direct](terreno-gl.md), até algo usar o DX12. O DX12 assume no quadro seguinte ao primeiro pedido de um pack, de um passe de extensão ou de um efeito DX12, e segue apresentando até o fim da sessão. A troca é só de ida: depois que um swap chain DXGI apresentou na janela, os quadros do OpenGL não chegam mais a ela (ver Validação).

## Medições

Harness `docs/bench/run-case.ps1`: UHD 630, 1920×1080 (janela oculta), mundo `bench`, distância 12, sem VSync, só DX12 por `config/direct-backend.properties`. Antes é o jar medido em 24/11 (`ts1-lusfile`); depois é esta versão. São três janelas de 60 s por execução. A primeira é descartada e a tabela mostra as janelas 2 e 3, com as execuções intercaladas na mesma sessão: sem pack antes e depois, Lus antes e depois, e de novo na ordem inversa.

| Caso | Rodada | Antes (FPS) | Depois (FPS) | p95 antes → depois |
| --- | --- | ---: | ---: | --- |
| sem pack | 1 | 154,2 / 148,8 | 223,6 / 235,7 | 10,3–10,7 → 6,6–6,9 ms |
| sem pack | 2 | 167,2 / 172,3 | 254,9 / 252,1 | 10,4–10,5 → 6,4–6,6 ms |
| Raydiance + Lus | 1 | 71,5 / 76,4 | 83,9 / 85,2 | 21,6–23 → 15,3–15,9 ms |
| Raydiance + Lus | 2 | 88,0 / 86,3 | 85,2 / 84,7 | 15,5–16 → 15,6–15,9 ms |

- **Sem pack.** Cerca de +50% de FPS, com o p95 caindo de ~10,5 para ~6,5 ms. A mesma faixa do híbrido medido na mesma manhã (251 / 240).
- **Com Lus.** Empate. Na primeira rodada, a execução antiga teve 10,6 ms de "rest of CPU" na linha `Direct DX12 backend timing`, contra 5,2–5,5 ms nas outras três: foi uma rodada perturbada, não um ganho desta versão. Com o pack, o DX12 assume na entrada do mundo e o caminho por quadro é o mesmo de antes.
- **Build medida.** As execuções acima usaram a primeira versão, que também devolvia a janela ao OpenGL (ver Validação). A volta não disparou nelas: sem pack, nada pede o DX12; com o Lus, o pack o pede em todo quadro. Conferência da build final, uma execução de cada:
  - sem pack: 227,1 / 204,4 FPS, nenhuma troca;
  - Lus: 92,1 / 92,6 FPS, uma troca na entrada do mundo.

**Carimbo por seção, isolado.** Só DX12 forçado a apresentar sem pack (`-Ddirect.dx12.glWhenIdle=false`, o caso limitado pela CPU), contra o jar antigo, duas rodadas intercaladas. As colunas de tempo são médias das linhas `Direct DX12 backend timing` depois do primeiro terço:

| Execução | FPS janelas 2 / 3 | quadro | rest of CPU | espera no present |
| --- | ---: | ---: | ---: | ---: |
| depois, 1 | 164,5 / 172,6 | 5,92 ms | 4,38 ms | 1,53 ms |
| antes, 1 | 162,7 / 163,0 | 6,15 ms | 4,97 ms | 1,18 ms |
| antes, 2 | 171,2 / 164,0 | 5,97 ms | 4,99 ms | 0,97 ms |
| depois, 2 | 168,4 / 171,6 | 5,89 ms | 4,52 ms | 1,36 ms |

São cerca de 0,5 ms de CPU a menos por quadro (−10%). O FPS fica dentro da variação entre execuções: a espera pela GPU no present sobe na mesma medida, então nesta máquina a GPU passa a limitar.

## Quando o DX12 assume

Enquanto o OpenGL apresenta, `Dx12GlInterop.needsBackend()` é verificado uma vez por quadro, depois do swap (`WindowShadowMixin`, TAIL de `Window.updateDisplay`). O DX12 assume quando o terreno DX12 está ligado e alguma destas condições vale:
- um pack enviou programas de terreno (`shaderPackGeometry`);
- um pack pediu passes de mundo no último segundo (`renderWorld`);
- há passes de extensão da API;
- há efeitos de terreno ou de material;
- uma opção pede o terreno DX12 mesmo sem shaders: **DX12 sem shaders**, **Transparência DX12** ou o modo de sobreposição.

Sem nenhuma delas, ou com o terreno DX12 desligado ou indisponível, o OpenGL continua apresentando.

**Desligar o pack no meio da sessão.** O DX12 continua apresentando, com o FPS sem pack de antes desta mudança. Reiniciar o Minecraft volta ao OpenGL.

## Como a troca acontece

**OpenGL apresentando:**
- os desenhos, as limpezas e os blits do OpenGL não são mais cancelados, e o `glfwSwapBuffers` volta a rodar;
- o terreno OpenGL do Direct pode desenhar (`GlTerrain.wanted`);
- o backend continua espelhando texturas, framebuffers e malhas, mas não grava desenho, limpeza, blit nem estágio de pack;
- no fim do quadro, o backend só envia os uploads espelhados, sem esperar a GPU (`idleFrame`, no lugar do `flush`, que esperava).

**Troca para o DX12.** No quadro seguinte, os desenhos do OpenGL voltam a ser cancelados e o `present` cria o swap chain, como no início do só DX12 de antes.

**Renderizador de terreno.** Ele é criado sem D3D11On12 sempre que o DX12 pode apresentar sozinho, mesmo com o OpenGL apresentando naquele momento. Ele fica em espera até a troca, e a troca não reinicia nada. Só o fallback de apresentação (três falhas de DXGI) ainda reinicia o renderizador com a ponte.

**O que não muda.** O modo híbrido e o modo sombra do harness (`-Ddirect.phase1.shadow`).

**Para desligar.** `-Ddirect.dx12.glWhenIdle=false` faz o DX12 apresentar desde o início. As flags que testam o desenho DX12 também o mantêm: `-Ddirect.phase1.skipGl=true` (por exemplo `run-dx12-menus.ps1`) e as sondas `-Ddirect.phase1.probe`. A troca só vale para o só DX12 escolhido em `config/direct-backend.properties`.

## Quanto de CPU custava selecionar as seções

O perfil JFR do só DX12 sem pack (jar antigo) mostrou `Dx12GlInterop.selectUploadedSections` com 17% do render thread. A maior parte vinha de `RenderSection.getBuffer(layer)`, um `HashMap` consultado até três vezes por seção para preencher o conjunto `ownedBuffers` de VertexBuffers do quadro. O mesmo conjunto era consultado de novo em cada seção e camada da travessia do vanilla (`shouldSkipVanillaSection`).

Agora cada seção guarda num campo do mixin (`RenderSectionMixin`) o carimbo do quadro e as camadas base que o DX12 desenha. Um carimbo novo desfaz a posse de todas as seções de uma vez. A consulta virou a leitura de dois campos.

O resultado é o mesmo de antes:
- só as camadas sólida, cutout mipped e cutout entram;
- a posse vale só para o quadro em que foi calculada;
- `reset` da seção apaga o carimbo.

O `shouldSkipVanillaBuffer`, que ninguém chamava, saiu.

Isso vale sempre que o terreno DX12 está em uso, com ou sem pack. Na UHD 630, o ganho aparece em CPU e não em FPS (medições abaixo). Numa GPU dedicada, onde a CPU limita, ele deve virar FPS, mas isso não foi medido.

## Validação

- `test`: 93 testes, 1 ignorado, como antes.
- `graphicsTest`: 60 testes, todos passando. O novo é `BackendIdleFrameTest`, num dispositivo D3D12 real e sem janela:
  - oito quadros de upload de textura terminam com `idleFrame`, mais quadros do que o backend tem de slots;
  - o último upload está na textura DX12 quando ela é lida.
- `nativeSmokeTest`: 1/1.
- **Harness sem pack.** O log mostra `Direct GL terrain active`, e o renderizador DX12 é criado sem D3D11On12 e fica em espera. Nenhuma troca acontece.
- **Harness com Lus e com Solaris.** Na entrada do mundo aparece uma linha `Direct DX12 only: DX12 presents from the next frame`. Depois vêm `drawn straight into the backend's scene (no composite)` e `last world pass: direct`, como antes. Solaris: 43,4 / 43,2 FPS antes, 43,7 / 43,8 depois.

**Verificação visual: por que a troca é só de ida.** A primeira versão também devolvia a janela ao OpenGL depois de 3 s sem consumidor, liberando o swap chain DXGI. Para conferir, o Lus rodou com uma propriedade de teste que ignorava o pack a cada 12 s, com a janela visível. O conteúdo dela foi capturado a cada 1 s com `PrintWindow(PW_RENDERFULLCONTENT)`, que lê o que o DWM compõe para a janela.

| Comparação (480×270) | Diferença média | Pixels acima de 8 |
| --- | ---: | ---: |
| quadro do período "OpenGL" × último quadro DX12 antes da troca | 0,02 | 0,04% |
| quadro do período "OpenGL" × controle só OpenGL (vanilla, sem DXGI) | 7,84 | 41,8% |
| quadro DX12 (Lus) × controle só OpenGL | 7,86 | 41,3% |

Nos períodos em que o OpenGL deveria apresentar, a janela ficava no último quadro DX12, idêntica por 7 s seguidos. A volta ao DX12 aparecia como um salto na imagem (diferença 0,27–1,19 entre capturas), e a ida ao OpenGL não aparecia.

No controle, com a mesma captura e o OpenGL apresentando sem DXGI, os quadros mudam normalmente. Na UHD 630, portanto, depois que um swap chain flip-model apresentou na janela, os `SwapBuffers` do OpenGL não chegam mais a ela, mesmo com o swap chain liberado. Por isso a volta ao OpenGL foi retirada.

A ida (OpenGL → DX12) é o mesmo caminho do início de sessão de sempre, e as capturas mostram o DX12 assumindo.

Com a janela fora da área da tela, a captura não serve: nem o controle só OpenGL atualiza.

## Limites

- **Create.** Num processo só DX12, o Flywheel continua no backend `off`, porque a escolha é feita no início. Sem shaders, o Create desenha pelo caminho comum mesmo com o OpenGL apresentando. O híbrido mantém o instancing do Flywheel.
- **Alvos de renderização persistentes.** Enquanto o OpenGL apresenta, o backend não desenha. Um alvo que um mod desenha uma vez e reaproveita por vários quadros fica com o conteúdo antigo no DX12 depois da troca, até ser desenhado de novo. No vanilla, todos os alvos são redesenhados a cada quadro.
- **Fallback de apresentação (problema anterior a esta mudança).** O mesmo efeito vale para `Dx12Shadow.presentFallback`: depois de três falhas de DXGI, o OpenGL volta a apresentar, mas pelo teste acima a janela deve ficar congelada no último quadro DX12. O teste antigo do fallback não olhou a janela, só a imagem lida do OpenGL. Isso precisa de outra saída, por exemplo apresentar os quadros do OpenGL pelo próprio DXGI ou recriar a janela.
- **Testes.** Só o harness com Intel UHD 630 foi testado. Faltam outros drivers e a instância real.
