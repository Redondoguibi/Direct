# Solaris 1.0

Shaderpack nativo DX12 para **Direct + Raydiance**. Todo o pós-processamento roda em HLSL num único passe de mundo do Direct, em resolução cheia. Água, reflexos, vento, sombras projetadas e materiais continuam sendo feitos pela geometria DX12 do Direct, com os valores que o pack envia. Não é um shaderpack Iris/OptiFine e não roda em OpenGL.

## Instalação

1. Copie a pasta `solaris` (ou extraia `Solaris.zip`) para `config/raydiance/shaderpacks/` da instância. O resultado deve ser `config/raydiance/shaderpacks/solaris/raydiance.json`.
2. No jogo: **F7** (Direct) com *Terreno DX12* e *Substituir terreno vanilla* ligados; gráficos **Rápido** ou **Detalhado** (o Fabulous não é suportado pelo passe de mundo).
3. **F8** (Raydiance): ligue *Effects* e *Direct DX12 integration*, depois **Shaderpacks > Solaris**. Os ajustes ficam em **Configurar shaderpack**.

Desligar *Effects* ou *Direct DX12 integration* pausa o pack e remove tudo o que ele ligou; ao religar, ele volta com os mesmos ajustes. Recomenda-se desligar as nuvens do Minecraft se usar as nuvens procedurais.

## O que há para configurar

Além dos controles gerais do Raydiance (saturação, contraste, exposição, gama, temperatura, vinheta, bloom, atmosfera, oclusão ambiente, raios de sol, nitidez, mapeamento tonal, névoa e os efeitos DX12 de água, reflexos, vento e materiais), o Solaris tem 32 controles próprios:

| Categoria | Controles |
| --- | --- |
| Céu | intensidade do céu, tamanho do disco solar, halo solar, brilho e cor do crepúsculo, céu noturno e halo da lua |
| Nuvens | liga/desliga, cobertura, altitude, velocidade, opacidade |
| Névoa | densidade, início, altura (névoa de vale), sol espalhado na névoa |
| Luz | luz direcional, calor do sol, tom frio das sombras, detalhe nas sombras |
| Cor | curva de tom (suave, filme, cinema), vivacidade, ponto branco |
| Lente | raio do bloom, aberração cromática, granulação, reflexo de lente |
| Água e clima | clima chuvoso, chão molhado, tom e turbidez subaquáticos |
| Qualidade | amostras de oclusão e de raios de sol (limitadas pela Qualidade) |

Presets: **Desempenho**, **Equilibrado** (padrão), **Qualidade**, **Cinemático**, **Dia limpo** e **Neutro** (só a geometria DX12, sem pós-processamento visível).

## Custo medido

Intel UHD 630, 1920×1080, teste sintético sem Minecraft (`SolarisDirectTest`), p50 de 40 frames, já descontado o custo fixo da ponte DX12/OpenGL (~4,6 ms, que existe com qualquer pack). Referência: **Lus** com os padrões dele no mesmo teste, ~7,2 ms.

| Preset | Custo do passe |
| --- | ---: |
| Neutro | ~3,9 ms |
| Desempenho | ~7,0 ms |
| Equilibrado | ~12,1 ms |
| Dia limpo | ~12,2 ms |
| Cinemático | ~15,9 ms |
| Qualidade | ~20,6 ms |

Efeitos mais caros, isolados sobre o Equilibrado: bloom ~2,4 ms, raios de sol ~1,7 ms, oclusão ambiente ~0,9 ms, nuvens ~0,8 ms. Névoa, céu, luz direcional, lente e curva de tom custam menos de 0,6 ms cada. Na sua máquina, com o FPS limitado, comece pelo **Desempenho** e ligue os efeitos um a um. Esses números não são FPS no jogo: a cena real, a resolução e o resto do frame mudam o resultado.

## Limites

- Luz direcional, oclusão, sombra de contato, chão molhado e raios de sol usam só a profundidade visível na tela: objetos fora da tela não projetam nada, e bordas finas podem errar.
- A sombra de contato é desligada automaticamente quando as sombras DX12 do Direct estão ativas.
- Sem céu (Nether, End), o céu, a névoa e a luz solar do Solaris não são aplicados.
- O pack foi compilado e renderizado no D3D12 real e lido pelo carregador real do Raydiance, mas **não foi testado dentro do Minecraft**: aparência no mundo, blocos de mods e FPS ainda precisam ser conferidos no jogo.

## Validação

```powershell
# No projeto Direct (compila, renderiza 25 cenários e mede o custo em 1080p):
.\gradlew.bat --init-script Solaris/_validacao/validate.gradle validateSolaris
# No projeto Raydiance (lê o pack com PackRepository/ShaderSourceLoader e confere o contrato de uniforms):
.\gradlew.bat --init-script "C:\Criando Mods\mod\Direct\Solaris\_validacao\validate.gradle" validateSolaris
```

Os controles do pack ocupam os floats 32 a 63 na ordem de `shaderOptions`. Ao adicionar ou reordenar um controle, atualize os `#define` em `lib/contract.hlsl`; o teste do Raydiance falha se a ordem divergir.
