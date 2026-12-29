#version 330
#moj_import <luminaengine:resolve_trial.glsl>
uniform sampler2D ReceiverDistanceSampler;
uniform sampler2D ReceiverMotionSampler;
uniform sampler2D DepthSampler;
#moj_import <luminaengine:receiver_geometry.glsl>
#define RASTER_PLANE_GUIDE
layout(std140) uniform OpticalFrame { mat4 ViewFromClip; mat4 ViewRotation; mat4 ClipFromWorldVector; };
#moj_import <luminaengine:receiver_plane.glsl>
#ifdef CONTINUOUS_SHEET
#moj_import <luminaengine:lighting_evidence.glsl>
#ifdef RECEIVER_IDENTITY
uniform usampler2D ReceiverIdentitySampler;
uniform sampler2D InSampler;
uniform sampler2D SpecularSampler;
uniform sampler2D IndirectSampler;
uniform sampler2D PenumbraSampler;
// The identity variant proves that the four *values* may be filtered, not
// just the surface. Never filter packed records or partial validity bits.
bool fullLight(vec4 value){
    return value.a==1. && all(greaterThanEqual(value.rgb,vec3(0.))) && !any(isinf(value.rgb));
}
int filterMask=7;
bool filterable(ivec2 tap,ivec2 grid){
#if (RESOLVE_TRIAL & 9)
    if(!fullLight(texelFetch(InSampler,tap,0))){filterMask&=6;WORK(4)}
    if(all(equal(textureSize(PenumbraSampler,0),grid))){
        vec4 e=texelFetch(PenumbraSampler,tap,0);
        if(!(abs(e.r)<=1. && e.g==0.)){filterMask&=6;WORK(5)}
    }
    if(all(equal(textureSize(IndirectSampler,0),grid))&&!fullLight(texelFetch(IndirectSampler,tap,0))){filterMask&=5;WORK(6)}
    if(all(equal(textureSize(SpecularSampler,0),grid))&&!fullLight(texelFetch(SpecularSampler,tap,0))){filterMask&=3;WORK(7)}
    return true;
#else
    if(!fullLight(texelFetch(InSampler,tap,0)))return false;
    if(all(equal(textureSize(PenumbraSampler,0),grid))){
        vec4 e=texelFetch(PenumbraSampler,tap,0);
        if(!(abs(e.r)<=1. && e.g==0.))return false;
    }
    if(all(equal(textureSize(SpecularSampler,0),grid))&&!fullLight(texelFetch(SpecularSampler,tap,0)))return false;
    if(all(equal(textureSize(IndirectSampler,0),grid))&&!fullLight(texelFetch(IndirectSampler,tap,0)))return false;
    return true;
#endif
}
#endif

