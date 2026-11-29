# Terreno direto na cena e só DX12 por padrão (24/11/2026)

Antes: [so-dx12-sem-d3d11on12.md](so-dx12-sem-d3d11on12.md). Item 2 da lista de [fase3-dx12-total.md](fase3-dx12-total.md#próximo-passo).

## Resumo

No modo só DX12, o terreno opaco e cutout agora é desenhado direto na cena do backend. O composite de tela cheia (cerca de 1,5 ms de GPU na UHD 630) deixou de existir. O último passe de mundo também passou a desenhar direto na cena com altura ímpar, sem a cópia de importação.

No harness (Lus, mesma sessão, execuções seguidas): **89,9 FPS contra 68,1** com os dois caminhos antigos, e p95 de 14,1 contra 21,7 ms. A imagem final bate com a do caminho antigo em 99,2 a 99,7% dos pixels. As diferenças ficam na água animada.

O só DX12 e o terreno DX12 passam a ser o padrão.

## Terreno direto na cena

**Ordem.** O vanilla desenha o céu antes de `compileSections`, e o quadro de terreno do Direct é enviado logo depois. Antes do envio:
1. `Dx12Shadow.offerTerrainScene` envia o que o backend gravou até ali (o céu) e oferece a cor e a profundidade da cena ao renderizador (`directOfferTerrainScene`);
2. a fila do terreno espera essa fence na GPU antes das listas de opaco e cutout;
3. no ponto do composite, o backend só espera a fence do terreno (`directTerrainWroteScene`). Não grava desenho nenhum.

**Linhas.** A cena do backend guarda as linhas de baixo para cima, como o OpenGL. O terreno é desenhado espelhado:
- o vertex shader nega o Y de clip quando `fogParams.w` é 1. O Java sempre deixava esse valor em 0, e ele só vale 1 nas listas de opaco e cutout que vão para a cena;
- a negação acontece depois do `packVertex`, então também vale para packs que movem vértices;
- as matrizes não mudam, então o recorte de faces no CPU, as sombras e as constantes do pack continuam iguais;
- PSOs variantes com `FrontCounterClockwise = FALSE` mantêm o recorte de faces traseiras. Existem para os quatro programas próprios e para os programas de terreno do pack (completo e enxuto).

**Sem limpeza.** A cena já tem o céu e a profundidade limpa pelo OpenGL. O terreno desenha por cima, como o vanilla.

**Quando não vale** (volta ao composite, motivo no log `Direct DX12 terrain:`):
- o renderizador foi criado com a ponte OpenGL (modo híbrido ou sombra);
- há passes de extensão da API, que leem a imagem do terreno;
- o programa de terreno do pack amostra a cena (`packSceneInputs`);
- um passe de mundo lê a profundidade só do terreno;
- falta algum PSO espelhado, ou o tamanho e o formato da cena não batem (`R8G8B8A8_UNORM` com `R32_TYPELESS`; alvo com stencil fica de fora);
- `-Ddirect.dx12.terrainIntoScene=false`.

A oferta vale só para a chamada seguinte: um quadro pulado não a reaproveita, porque o céu do quadro seguinte ainda não teria sido enviado.

**Diferenças conhecidas:**
- **Alfa.** O composite misturava a cor do terreno por alfa sobre o céu. Agora o alfa do terreno é escrito direto, como o vanilla faz.
- **`SV_Position`.** Um programa de terreno de pack que usa `SV_Position` sem amostrar a cena (pontilhado, ruído de tela) vê as linhas espelhadas.

## Último passe de mundo com altura ímpar

Com altura ímpar, os quads 2×2 do passe espelhado pareiam cada linha com a de cima em vez da de baixo. A derivada vira uma diferença para trás em vez de para frente: muda a seleção de mip ou o `fwidth` em menos de um pixel. Antes isso caía na cópia de importação, o que valia para o harness (1061 linhas) e para janelas com altura ímpar. Agora é aceito. `-Ddirect.dx12.exactWorldScene=true` volta à cópia.

## Padrões

- **`config/direct-backend.properties`.** Sem a chave `dx12.only`, ou sem o arquivo, o padrão agora é só DX12. Continuam no híbrido:
  - `dx12.only=false`, escrito pelo painel ou depois de três falhas de apresentação;
  - um mod incompatível instalado, registrado como informação em vez de aviso quando a escolha não foi explícita;
  - fora do jogo (testes), sem pasta de config.
- **`enableDx12Preview`.** Agora o padrão é `true`, mas só vale para configurações novas: o NeoForge mantém o valor já salvo.

## Validação

- `test` (93, 1 ignorado), `graphicsTest` (59) e `nativeSmokeTest` passam.
- **No jogo (harness).** O log mostra `Direct DX12 terrain: drawn straight into the backend's scene (no composite)` e `Direct DX12 last world pass: direct (custom vertex)`.
- **Captura.** Feita com `-Ddirect.capture.dir`: cena congelada ao meio-dia, câmera fixa, 1920×1061. Pixels com diferença acima de 2 níveis: 0,28%, 0,76% e 0,41% nos três quadros. Acima de 32 níveis: no máximo 0,003%. As diferenças ficam na água (animação no tempo) e em pixels isolados.

| Execução (harness, Lus) | FPS janela 2 | p95 |
| --- | ---: | ---: |
| novo: terreno na cena + passe direto | 89,9 | 14,1 ms |
| antigo: composite + cópia de importação | 68,1 | 21,7 ms |
| execução rápida anterior, caminho novo | 89,3 | 15,0 ms |

Uma execução de cada, sem repetição alternada. As medições anteriores do caminho antigo deram de 72 a 77 FPS, então o ganho real deve ficar entre +15% e +30%.

## Limites

- Não testado com o Solaris, com o Create nem na instância real.
- Um quadro descartado depois do envio (câmera mudou, falha de captura) deixa o terreno DX12 na cena, e o vanilla desenha as mesmas camadas por cima. A imagem é a mesma geometria, mas o trabalho é duplicado.
