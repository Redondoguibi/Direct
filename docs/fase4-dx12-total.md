# Fase 4 do Direct DX12 total: opção de backend e Create (24/11/2026)

## Opção de backend

O modo só DX12 (o mundo inteiro e a GUI desenhados e apresentados pelo DX12, sem idas e voltas entre OpenGL e DX12) agora tem uma opção própria. O botão **Backend: Híbrido / Só DX12** fica na página principal do painel do Direct. Ao salvar, ele grava `config/direct-backend.properties` (`dx12.only=true`).

- **Quando vale.** A escolha é lida antes dos mixins, então vale no próximo início. As propriedades `-Ddirect.phase1.shadow`, `present` e `skipGl` continuam forçando o modo no harness.
- **Ao ligar.** O botão também liga o DX12 e a substituição do terreno.
- **Log.** O início do jogo registra a decisão numa linha `Direct backend:`: só DX12, híbrido, ou pedido recusado por causa de um mod incompatível.
- **Mods incompatíveis.** O modo fica no híbrido com VulkanMod, ImmediatelyFast, Sodium, Embeddium, Rubidium, Iris, Oculus ou OptiFine. Esses mods substituem o caminho de desenho do Minecraft, e o backend não espelha o que nunca vê. O tooltip do botão diz qual mod bloqueou.
- **Se o backend não inicia.** A janela continua sendo apresentada pelo OpenGL. Os desenhos OpenGL só são cancelados depois que o backend está de pé.

## Create e Flywheel

O Flywheel 1.0.6 vem dentro do Create 6.0.10 (jar-in-jar). Ele desenha os modelos animados do Create (eixos, engrenagens, correias, engenhocas) por instancing, com um pipeline OpenGL próprio que o backend DX12 nunca vê.

O próprio Flywheel já resolve um caso parecido com o Iris:
- **Backends.** Os dois backends de GPU dele (`instancing` e `indirect`) só se declaram suportados enquanto `ShadersModHelper.isShaderPackInUse()` é falso. Com um shaderpack, ele cai no backend `off`.
- **Create com o Flywheel em `off`.** O `KineticBlockEntityRenderer.renderSafe` do Create só pula o desenho quando `VisualizationManager.supportsVisualization` é verdadeiro. Caso contrário, desenha pelos renderizadores comuns de block entity, que passam pelo pipeline do Minecraft.

No modo só DX12, o Direct aciona esse mesmo desvio. O `FlywheelShaderPackMixin` (config `direct.flywheel.mixins.json`, opcional) faz `isShaderPackInUse()` responder verdadeiro. No Flywheel 1.0.6, só essas duas checagens de backend chamam o método, e o Create não chama. O backend `off` também é um `SimpleBackend`, então desligar `isSupported` não serviria: não sobraria backend nenhum. O mixin só se aplica no modo só DX12 com o Flywheel instalado. No modo híbrido, o Flywheel continua com o instancing.

Os mods "Iris + Flywheel compat" mantêm o instancing ligado reescrevendo os shaders do Flywheel para dentro dos programas do Iris. Isso continua em OpenGL e não chega à tela no modo só DX12. O equivalente para o Direct seria um backend DX12 registrado na API pública do Flywheel (`Backend.REGISTRY`), que fica como trabalho futuro.

Com o Flywheel em `off`, a animação de texturas sob demanda (`sodium.animate_visible_textures`) volta a valer no modo só DX12. Ela só era incompatível com os desenhos próprios do Flywheel. O Create tem muitas texturas animadas com interpolação, e o vanilla calcula a mistura entre quadros pixel a pixel em Java a cada tick. Sem a otimização, isso levava 39% do render thread.

## Medições

Harness (`docs/bench/run-case.ps1`): UHD 630, 1080p, distância 12, Raydiance 1.9.5. O mundo `bench` não tem blocos do Create. Os números são as janelas 2 e 3.

