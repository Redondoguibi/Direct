// Solaris — correção de cor e mapeamento tonal.
// A entrada do Minecraft já é LDR: as curvas só comprimem acima de um joelho, então os tons
// médios ficam quase intactos e só realces (sol, bloom, luz somada) são suavizados.

// Ombro racional com inclinação 1 no joelho; o ponto branco vai exatamente a 1.
float3 shoulder(float3 x,float knee,float white){
    float range=max(white-knee,0.0001);
    float b=max((range/(1.0-knee)-1.0)/range,0.0);
    float3 excess=max(x-knee,0.0);
    return min(x,knee)+excess/(1.0+excess*b);
}
// Pé: escurece levemente as sombras e mantém 1 fixo.
float3 toe(float3 x,float t){return x*x*(1.0+t)/(x+t);}

// 0 suave: ombro por luminância, preserva a matiz. 1 filme: pé leve e ombro por canal, que
// dessatura as altas luzes. 2 cinema: pé mais forte, joelho mais baixo e realces dessaturados.
float3 tonemap(float3 x){
    float white=max(PackSolarisWhitePoint,0.5);
    int curve=(int)(PackSolarisTonemapCurve+0.5);
    if(curve==0){
        float l=luma(x);
        float m=shoulder(float3(l,l,l),0.55,white).x;
        return x*(m/max(l,0.00001));
    }
    if(curve==1)return shoulder(toe(x,0.015),0.5,white);
    float3 c=shoulder(toe(x,0.05),0.4,white);
    float l=luma(c);
    return lerp(c,float3(l,l,l),smoothstep(0.6,1.0,l)*0.25);
}

// Etapa linear: exposição, balanço de branco, clima e curva de tom.
float3 gradeLinear(float3 c,Solar s){
    c*=Brightness*exp2(Exposure);
    c*=float3(1.0+Temperature*0.1,1.0,1.0-Temperature*0.1);
    float mood=PackSolarisRainMood*s.rain*s.outside;
    if(mood>0.0){float l=luma(c);c=lerp(c,l*float3(0.92,0.97,1.05),mood*0.45)*(1.0-mood*0.15);}
    if(ToneMapping>0.0)c=lerp(c,tonemap(c),saturate(ToneMapping));
    return c;
}

// Etapa de exibição, como no Raydiance/Lus: contraste, saturação, vivacidade, gama, vinheta, grão.
float3 finish(float3 linearColor,float2 uv,float2 pixel){
    float3 c=saturate(toDisplay(linearColor));
    if(abs(Contrast-1.0)>0.001)c=pow(c,max(Contrast,0.05))*pow(0.45,1.0-max(Contrast,0.05));
    float peak=max3(c);
    float chroma=(peak-min3(c))/max(peak,0.0001);
    float saturation=Saturation+PackSolarisVibrance*(1.0-saturate(chroma*1.5));
    if(abs(saturation-1.0)>0.001){float l=luma(c);c=max(lerp(float3(l,l,l),c,saturation),0.0);}
    if(abs(Gamma-1.0)>0.001)c=pow(saturate(c),1.0/max(Gamma,0.05));
    if(Vignette>0.0){
        float2 centered=(uv-0.5)*float2(min(ViewSize.x/max(ViewSize.y,1.0),2.0),1.0);
        c*=1.0-saturate(Vignette)*smoothstep(0.12,0.80,dot(centered,centered));
    }
    if(PackSolarisFilmGrain>0.0){
        float noise=hash12(pixel+frac(FrameIndex*0.61803)*977.0)-0.5;
        float l=luma(c);
        c+=noise*PackSolarisFilmGrain*0.07*(0.35+l*(1.0-l)*2.6);
    }
    return saturate(c);
}
