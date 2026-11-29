// Solaris — contrato do passe de mundo nativo do Direct (API 1.5), preenchido pelo Raydiance.
// t0: cena completa do mundo; t1: profundidade da cena (0..1, fundo = 1); s0: linear/clamp.
// b0: DirectFrameData = (segundos, largura, altura, frame) e 252 floats de DirectUniforms.
Texture2D<float4> DirectInput:register(t0);
Texture2D<float> DirectDepth:register(t1);
SamplerState DirectSampler:register(s0);
cbuffer DirectConstants:register(b0){float4 DirectFrameData;float4 DirectUniforms[63];};

float val(int i){return DirectUniforms[i/4][i%4];}
// O Java envia matrizes JOML por coluna; a transposição devolve a matriz matemática para mul(M,v).
float4x4 uniformMatrix(int row){return transpose(float4x4(DirectUniforms[row],DirectUniforms[row+1],DirectUniforms[row+2],DirectUniforms[row+3]));}

// Controles gerais do Raydiance (F8), floats 0..23. 17..23 vão para a geometria DX12 do Direct.
#define Saturation val(0)
#define Contrast val(1)
#define Brightness val(2)
#define Exposure val(3)
#define Gamma val(4)
#define Temperature val(5)
#define Vignette val(6)
#define Strength val(7)
#define Bloom val(8)
#define BloomThreshold val(9)
#define Atmosphere val(10)
#define ContactShadows val(11)
#define Ssao val(12)
#define GodRays val(13)
#define Sharpen val(14)
#define ToneMapping val(15)
#define FogDistance val(16)

// Controles do Solaris, floats 32..63, na MESMA ordem de shaderOptions em raydiance.json.
#define PackSolarisSkyIntensity val(32)
#define PackSolarisSunSize val(33)
#define PackSolarisSunHalo val(34)
#define PackSolarisHorizonGlow val(35)
#define PackSolarisTwilightHue val(36)
#define PackSolarisNightSky val(37)
#define PackSolarisClouds val(38)
#define PackSolarisCloudCover val(39)
#define PackSolarisCloudHeight val(40)
#define PackSolarisCloudSpeed val(41)
#define PackSolarisCloudDensity val(42)
#define PackSolarisFogDensity val(43)
#define PackSolarisFogStart val(44)
#define PackSolarisFogHeight val(45)
#define PackSolarisFogScatter val(46)
#define PackSolarisSunLight val(47)
#define PackSolarisSunWarmth val(48)
#define PackSolarisShadowTint val(49)
#define PackSolarisShadowLift val(50)
#define PackSolarisTonemapCurve val(51)
#define PackSolarisVibrance val(52)
#define PackSolarisWhitePoint val(53)
#define PackSolarisBloomRadius val(54)
#define PackSolarisChromatic val(55)
#define PackSolarisFilmGrain val(56)
#define PackSolarisLensFlare val(57)
#define PackSolarisRainMood val(58)
#define PackSolarisWetLook val(59)
#define PackSolarisUnderwaterTint val(60)
#define PackSolarisUnderwaterFog val(61)
#define PackSolarisAoSamples val(62)
#define PackSolarisRaySamples val(63)

// Estado do frame, floats 64..146.
#define Projection uniformMatrix(16)
#define InvProjection uniformMatrix(20)
#define InvView uniformMatrix(24)
#define SunView float3(val(128),val(129),val(130))
#define Daylight val(131)
#define Rain val(132)
#define Thunder val(133)
#define Time val(134)
#define CameraPosition float3(val(136),val(137),val(138))
#define EyeSkyLight val(140)
#define EyeInWater ((int)val(141))
#define Quality ((int)val(142))
#define Fxaa (val(143)>0.5)
#define SkyColor float3(val(144),val(145),val(146))
#define ViewSize DirectFrameData.yz
#define Texel (1.0/DirectFrameData.yz)
#define FrameIndex DirectFrameData.w
