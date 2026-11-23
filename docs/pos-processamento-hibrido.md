# Pós-processamento no modo híbrido: cópia, esperas e Solaris (22/11/2026)

Direct 1.9.5 e Raydiance 1.9.5, com os shaders ligados no modo híbrido OpenGL/DX12, o modo usado na instância do usuário.

No log da instância, o pós-processamento do Solaris custava 19,2 ms de GPU por execução. Na cena do harness, custava 13,8–16,8 ms.

## O que mudou

1. **Sem cópia de tela inteira no fim do grafo de mundo.** O último passe de mundo agora desenha direto numa imagem de saída compartilhada com o OpenGL, e o OpenGL a apresenta. Antes, a saída ia para um alvo intermediário e era copiada com `CopyResource` para a imagem de cor do terreno.

   Detalhes de implementação:
   - O último passe não podia escrever na imagem de cor porque a lê como `Original`.
   - A imagem de saída (`worldOutput` em `dx12_gl_interop.cpp`) tem o tamanho e o formato da cor e nasce e morre com ela.
   - Ela é embrulhada no D3D11On12 e entra na mesma liberação e aquisição das outras imagens.
   - O OpenGL a registra como somente leitura (`Dx12GlInterop.registerWorldOutput`).
   - Se ela não puder ser criada ou registrada, ou se o último passe for compute, o caminho antigo com cópia continua.
   - O modo só DX12 já entregava a saída sem cópia e não muda.

2. **Solaris: `scene` e `final` num passe só, com os filtros de vizinhança desligados.** Sem FXAA, nitidez e aberração cromática, o passe final é calculado pixel a pixel. Nessa condição, ele calcula a cena no mesmo pixel e dispensa a imagem rgba16f intermediária: uma escrita e uma leitura de tela inteira a menos.

   Arquivos (`Direct Group/solaris`):
   - `lib/scene.hlsl` (novo): corpo do passe de cena;
   - `scene.hlsl`: só chama a cena;
   - `final.hlsl`: calcula a cena por dentro quando `NeighborFilters` é falso (constante de compilação);
   - `raydiance.json`: o passe `scene` ganhou `whenAny: [define:FXAA, define:SHARPEN, define:CHROMATIC]`.

   Com qualquer um desses filtros ligado, os três passes rodam como antes. O Raydiance não precisou mudar.

3. **Esperas do caminho híbrido (`glFinish` depois da captura e `waitInteropFrame` antes de apresentar).** Elas ficaram, ligadas por padrão. Sem nenhuma das duas, o Lus saiu preto no OpenGL e no backend. Qualquer uma sozinha evitou isso na prova, mas a falha que sobraria seria uma imagem um quadro atrasada, que a prova com câmera parada não mostra. Neste driver (Intel UHD 630, 31.0.101.2140), as travas WGL não ordenam sozinhas o OpenGL e o D3D12.

   Sem o `glFinish`, o Solaris também não ficou mais rápido (tabela abaixo): o quadro é limitado pela GPU. `-Ddirect.hybrid.glFinish=false` e `-Ddirect.hybrid.cpuWait=false` existem só para medições.

4. **Prova em modo sombra.** A execução de comparação do backend passou a usar a entrada própria do backend (`renderWorldForBackend`). Assim ela não escreve na imagem que o OpenGL apresenta.

## Imagem

**OpenGL contra DX12, no mesmo quadro.** Modo sombra, com as opções do usuário, 16 cenas: `docs/bench/run-world-probe.ps1 -DirectTerrain -Pack -PackName solaris|lus`.
- Solaris (unido) e Lus passam no critério da fase 2.
- Nenhuma imagem do mundo sai preta.

**Solaris unido contra o Solaris original.** São duas execuções da mesma prova, na mesma cena. Nas primeiras cenas, em que a câmera está parada e a hora do jogo difere menos de um segundo entre as execuções:

| Cena | Diferença máxima | Pixels acima de 2/255 |
| --- | ---: | ---: |
| chão | 2/255 | 0,000% |
| quebra | 2/255 | 0,000% |
| horizonte | 88/255 | 0,037% (mobs e partículas) |
| céu | 50/255 | 0,053% |
| terceira pessoa | 185/255 | 0,054% (animação do jogador) |

A diferença de até 2/255 é o arredondamento da imagem rgba16f que deixou de existir. As cenas seguintes (água, chuva, noite) acumulam diferenças de tempo entre as execuções e não servem para essa comparação.

## FPS

Harness `run-case.ps1`, 1920×1080, mundo do harness.
- **Jogo:** opções do harness (gráficos Bonitos).
- **Direct e Raydiance:** configurações da instância do usuário, com `flushOpenGlStages = true`, e opções de pack da instância.
- **Medição:** janelas de 60 s, sem a primeira. Execuções intercaladas na ordem da tabela, por pack.

| Execução | Solaris FPS | Solaris p95 | GPU dos passes |
| --- | --- | --- | ---: |
| antes 1 | 15,8 / 17,7 | 73,3 / 64,9 ms | 16,8 ms |
| depois 1 | 21,3 / 24,5 | 55,7 / 46,1 ms | 9,1 ms |
| antes 2 | 21,3 / 20,7 | 55,0 / 53,3 ms | 13,8 ms |
| depois 2 | 23,3 / 24,7 | 55,8 / 51,4 ms | 8,7 ms |
| depois, sem `glFinish` (informativo) | 22,1 / 20,9 | 52,7 / 59,0 ms | 12,1 ms |

| Execução | Lus FPS | Lus p95 | GPU dos passes |
| --- | --- | --- | ---: |
| antes 1 | 29,5 / 29,9 | 39,3 / 38,7 ms | 7,4 ms |
| depois 1 | 30,2 / 30,3 | 38,6 / 38,1 ms | 6,7 ms |
| antes 2 | 30,2 / 38,7 | 43,3 / 31,3 ms | 4,5 ms |
| depois 2 | 30,3 / 30,5 | 38,2 / 38,1 ms | 6,7 ms |

**Solaris.** Média de 18,9 para 23,5 FPS (+24%), ou +12% contra o "antes 2", a execução mais rápida da versão anterior. O p95 caiu de 53–73 ms para 46–56 ms. A GPU dos passes caiu de 13,8–16,8 ms para 8,7–9,1 ms: a imagem rgba16f e a cópia saíram do caminho.

**Lus.** Média de 30,3 FPS depois, contra 29,5–30,2 nas janelas comparáveis de antes. O ganho fica dentro da variação. A janela de 38,7 FPS do "antes 2" destoa das outras sete do Lus, com passes de 4,5 ms; não se repetiu. No Lus (preset Desempenho, um passe só), a única mudança é a cópia, cerca de 0,7 ms de GPU.

## Como levar para a instância

- **Direct:** o JAR `build/libs/direct-1.9.5.jar` desta revisão.
- **Solaris:** a pasta `Direct Group/solaris` atualizada (`lib/scene.hlsl`, `scene.hlsl`, `final.hlsl`, `raydiance.json`).
- **Raydiance:** o 1.9.5 não mudou.
- **Pendências:** o `Direct Group/_dist/solaris.zip` ainda é o anterior. Não houve confirmação em tela cheia com VSync na instância.
