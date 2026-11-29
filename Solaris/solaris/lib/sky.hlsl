// Solaris — céu, sol, lua, nuvens, névoa de altura e água. Tudo em espaço linear.

float3 twilightColor(){return lerp(float3(1.0,0.42,0.55),float3(1.0,0.52,0.18),PackSolarisTwilightHue);}

float3 solarisSky(float3 rayW,Solar s){
    float h=saturate(rayW.y);
    float horizon=pow(1.0-h,4.0);
    float3 vanilla=toLinear(saturate(SkyColor));
    float3 dayZenith=lerp(float3(0.10,0.27,0.70),vanilla,0.35);
    float3 dayHorizon=float3(0.58,0.72,0.90);
    float night=1.0+PackSolarisNightSky*3.0;
    float3 zenith=lerp(float3(0.004,0.007,0.022)*night,dayZenith,s.day);
    float3 hor=lerp(float3(0.014,0.021,0.050)*night,dayHorizon,s.day);
    // O crepúsculo se concentra no lado do sol.
    float2 flatRay=rayW.xz/max(length(rayW.xz),0.0001),flatSun=s.sunW.xz/max(length(s.sunW.xz),0.0001);
    float azimuth=dot(flatRay,flatSun)*0.5+0.5;
    float glow=s.dusk*PackSolarisHorizonGlow*(0.35+0.65*azimuth*azimuth);
    hor=lerp(hor,twilightColor()*(0.30+0.70*azimuth),glow);
    zenith=lerp(zenith,twilightColor()*0.25,glow*0.25);
    float3 sky=lerp(zenith,hor,horizon);
    if(rayW.y<0.0)sky=hor*lerp(0.55,1.0,exp(rayW.y*8.0));
    return lerp(sky,float3(0.27,0.30,0.35)*(0.10+0.90*s.day),s.rain*0.85);
}

float3 solarisSun(float3 rayW,Solar s){
    float c=dot(rayW,s.sunW);
    float edge=lerp(0.99965,0.9972,PackSolarisSunSize);
    float disk=smoothstep(edge,lerp(edge,1.0,0.35),c);
    float halo=(pow(saturate(c),80.0)*0.7+pow(saturate(c),10.0)*0.18)*PackSolarisSunHalo;
    float3 tint=lerp(float3(1.0,0.96,0.88),twilightColor()*float3(1.0,0.9,0.9),s.dusk);
    float visible=smoothstep(-0.05,0.02,s.up)*(1.0-s.rain);
    return tint*(disk*5.0+halo*1.6)*visible;
}

float3 solarisMoon(float3 rayW,Solar s){
    float c=saturate(dot(rayW,-s.sunW));
    return float3(0.50,0.62,0.95)*(pow(c,60.0)*0.35+pow(c,6.0)*0.03)*PackSolarisNightSky*s.night*(1.0-s.rain);
}

// Plano de nuvens procedural com auto-sombreamento por uma segunda amostra na direção do sol.
float4 solarisClouds(float3 rayW,Solar s){
    if(PackSolarisClouds<0.5||rayW.y<0.015)return float4(0,0,0,0);
    float travel=(PackSolarisCloudHeight-CameraPosition.y)/rayW.y;
    if(travel<=0.0||travel>24000.0)return float4(0,0,0,0);
    float2 wind=float2(1.0,0.35)*Time*PackSolarisCloudSpeed;
    float2 p=(CameraPosition.xz+rayW.xz*travel+wind)/190.0;
    int octaves=qualityBudget(2,3,4);
    float cover=saturate(PackSolarisCloudCover+s.rain*0.35);
    float shape=smoothstep(1.0-cover,1.25-cover,fbm(p,octaves));
    if(shape<=0.0)return float4(0,0,0,0);
    // O auto-sombreamento só precisa da forma grossa: menos oitavas.
    float shadowed=smoothstep(1.0-cover,1.25-cover,fbm(p+s.sunW.xz*0.12,max(octaves-1,2)));
    float lit=1.0-shadowed*0.6;
    float3 sunColor=lerp(float3(1.0,0.97,0.92),twilightColor(),s.dusk);
    float3 color=lerp(float3(0.025,0.032,0.06),sunColor*lerp(0.55,1.0,lit),saturate(s.day+s.dusk*0.35));
    color+=sunColor*pow(saturate(dot(rayW,s.sunW)),10.0)*s.day*(1.0-shape*0.6)*0.7;
    color=lerp(color,float3(0.30,0.32,0.36)*(0.12+0.88*s.day),s.rain*0.7);
    float alpha=shape*PackSolarisCloudDensity*smoothstep(0.015,0.16,rayW.y)*(1.0-smoothstep(9000.0,24000.0,travel));
    return float4(color,saturate(alpha));
}

// Substitui só o fundo do céu; sol, lua, estrelas e nuvens vanilla ficam por cima.
float3 applySky(float3 c,float3 rayW,Solar s){
    float amount=saturate(Atmosphere*PackSolarisSkyIntensity);
    if(amount<=0.0)return c;
    float3 features=max(c-toLinear(saturate(SkyColor))*1.05,0.0);
    float3 sky=solarisSky(rayW,s)+solarisSun(rayW,s)+solarisMoon(rayW,s);
    float4 clouds=solarisClouds(rayW,s);
    sky=lerp(sky,clouds.rgb,clouds.a);
    return lerp(c,sky+features*(1.0-clouds.a*0.85),amount);
}

// Névoa de altura com espalhamento do sol (perspectiva aérea).
float3 applyFog(float3 c,float3 posV,float3 rayW,Solar s,float dist){
    float density=PackSolarisFogDensity*Atmosphere;
    if(density<=0.0||EyeInWater!=0)return c;
    float worldY=mul(InvView,float4(posV,0.0)).y+CameraPosition.y;
    float height=exp2(-max(0.5*(worldY+CameraPosition.y)-PackSolarisFogHeight,0.0)/48.0);
    float reach=max(dist-PackSolarisFogStart,0.0)/max(FogDistance,0.25);
    float amount=1.0-exp(-reach*density*0.006*(0.35+0.65*height)*(1.0+s.rain*2.0));
    amount=min(amount,0.92)*lerp(0.35,1.0,s.outside);
    float3 fog=solarisSky(normalize(float3(rayW.x,0.04,rayW.z)),s)*lerp(0.06,1.0,s.outside);
    float scatter=pow(saturate(dot(rayW,s.sunW)),6.0)*PackSolarisFogScatter*saturate(s.day+s.dusk)*(1.0-s.rain)*s.outside;
    fog+=lerp(float3(1.0,0.86,0.62),twilightColor(),s.dusk)*scatter*0.8;
    return lerp(c,fog,amount);
}

float3 applyWater(float3 c,float dist,Solar s){
    if(EyeInWater!=1)return c;
    float3 water=float3(0.015,0.13,0.17)*lerp(0.15,1.0,saturate(EyeSkyLight*(0.3+0.7*s.day)));
    float amount=(1.0-exp(-min(dist,160.0)*0.07*PackSolarisUnderwaterFog))*0.9;
    c=lerp(c,water,amount);
    return c*lerp(float3(1,1,1),float3(0.70,1.0,1.06),PackSolarisUnderwaterTint);
}
