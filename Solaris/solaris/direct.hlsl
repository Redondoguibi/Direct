// Solaris 1.0 — shaderpack nativo DX12 para Direct + Raydiance.
// Um único passe de mundo em resolução cheia. Configure em F8 > Shaderpacks > Configurar shaderpack.
// Padrões, faixas e presets ficam em raydiance.json; as escolhas pessoais ficam fora do pack.
#include "lib/contract.hlsl"
#include "lib/common.hlsl"
#include "lib/sky.hlsl"
#include "lib/lighting.hlsl"
#include "lib/lens.hlsl"
#include "lib/grade.hlsl"

float4 shade(float2 uv,float2 pixel){
    float4 original=DirectInput.Load(int3((int2)pixel,0));
    // Força 0 é identidade exata, inclusive alfa.
    if(Strength<=0.0)return original;
    Solar s=solarState();
    float depth=depthAt(uv);
    float3 p=viewPos(uv,depth);
    // Derivadas calculadas para o quad inteiro antes de qualquer desvio entre céu e geometria.
    float3 dx=ddx(p),dy=ddy(p);
    float3 crossed=cross(dx,dy);
    float3 n=crossed/max(length(crossed),0.00001);
    if(dot(n,-p)<0.0)n=-n;
    float continuity=1.0-smoothstep(0.05,0.20,max(length(dx),length(dy))/max(abs(p.z),0.5));
    bool sky=depth>=0.999999;
    float3 rayV=p/max(length(p),0.0001);
    float3 rayW=mul(InvView,float4(rayV,0.0)).xyz;
    float dist=sky?100000.0:length(p);
    float jitter=interleavedNoise(pixel);

    float3 c=toLinear(filterInput(uv,original.rgb));
    if(sky)c=applySky(c,rayW,s);
    else{
        c=applyLight(c,uv,p,n,rayW,s,continuity,jitter);
        c=applyFog(c,p,rayW,s,dist);
    }
    c=applyWater(c,dist,s);
    c+=solarisRays(uv,s,jitter)+solarisBloom(uv)+solarisFlare(uv,s);
    c=gradeLinear(c,s);
    return float4(lerp(original.rgb,finish(c,uv,pixel),saturate(Strength)),original.a);
}

float4 main(float4 position:SV_Position):SV_Target0{
    return shade(float2(position.x/ViewSize.x,1.0-position.y/ViewSize.y),position.xy);
}
