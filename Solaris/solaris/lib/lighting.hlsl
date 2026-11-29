// Solaris — luz direcional, oclusão ambiente, sombra de contato e superfícies molhadas.
// Usam só a profundidade visível: objetos fora da tela não projetam sombra nem oclusão.

float solarisAo(float2 uv,float3 p,float3 n,float jitter){
    if(Ssao<=0.0||-p.z>64.0)return 1.0;
    int count=clamp(min((int)PackSolarisAoSamples,qualityBudget(4,8,12)),1,12);
    float2 radius=float2(Projection[0][0],Projection[1][1])*0.5*0.75/max(-p.z,0.2);
    float amount=0.0;
    [loop] for(int i=0;i<12;i++){
        if(i>=count)break;
        float a=(float(i)+jitter)*2.39996;
        float2 q=uv+float2(cos(a),sin(a))*radius*sqrt((float(i)+0.5)/float(count));
        if(!onScreen(q))continue;
        float d=depthAt(q);
        if(d>=0.999999)continue;
        float3 delta=viewPos(q,d)-p;
        float len=length(delta);
        amount+=max(dot(n,delta/max(len,0.0001))-0.1,0.0)*(1.0-smoothstep(0.25,1.5,len))*smoothstep(0.01,0.05,len);
    }
    return 1.0-min(amount/float(count)*Ssao*2.2,0.5)*(1.0-smoothstep(40.0,64.0,-p.z));
}

// O Raydiance zera ContactShadows quando as sombras DX12 do Direct estão ativas.
float solarisContactShadow(float3 p,float3 n,Solar s){
    float strength=ContactShadows*s.outside*s.day*(1.0-s.rain);
    if(strength<=0.0||dot(n,s.sunV)<=0.04)return 1.0;
    float fade=1.0-smoothstep(20.0,40.0,-p.z);
    if(fade<=0.0)return 1.0;
    int count=qualityBudget(6,10,16);
    [loop] for(int i=1;i<=16;i++){
        if(i>count)break;
        float t=float(i)/float(count);
        float3 ray=p+n*0.035+s.sunV*(0.06+t*t*1.4);
        float4 clip=mul(Projection,float4(ray,1.0));
        if(clip.w<=0.0)break;
        float2 q=clip.xy/clip.w*0.5+0.5;
        if(!onScreen(q))break;
        float d=depthAt(q);
        if(d>=0.999999)continue;
        float gap=viewPos(q,d).z-ray.z;
        if(gap>0.025&&gap<0.12+abs(p.z)*0.002)return 1.0-strength*0.65*(1.0-t*0.5)*fade;
    }
    return 1.0;
}

float3 applyLight(float3 c,float2 uv,float3 p,float3 n,float3 rayW,Solar s,float continuity,float jitter){
    float ndl=saturate(dot(n,s.sunV));
    float sunAmount=PackSolarisSunLight*s.outside*(1.0-s.rain*0.75)*continuity*(EyeInWater==0?1.0:0.3);
    float3 sunTint=lerp(float3(1,1,1),lerp(float3(1.10,1.02,0.88),float3(1.22,0.95,0.74),s.dusk),PackSolarisSunWarmth);
    float3 shadeTint=lerp(float3(1,1,1),float3(0.86,0.95,1.12),PackSolarisShadowTint);
    float3 light=lerp(float3(1,1,1),lerp(shadeTint,sunTint*1.08,ndl),sunAmount*saturate(s.day+s.dusk*0.6));
    // Luar: lados voltados à lua um pouco mais claros e frios.
    float moon=saturate(dot(n,-s.sunV));
    light*=lerp(float3(1,1,1),lerp(float3(0.93,0.95,1.0),float3(1.0,1.03,1.09),moon),sunAmount*s.night*0.6);
    c*=light;
    c*=lerp(1.0,solarisContactShadow(p,n,s),continuity);
    c*=lerp(1.0,solarisAo(uv,p,n,jitter),continuity);
    // Recupera detalhe de áreas escuras sem clarear o preto absoluto.
    float l=luma(c);
    c*=1.0+PackSolarisShadowLift*0.6*(1.0-smoothstep(0.01,0.12,l))*smoothstep(0.0005,0.004,l);
    // Chuva: superfícies horizontais externas escurecem e refletem o céu de tempestade.
    float3 nW=mul(InvView,float4(n,0.0)).xyz;
    float wet=PackSolarisWetLook*s.rain*s.outside*smoothstep(0.3,0.8,nW.y)*continuity;
    if(wet>0.0){
        float fresnel=pow(1.0-saturate(dot(n,normalize(-p))),4.0);
        c=c*(1.0-wet*0.28)+solarisSky(reflect(rayW,nW),s)*fresnel*wet*0.35;
    }
    return c;
}
