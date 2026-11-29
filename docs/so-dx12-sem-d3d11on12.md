# Só DX12 sem D3D11On12 (24/11/2026)

Antes: [tentativa-sem-d3d11on12.md](tentativa-sem-d3d11on12.md) (híbrido) e [fase4-dx12-total.md](fase4-dx12-total.md).

## O que mudou

No modo só DX12, o renderizador de terreno agora é criado sem D3D11On12 e sem nada compartilhado com o OpenGL:
- nenhum dispositivo D3D11 ou D3D11On12;
- nenhum recurso embrulhado (`CreateWrappedResource`);
- nenhuma cópia D3D11 de cor ou profundidade;
- nenhum objeto WGL e nenhum programa OpenGL de composite.

O backend DX12 já lia as imagens do renderizador direto, pelo mesmo dispositivo (fase 2). O D3D11On12 só continuava existindo porque o renderizador era sempre criado para o modo híbrido.

O bridge de profundidade R32F continua, agora como uma imagem D3D12 comum. É nele que o backend escreve a profundidade da cena para os passes do pack. Ele fica selecionado desde a criação, porque sem D3D11 não existe o caminho de profundidade copiada.

O modo híbrido não mudou: ele continua usando D3D11On12 e WGL, como antes.

## Quando vale

O Java decide na criação do renderizador (`Dx12GlInterop.initialize`):
- **Sem a ponte.** O DX12 sozinho está apresentando (`backendOnly()`). O Java chama `NativeDx12.setOpenGlBridge(false)` antes de `initializeInteropCached`. O valor vale para uma única criação e volta para `true` logo depois.
- **Com a ponte.** Nos demais casos: modo híbrido, modo sombra do harness, ou backend ainda não pronto. O renderizador sai como antes.

Sem a ponte:
- **Driver.** O Direct não exige mais `WGL_NV_DX_interop2`. Um driver OpenGL sem essa extensão pode usar o modo só DX12.
- **Capacidades.** `DirectRenderCapabilities.wglInterop()` informa `false`, e o painel de diagnóstico mostra `WGL: false`.
- **Comparação.** `-Ddirect.dx12.keepD3D11On12=true` mantém a ponte no modo só DX12.

## Fallback

Se a apresentação DXGI falha três vezes (`Dx12Shadow.presentFallback`), o OpenGL volta a apresentar a janela. Um renderizador criado sem a ponte não tem como entregar imagens ao OpenGL, então:
- **Renderizador.** No quadro seguinte, ele pede reinício e não desenha. O reinício acontece na fronteira do tick, e o renderizador novo é criado com a ponte.
- **Estágios do pack.** Até o reinício, a transparência e o mundo retornam `false`, e o vanilla desenha.
- **Composite.** Se o backend não aceitar o composite do terreno, o valor da fence é liberado e o vanilla mantém as camadas daquele quadro. O caminho WGL nunca é chamado.

Teste no jogo com `-Ddirect.phase1.failPresentAfter=5000` (caso `fb1-lusfile`):
1. o renderizador começou sem a ponte;
2. depois de três falhas injetadas, voltou em 260 ms no modo híbrido: cor nativa compartilhada e bridge R32F por WGL, iniciado em 209 ms;
3. o jogo seguiu sem erro do Direct.

O `GL_INVALID_ENUM` registrado logo depois da criação híbrida já aparecia em todas as criações híbridas anteriores (`cmpC-solhyb`, `shA-on2-solhyb`, `cr2-lushyb`). Não é desta mudança.

## Espera do OpenGL nos estágios do pack

No modo só DX12, cada estágio do pack (transparência e mundo) chamava `glFinish` antes de enviar o trabalho ao backend. O motivo original era o modo sombra: o sinal de consumo pendente do OpenGL tinha de vir antes, para a fence não andar para trás. Com o renderizador sem a ponte, o OpenGL não desenha nada e não deve sinal nenhum. Sobram só os uploads de textura do vanilla. Nesse caso o estágio agora chama `glFlush`: os uploads são enviados, mas o render thread não espera por eles. Com sinal pendente, ou com `-Ddirect.dx12.stageGlFinish=true`, a espera continua.