// One witness rectangle for all display pixels of a bilinear quad and all
// four tap centres. Any supercover path is wholly inside this rectangle.
// In contrast to an endpoint test, a single uncovered/intersecting pixel
// invalidates the certificate. The display resolver then does its own walk.
bool certifySheet(ivec2 base,vec4 a){
    ivec2 grid=textureSize(ReceiverDistanceSampler,0),screen=textureSize(DepthSampler,0);
    if(any(greaterThanEqual(base+1,grid))||any(greaterThan(screen,4*grid))||!(a.w>0.)){WORK(52) return false;}
    vec2 first=lightingGridToNdc(vec2(base)+.5,vec2(grid));
    vec2 last=lightingGridToNdc(vec2(base)+1.5,vec2(grid));
    vec2 low=(vec2(first.x,last.y)*.5+.5)*vec2(screen);
    vec2 high=(vec2(last.x,first.y)*.5+.5)*vec2(screen);
    // The reverse pixel mapping can round a centre onto either side of a
    // cell boundary. Include both possible receiver witness pixels.
    vec2 slack=vec2(screen)*2.e-7;
    ivec2 lo=ivec2(floor(low-slack)),hi=ivec2(floor(high+slack));
    if(any(lessThan(lo,ivec2(0)))||any(greaterThanEqual(hi,screen))||any(greaterThan(hi-lo,ivec2(5)))){WORK(53) return false;}
    vec4 packet=texelFetch(ReceiverMotionSampler,lo,0);
    if(any(isnan(packet))||any(isinf(packet))||!staticReceiver(packet.rg)
        ||packet.y<=0.||packet.a<0.||packet.r==POINT_MASK_GAP||receiverTag(packet)==0u){WORK(54) return false;}
    vec3 normal=receiverSheet(packet.rg);
    vec2 pixel=2./vec2(screen);
    vec2 mid=(vec2(lo+hi)+1.)*.5*pixel-1.;
    vec2 halfSpan=.5*vec2(hi-lo)*pixel;
    float error=0.,minDepth=1.;
    for(int y=lo.y;y<=hi.y;++y)for(int x=lo.x;x<=hi.x;++x){
        ivec2 p=ivec2(x,y);
        // The positive raster behind a partial layer remains its own surface.
        // A negative cutout packet cannot witness or veto this certificate.
        float z=texelFetch(DepthSampler,p,0).r;
        WORK(61)
        if(!(z>0.&&z<=1.)){WORK(55) return false;}
        vec4 b=texelFetch(ReceiverMotionSampler,p,0);
        if(any(isnan(b))||any(isinf(b))||b.r!=packet.r||b.y<=0.||b.b!=packet.b||b.a<0.
                ||receiverAxis(b.rg)!=receiverAxis(packet.rg)){WORK(56) return false;}
        vec2 ndc=(vec2(p)+.5)*pixel-1.;
        error=max(error,abs(dot(a.xyz,vec3(ndc,1.))-z));
        minDepth=min(minDepth,z);
    }
#ifdef RECEIVER_IDENTITY
    if(any(notEqual(textureSize(ReceiverIdentitySampler,0),grid))||any(notEqual(textureSize(InSampler,0),grid))){WORK(57) return false;}
    uvec2 owner=uvec2(0);
#endif
    for(int i=0;i<4;++i){
        ivec2 tap=base+ivec2(i&1,i>>1);
#ifdef RECEIVER_IDENTITY
        // Ordinary static receivers group by instance and geometry, not
        // triangle. Leave every handoff to the display's gain-aware vote.
        uvec4 id=texelFetch(ReceiverIdentitySampler,tap,0);
        if(id.w!=1u||any(equal(id.xyz,uvec3(0xffffffffu)))){WORK(2) return false;}
        if(i==0)owner=id.xy;
        else if(any(notEqual(owner,id.xy))){WORK(3) return false;}
        if(!filterable(tap,grid))return false;
#endif
        vec4 b=i==0?a:opticalReceiverPlane(ReceiverDistanceSampler,tap);
        if(!(b.w>0.&&b.w<=1.)){WORK(58) return false;}
        vec3 n=(vec4(b.xy,-1.,b.z)*ClipFromWorldVector).xyz;
        float m=length(n);
        if(!(m>0.&&abs(dot(n,normal))>=.99975*m)){WORK(59) return false;}
        vec3 delta=b.xyz-a.xyz;
        float bound=error+abs(dot(delta,vec3(mid,1.)))+dot(abs(delta.xy),halfSpan);
        float tolerance=max(1.e-8,minDepth*2.e-4+dot(abs(b.xy),pixel)/128.);
        // Leave slack for the floating-point arithmetic in planeSupport.
        if(!(bound<=.35*tolerance)){WORK(60) return false;}
    }
    return true;
}
#endif
out vec4 fragColor;

void main() {
    ivec2 p=ivec2(gl_FragCoord.xy);
    fragColor=opticalReceiverPlane(ReceiverDistanceSampler,p);
#ifdef CONTINUOUS_SHEET
    // The producer's ReceiverDistanceSampler stores the sheet plane in its
    // signed distance component.  Preserve that sign when the current quad is
    // certified; do not turn a valid zero/empty witness into an invented plane.
    WORK(0)
    if(certifySheet(p,fragColor) && fragColor.w>0.){
#ifdef RECEIVER_IDENTITY
        WORK(1) WORK(8+filterMask)
#if (RESOLVE_TRIAL & 1)
        fragColor.w=signedEvidence(fragColor.w,filterMask);
#else
        if(filterMask==7)fragColor.w=-fragColor.w;
#endif
#else
        fragColor.w=-fragColor.w;
#endif
    }
#endif
}