| Configuração | FPS | p95 |
| --- | ---: | ---: |
| Lus, híbrido | 35–41 | 25–30 ms |
| **Lus, só DX12** | **79** | 16 ms |
| Lus, híbrido, com Create | 19–20 | 65–75 ms |
| Lus, só DX12, com Create, antes da animação sob demanda | 42 | 49 ms |
| Lus, só DX12, com Create (mesma sessão) | 59–64 | 24–27 ms |
| **Lus, só DX12, com Create (sessão sem sobrecarga, mesmo código)** | **79–81** | 15–16 ms |
| Solaris, híbrido | 24,8 | 42 ms |
| **Solaris, só DX12** | **42** | 25 ms |
| Sodium + Iris + Mellow (referência) | 70 | 31 ms |

- **Atlas.** Com o Create e a animação sob demanda, o atlas voltou a copiar 3 MB por minuto, o mesmo que sem o Create, contra 194 MB antes. A CPU por quadro caiu de 18,2 para 8,5 ms (5,4 sem o Create).
- **Correção (24/11, 14h).** As rodadas de 42 e 59–64 FPS tiveram o servidor integrado sobrecarregado (3 a 5 avisos "Can't keep up"). Com o mesmo código numa sessão sem sobrecarga, o só DX12 com Create deu 79–81 FPS, o mesmo que sem o Create. Não há medição limpa de antes da animação sob demanda. O perfil (39% do render thread animando texturas do Create) é o que sustenta essa correção.

## Limites

- **Create.** Não houve cena com máquinas do Create funcionando. Falta confirmar visualmente que os modelos do Create aparecem e se animam, e medir o FPS com fábricas na tela. Sem instancing, o Create desenha cada block entity pelo caminho comum, que é mais lento com muitas máquinas.
- **Solaris.** No modo só DX12, o log não mostra o tempo de GPU dos passes do Solaris (`pack passes 0.00`). O custo extra por quadro (+17 ms sobre o modo sem pack) indica que eles rodam, mas não houve conferência por imagem.
- **Modpack.** O modpack AEM inteiro (147 mods) roda a 0,24 FPS no harness com ou sem o Direct, então não pôde ser medido ali. É preciso confirmar na instância real.

## Recorte do passe de sombra (item 11 da checklist)

O passe de sombra nativo do Direct é usado pelos efeitos de terreno e pelos packs que pedem sombra (`"shadows": true`; o Solaris pede, o Lus não). Ele desenhava todas as seções num raio de 80 blocos, com as três camadas opacas, num mapa ortográfico de só 96×96 blocos em volta da câmera.

Agora uma seção sai do passe (opção **Avançado > Recorte de sombra**, `shadowCasterCulling`, ligada) quando seus limites reais de vértice, com 1 bloco de margem, satisfazem uma de duas condições:
- **Fora do mapa:** caem inteiros fora do volume do mapa de sombra. Com depth clip ligado, essa geometria não escreve nenhum texel.
- **Sombra fora da vista:** caem fora de um plano do frustum da câmera que andar na direção da luz só afasta (n · d ≤ 0). É a ideia do frustum extrudado do Iris. Se a sombra chegasse a um ponto visível P = C + t·d, C estaria dentro desses planos. O plano próximo não é usado.

Detalhes:
- **Margem.** O vento e as ondas do próprio Direct deslocam no máximo 0,06 × força blocos. Se o pack desloca vértices por conta própria (`packChangesVertices`), não há recorte.
- **Teste.** `shadow_culling_test.exe`, gerado com o renderizador, compara o recorte com força bruta usando as mesmas matrizes do renderizador. Em 120.000 caixas sorteadas, 73,4% foram descartadas e nenhuma escreveria um texel cuja sombra caísse no frustum.

**Medição** com o Solaris, A/B alternado:

| Modo | Desenhos de sombra por quadro | FPS desligado | FPS ligado |
| --- | --- | --- | --- |
| Só DX12 | 127 → 74 (cerca de 30 seções fora) | 40,7 / 40,8; 42,0 / 42,0 | 42,3 / 42,5; 41,9 / 42,2 |
| Híbrido | 127 → 68–74 | 27,0 / 27,2 | 26,8 / 27,0 |

O recorte tira 42% dos desenhos de sombra, mas o FPS quase não muda: o passe de sombra não é o gargalo do Solaris. O JFR do Solaris no só DX12 mostra o render thread 34% do tempo em `isWorldFrameReady` e `isCurrentFrameSlotReady`. Isso é espera pela GPU, porque o quadro é limitado pelos passes de mundo do próprio pack (~11,8 ms de GPU no híbrido).