## Medições

Harness `docs/bench/run-case.ps1`: Intel UHD 630, 1920×1080 (janela oculta), mundo `bench`, Raydiance 1.9.5 + Lus, distância 12, sem VSync. São três janelas de 60 s por execução. A primeira é descartada e a tabela mostra as janelas 2 e 3, com as execuções intercaladas.

**Sem D3D11On12 (mesmo jar, `keepD3D11On12` como controle):**

| Execução | FPS | p95 |
| --- | --- | --- |
| sem a ponte, 1 | 73,2 / 72,4 | 18,4 / 18,8 ms |
| com a ponte, 1 | 73,4 / 73,2 | 18,4 / 18,1 ms |
| sem a ponte, 2 | 76,7 / 75,3 | 16,9 / 17,8 ms |
| com a ponte, 2 | 76,9 / 76,9 | 16,9 / 16,7 ms |

É um empate, dentro da variação entre execuções. Nesse modo o D3D11On12 já não fazia trabalho por quadro. A mudança tira uma dependência e memória, não tempo de quadro. A criação do renderizador levou de 301 a 408 ms sem a ponte e de 395 a 483 ms com ela, mas com só duas amostras de cada.

**`glFlush` no lugar de `glFinish`** (`stageGlFinish=true` como controle):

| Execução | FPS | p95 |
| --- | --- | --- |
| glFlush, 1 | 77,2 / 75,9 | 16,8 / 17,5 ms |
| glFinish, 1 | 75,1 / 76,5 | 17,9 / 17,2 ms |
| glFlush, 2 | 76,0 / 77,1 | 17,6 / 16,9 ms |
| glFinish, 2 | 77,8 / 76,5 | 16,7 / 17,4 ms |

Também é um empate. O log `Direct DX12 backend timing` explica: dos 12,9 ms do quadro, 7,3 ms são espera pela GPU no present, e a GPU gasta 6,5 ms nas listas do backend e 2,7 ms nos passes do Lus. O render thread não estava esperando o OpenGL de forma mensurável. A troca foi mantida porque não bloqueia.

## d3d11.dll com carga atrasada

A DLL do Direct só usa uma função do `d3d11.dll`, `D3D11On12CreateDevice`, e só no modo híbrido. Agora ela é ligada com `/DELAYLOAD:d3d11.dll` (`CMakeLists.txt`, com `delayimp`), e o `dumpbin /IMPORTS` lista o `d3d11.dll` só entre as importações atrasadas. No harness, com o mundo carregado no modo só DX12 (caso `dl1-lusfile`), os módulos do processo foram `d3d12.dll`, `D3D12Core.dll`, `dxgi.dll`, `D3DCOMPILER_47.dll`, `D3DSCache.dll`, `opengl32.dll` e o Direct, sem `d3d11.dll`. Os testes gráficos do modo híbrido, que criam o D3D11On12, passam com a carga atrasada.

## Validação

- **Teste novo.** `NativeOnlyRendererTest` (graphicsTest) roda sem janela e sem contexto OpenGL. Ele confere:
  - a criação sem a ponte e as entradas de registro WGL, que devolvem 0;
  - os pixels de cor e de profundidade de um quadro, lidos direto do D3D12 por `readInteropTargets`;
  - um resize com novo quadro;
  - que o renderizador seguinte volta a ter o D3D11On12.
- **Suítes.** `test` (93, 1 ignorado), `graphicsTest` (59) e `nativeSmokeTest` (1/1) passam.
- **Jogo.** Os logs das execuções do harness mostram `DX12 terrain renderer runs without D3D11On12 or WGL sharing`, o passe de mundo do Lus rodando e a ativação completa.

## Limites

- Só o harness com Lus foi medido. Faltam o Solaris e a instância real do usuário.
- Sem ganho de FPS: a mudança tira uma dependência de driver, uma DLL e memória do modo só DX12, não tempo de quadro.
- O passe de mundo do Lus no harness usa a cópia de importação (`odd height and the pass uses derivatives`), porque a área útil deixa a janela com 1061 linhas. Com altura par, como em tela cheia 1080p, ele desenha direto na cena.
