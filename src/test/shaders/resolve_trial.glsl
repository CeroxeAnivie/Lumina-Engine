// Isolated offline variants only. No SSBO, counters or extra plane decoding in production.
#ifndef RESOLVE_TRIAL
#define RESOLVE_TRIAL 0
#endif
#if (RESOLVE_TRIAL & 8)
layout(std430,binding=6) buffer ResolveWork { uint work[]; };
// Stripe by pixel. A diagnostic frame is deliberately excluded from timing.
void countResolve(int slot){
    if(work[0]!=0u){
        uint stripe=(uint(gl_FragCoord.x)+17u*uint(gl_FragCoord.y))&255u;
        atomicAdd(work[1u+stripe*64u+uint(slot)],1u);
    }
}
#define WORK(i) countResolve(i);
#else
#define WORK(i)
#endif
#if (RESOLVE_TRIAL & 1)
// RGBA32F. Certified reverse Z has exponent 97..127. Eight disjoint sets
// of 31 *normal finite* exponents keep all mantissa bits, without an MRT.
// Unrepresentable depths stay positive and take the ordinary strict path.
float signedEvidence(float z,int filterMask){
    uint raw=floatBitsToUint(z),e=raw>>23u;
    if(e<97u||e>127u)return z;
    uint code=1u+(e-97u)+31u*uint(filterMask);
    return uintBitsToFloat(0x80000000u|(code<<23u)|(raw&0x7fffffu));
}
int evidenceMask(float z){return int(((floatBitsToUint(-z)>>23u)-1u)/31u);}
float evidenceDepth(float z){
    if(!(z<0.))return z;
    uint raw=floatBitsToUint(-z);
    uint e=97u+((raw>>23u)-1u)%31u;
    return uintBitsToFloat((e<<23u)|(raw&0x7fffffu));
}
#endif
