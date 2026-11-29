// Solaris — utilidades: amostragem, espaço de cor, ruído e estado solar.
static const float3 LUMA=float3(0.2126,0.7152,0.0722);
float luma(float3 c){return dot(c,LUMA);}
float max3(float3 c){return max(c.r,max(c.g,c.b));}
float min3(float3 c){return min(c.r,min(c.g,c.b));}
// A imagem do Minecraft está em espaço de exibição; luz, névoa e bloom somam em espaço linear.
// Gama 2,0 (quadrado/raiz) em vez de pow 2,2: bem mais barato na iGPU e ida e volta exata.
float3 toLinear(float3 c){return c*c;}
float3 toDisplay(float3 c){return sqrt(max(c,0.0));}
// Ruído de gradiente intercalado: padrão estruturado, mais amigável ao cache que um hash por pixel.
float interleavedNoise(float2 pixel){return frac(52.9829189*frac(dot(pixel,float2(0.06711056,0.00583715))));}

// UV lógico na convenção GL (origem inferior esquerda), como no Lus.
float3 sceneAt(float2 uv){return DirectInput.SampleLevel(DirectSampler,float2(uv.x,1.0-uv.y),0).rgb;}
float depthAt(float2 uv){
    int2 size=(int2)ViewSize;
    int2 pixel=clamp((int2)floor(float2(uv.x,1.0-uv.y)*ViewSize),int2(0,0),size-1);
    return DirectDepth.Load(int3(pixel,0));
}
float3 viewPos(float2 uv,float depth){
    float4 p=mul(InvProjection,float4(uv*2.0-1.0,depth*2.0-1.0,1.0));
    return abs(p.w)<0.00001?float3(0.0,0.0,-100000.0):p.xyz/p.w;
}
bool onScreen(float2 uv){return all(uv>Texel)&&all(uv<1.0-Texel);}

float hash12(float2 p){float3 q=frac(p.xyx*0.1031);q+=dot(q,q.yzx+33.33);return frac((q.x+q.y)*q.z);}
float valueNoise(float2 p){
    float2 i=floor(p),f=frac(p);f=f*f*(3.0-2.0*f);
    return lerp(lerp(hash12(i),hash12(i+float2(1,0)),f.x),lerp(hash12(i+float2(0,1)),hash12(i+float2(1,1)),f.x),f.y);
}
float fbm(float2 p,int octaves){
    float sum=0.0,amplitude=0.5,norm=0.0;
    [unroll] for(int i=0;i<5;i++){
        if(i<octaves){sum+=valueNoise(p)*amplitude;norm+=amplitude;}
        p=mul(float2x2(1.6,1.2,-1.2,1.6),p)+11.7;amplitude*=0.5;
    }
    return sum/max(norm,0.0001);
}

// Hora do dia a partir da direção real do sol, sem depender do relógio do mundo.
struct Solar{float3 sunV;float3 sunW;float up;float day;float dusk;float night;float outside;float rain;};
Solar solarState(){
    Solar s;
    float len=length(SunView);
    s.sunV=len>0.0001?SunView/len:float3(0,1,0);
    s.sunW=mul(InvView,float4(s.sunV,0.0)).xyz;
    s.up=s.sunW.y;
    s.day=smoothstep(-0.06,0.22,s.up);
    s.dusk=1.0-smoothstep(0.0,0.32,abs(s.up+0.02));
    s.night=1.0-smoothstep(-0.22,0.02,s.up);
    // Sem céu (Nether/End) a luz de céu da câmera é zero: nada solar é aplicado.
    s.outside=smoothstep(0.04,0.6,EyeSkyLight);
    s.rain=saturate(max(Rain,Thunder*0.8));
    return s;
}
int qualityBudget(int low,int medium,int high){return Quality<=0?low:(Quality==1?medium:high);}
