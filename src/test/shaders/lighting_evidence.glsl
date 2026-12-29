#ifndef LUMINAENGINE_LIGHTING_EVIDENCE_GLSL
#define LUMINAENGINE_LIGHTING_EVIDENCE_GLSL

// DIRECT_GAIN reconstruction alpha only: never treat as receiver opacity or support.
const uint EVIDENCE_UNRESOLVED=0u;
const uint EVIDENCE_INTEGRATED=64u;
const uint EVIDENCE_CURRENT_ONLY=128u;
const uint EVIDENCE_ORDINARY=255u;
uint directEvidenceCode(float alpha){
    return alpha>=0. && alpha<=1. ? uint(floor(alpha*255.+.5)) : EVIDENCE_UNRESOLVED;
}
bool directEvidenceReusable(float alpha){
    uint code=directEvidenceCode(alpha);
    return code==EVIDENCE_INTEGRATED||code==EVIDENCE_ORDINARY;
}
bool directEvidenceUsable(float alpha,bool reusedPacket){
    return directEvidenceReusable(alpha)||(!reusedPacket&&directEvidenceCode(alpha)==EVIDENCE_CURRENT_ONLY);
}
bool directEvidenceDetailEligible(float alpha){return directEvidenceCode(alpha)==EVIDENCE_ORDINARY;}

// D3D row zero is the top of the view. A GL framebuffer's Y index is inverted
// before addressing a D3D-origin imported plane, not when copying the texels.
vec2 lightingGridToNdc(vec2 edgePixel,vec2 extent){
    return edgePixel/extent*vec2(2.,-2.)+vec2(-1.,1.);
}
vec2 lightingNdcToGridPosition(vec2 ndc,ivec2 grid){
    return (ndc*vec2(.5,-.5)+.5)*vec2(grid)-.5;
}
#endif
