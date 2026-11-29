// Solaris — filtros de tela, bloom, raios de sol e reflexo de lente.

// FXAA leve, nitidez e aberração cromática sobre a imagem de entrada (espaço de exibição).
float3 filterInput(float2 uv,float3 center){
    float3 c=center;
    if(PackSolarisChromatic>0.0){
        float2 offset=(uv-0.5)*PackSolarisChromatic*0.006;
        c.r=sceneAt(uv+offset).r;
        c.b=sceneAt(uv-offset).b;
    }
    if(!Fxaa&&Sharpen<=0.0)return c;
    float3 left=sceneAt(uv-float2(Texel.x,0.0)),right=sceneAt(uv+float2(Texel.x,0.0));
    float3 down=sceneAt(uv-float2(0.0,Texel.y)),up=sceneAt(uv+float2(0.0,Texel.y));
    float lc=luma(c),l=luma(left),r=luma(right),d=luma(down),u=luma(up);
    float low=min(lc,min(min(l,r),min(d,u))),high=max(lc,max(max(l,r),max(d,u)));
    if(Fxaa&&high-low>max(0.035,high*0.13)){
        float3 along=abs(l+r-2.0*lc)>abs(d+u-2.0*lc)?(down+up)*0.5:(left+right)*0.5;
        c=lerp(c,along,0.30);
    }
    if(Sharpen>0.0){
        float3 localLow=min(c,min(min(left,right),min(down,up))),localHigh=max(c,max(max(left,right),max(down,up)));
        c=clamp(c+(c-(left+right+down+up)*0.25)*min(Sharpen,1.0)*0.25,localLow,localHigh);
    }
    return c;
}

float3 bloomTap(float2 uv,float threshold){
    float3 tap=toLinear(sceneAt(uv));
    float l=luma(tap);
    return tap*(max(l-threshold,0.0)/max(l,0.0001));
}
// Bloom de passe único em anéis fixos: todos os pixels leem os mesmos deslocamentos (cache
// coerente) e o filtro bilinear de cada leitura já faz a média de 4 texels. Qualidade: 4/8/14 leituras.
float3 solarisBloom(float2 uv){
    if(Bloom<=0.0)return float3(0,0,0);
    float threshold=saturate(BloomThreshold)*saturate(BloomThreshold);
    float2 radius=PackSolarisBloomRadius*0.012*float2(ViewSize.y/ViewSize.x,1.0);
    float3 sum=float3(0,0,0);float weights=0.0;
    // Anel externo: 4 diagonais sempre; mais 4 eixos na qualidade alta.
    [unroll] for(int i=0;i<8;i++){
        if((i&1)==1&&Quality<2)continue;
        float a=float(i)*0.7853982+0.7853982;
        sum+=bloomTap(uv+float2(cos(a),sin(a))*radius,threshold)*0.55;weights+=0.55;
    }
    // Anel interno, girado em relação ao externo.
    if(Quality>=1){
        int inner=Quality>=2?6:4;
        [unroll] for(int j=0;j<6;j++){
            if(j>=inner)break;
            float a=float(j)*6.2831853/float(inner)+0.3926991;
            sum+=bloomTap(uv+float2(cos(a),sin(a))*radius*0.45,threshold);weights+=1.0;
        }
    }
    return sum/weights*Bloom*1.8;
}

bool sunScreen(Solar s,out float2 sunUv){
    float4 clip=mul(Projection,float4(s.sunV,0.0));
    sunUv=float2(0.5,0.5);
    if(clip.w<=0.001)return false;
    sunUv=clip.xy/clip.w*0.5+0.5;
    return true;
}

// Raios crepusculares: marcha em direção ao sol contando céu visível na profundidade.
float3 solarisRays(float2 uv,Solar s,float jitter){
    float strength=GodRays*saturate(s.day+s.dusk*0.8)*(1.0-s.rain);
    if(strength<=0.0||EyeInWater!=0)return float3(0,0,0);
    float2 sunUv;
    if(!sunScreen(s,sunUv))return float3(0,0,0);
    float2 aspect=float2(ViewSize.x/ViewSize.y,1.0);
    float radial=1.0-smoothstep(0.05,0.7,length((uv-sunUv)*aspect));
    if(radial<=0.0)return float3(0,0,0);
    int count=clamp(min((int)PackSolarisRaySamples,qualityBudget(6,10,16)),2,24);
    float2 stepUv=(sunUv-uv)/float(count);
    float2 q=uv+stepUv*jitter;
    float visible=0.0,weight=1.0,total=0.0;
    [loop] for(int i=0;i<24;i++){
        if(i>=count)break;
        q+=stepUv;
        if(any(q<0.0)||any(q>1.0))break;
        visible+=step(0.999999,depthAt(q))*weight;
        total+=weight;
        weight*=0.94;
    }
    float3 tint=lerp(float3(1.0,0.90,0.72),twilightColor(),s.dusk);
    return tint*visible/max(total,0.0001)*radial*radial*strength*0.35;
}

// Reflexos internos da lente quando o próprio sol está visível.
float3 solarisFlare(float2 uv,Solar s){
    float strength=PackSolarisLensFlare*saturate(s.day+s.dusk)*(1.0-s.rain);
    if(strength<=0.0||EyeInWater!=0)return float3(0,0,0);
    float2 sunUv;
    if(!sunScreen(s,sunUv)||any(sunUv<0.0)||any(sunUv>1.0))return float3(0,0,0);
    float visible=0.0;
    [unroll] for(int i=0;i<5;i++){
        float2 o=float2(i==1?1:(i==2?-1:0),i==3?1:(i==4?-1:0))*Texel*6.0;
        visible+=step(0.999999,depthAt(clamp(sunUv+o,0.0,1.0)));
    }
    visible/=5.0;
    if(visible<=0.0)return float3(0,0,0);
    float2 aspect=float2(ViewSize.x/ViewSize.y,1.0);
    float2 axis=0.5-sunUv;
    float3 sum=float3(0,0,0);
    static const float positions[4]={0.55,1.15,1.55,2.05};
    static const float sizes[4]={0.035,0.08,0.025,0.14};
    static const float3 colors[4]={float3(1.0,0.75,0.45),float3(0.45,0.70,1.0),float3(1.0,0.55,0.75),float3(0.55,1.0,0.75)};
    [unroll] for(int g=0;g<4;g++){
        float d=length((uv-(sunUv+axis*positions[g]))*aspect);
        sum+=colors[g]*(1.0-smoothstep(sizes[g]*0.4,sizes[g],d))*0.07;
    }
    sum+=lerp(float3(1.0,0.9,0.75),twilightColor(),s.dusk)*pow(1.0-saturate(length((uv-sunUv)*aspect)*1.6),4.0)*0.25;
    return sum*visible*strength;
}
