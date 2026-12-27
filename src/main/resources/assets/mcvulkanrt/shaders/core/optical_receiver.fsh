#version 330
uniform sampler2D ReceiverDistanceSampler;
uniform sampler2D ReceiverMotionSampler;
uniform sampler2D DepthSampler;
#moj_import <mcvulkanrt:receiver_geometry.glsl>
#define RASTER_PLANE_GUIDE
layout(std140) uniform OpticalFrame { mat4 ViewFromClip; mat4 ViewRotation; mat4 ClipFromWorldVector; };
#moj_import <mcvulkanrt:receiver_plane.glsl>
#ifdef CONTINUOUS_SHEET
#moj_import <mcvulkanrt:lighting_evidence.glsl>
#ifdef CUTOUT_WITNESSES
#moj_import <mcvulkanrt:cutout_layers.glsl>
#endif

// One witness rectangle for all display pixels of a bilinear quad and all
// four tap centres. Any supercover path is wholly inside this rectangle.
// In contrast to an endpoint test, a single uncovered/intersecting pixel
// invalidates the certificate. The display resolver then does its own walk.
bool certifySheet(ivec2 base,vec4 a){
    ivec2 grid=textureSize(ReceiverDistanceSampler,0),screen=textureSize(DepthSampler,0);
    if(any(greaterThanEqual(base+1,grid))||any(greaterThan(screen,4*grid))||!(a.w>0.))return false;
    vec2 first=lightingGridToNdc(vec2(base)+.5,vec2(grid));
    vec2 last=lightingGridToNdc(vec2(base)+1.5,vec2(grid));
    vec2 low=(vec2(first.x,last.y)*.5+.5)*vec2(screen);
    vec2 high=(vec2(last.x,first.y)*.5+.5)*vec2(screen);
    // The reverse pixel mapping can round a centre onto either side of a
    // cell boundary. Include both possible receiver witness pixels.
    vec2 slack=vec2(screen)*2.e-7;
    ivec2 lo=ivec2(floor(low-slack)),hi=ivec2(floor(high+slack));
    if(any(lessThan(lo,ivec2(0)))||any(greaterThanEqual(hi,screen))||any(greaterThan(hi-lo,ivec2(5))))return false;
    vec4 packet=texelFetch(ReceiverMotionSampler,lo,0);
    if(any(isnan(packet))||any(isinf(packet))||!staticReceiver(packet.rg)
        ||packet.y<=0.||packet.a<0.||packet.r==POINT_MASK_GAP||receiverTag(packet)==0u)return false;
    vec3 normal=receiverSheet(packet.rg);
    vec2 pixel=2./vec2(screen);
    vec2 mid=(vec2(lo+hi)+1.)*.5*pixel-1.;
    vec2 halfSpan=.5*vec2(hi-lo)*pixel;
    float error=0.,minDepth=1.;
    for(int y=lo.y;y<=hi.y;++y)for(int x=lo.x;x<=hi.x;++x){
        ivec2 p=ivec2(x,y);
#ifdef CUTOUT_WITNESSES
        uint index=uint(y)*layerWidth+uint(x);
        if(firstNode[index]!=0u||cutoutRasterFallback(index))return false;
#endif
        float z=texelFetch(DepthSampler,p,0).r;
        if(!(z>0.&&z<=1.))return false;
        vec4 b=texelFetch(ReceiverMotionSampler,p,0);
        if(any(isnan(b))||any(isinf(b))||b.r!=packet.r||b.y<=0.||b.b!=packet.b||b.a<0.
                ||receiverAxis(b.rg)!=receiverAxis(packet.rg))return false;
        vec2 ndc=(vec2(p)+.5)*pixel-1.;
        error=max(error,abs(dot(a.xyz,vec3(ndc,1.))-z));
        minDepth=min(minDepth,z);
    }
    for(int i=0;i<4;++i){
        vec4 b=i==0?a:opticalReceiverPlane(ReceiverDistanceSampler,base+ivec2(i&1,i>>1));
        if(!(b.w>0.&&b.w<=1.))return false;
        vec3 n=(vec4(b.xy,-1.,b.z)*ClipFromWorldVector).xyz;
        float m=length(n);
        if(!(m>0.&&abs(dot(n,normal))>=.99975*m))return false;
        vec3 delta=b.xyz-a.xyz;
        float bound=error+abs(dot(delta,vec3(mid,1.)))+dot(abs(delta.xy),halfSpan);
        float tolerance=max(1.e-8,minDepth*2.e-4+dot(abs(b.xy),pixel)/128.);
        // Leave slack for the floating-point arithmetic in planeSupport.
        if(!(bound<=.35*tolerance))return false;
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
    if(certifySheet(p,fragColor) && fragColor.w>0.) fragColor.w=-fragColor.w;
#endif
}
