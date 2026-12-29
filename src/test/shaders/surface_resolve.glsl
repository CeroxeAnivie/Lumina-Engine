// Gain modulates the current host raster. Irradiance and reflection are
// additive and have independent validity; none can grant another support.
struct LightingEvidence {
    vec3 direct;
    vec3 indirect;
    vec3 reflection;
    vec3 mass;
};
bool validLight(vec3 light){
    return all(greaterThanEqual(light,vec3(0.)))&&!any(isinf(light));
}
#if OPTICAL_DIFFUSE
bool usableDirect(vec4 direct){
    return finite4(direct)&&directEvidenceUsable(direct.a,EvidenceFlags.z!=0);
}
#ifdef RECEIVER_IDENTITY
// Even coplanar geometry can carry conflicting light. Only bridge a split
// when all supported rays corroborate the correction in every channel.
// Evaluate this veto only at an actual inter-instance/geometry conflict.
bool compatibleGain(ivec2 base,vec4 matches){
    vec3 low=vec3(1.),high=vec3(1.);
    for(int i=0;i<4;i++){
        if(!(matches[i]>0.))continue;
        vec4 direct=texelFetch(InSampler,base+ivec2(i&1,i>>1),0);
        if(!usableDirect(direct))return false;
        vec3 gain=decodeGain(direct.rgb);
        if(!validLight(gain))return false;
        low=min(low,gain);high=max(high,gain);
    }
    return !any(lessThan((low-1.)*(high-1.),vec3(0.)));
}
// Only uncertain footprints need an identity vote. Reject unsupported
// planes first: a layer behind a hit has no use for its native IDs.
vec4 surfaceMatches(SurfaceDescriptor s,ivec2 grid,ivec2 screen,ivec2 base,vec2 fraction,bool exact){
    bool strict=s.coverage<1.||!staticReceiver(s.packet.rg);
    bool continuous=!strict && s.packet.y>0. && s.packet.a>=0.;
    uvec3 identities[4];vec4 matches=vec4(0.),mass=vec4(0.);
    uvec3 commonIdentity=uvec3(0xffffffffu);
    bool identityConflict=false;
    for(int i=0;i<(exact?1:4);i++){
        ivec2 tap=base+ivec2(i&1,i>>1);
        float match=sameSurface(s,tap,grid,screen,exact);
        if(!(match>0.))continue;
        uvec4 id=texelFetch(ReceiverIdentitySampler,tap,0);
        if(id.w!=1u||any(equal(id.xyz,uvec3(0xffffffffu))))continue;
        matches[i]=match;
        identities[i]=uvec3(id.xy,strict?id.z:0u);
        continuous=continuous && match==1.;
        if(commonIdentity.x==0xffffffffu)commonIdentity=identities[i];
        else identityConflict=identityConflict||any(notEqual(commonIdentity,identities[i]));
    }
    if(!identityConflict || (continuous && compatibleGain(base,matches)))return matches;
    WORK(30)
    // Compare whole sheets. One equal-weight neighbour cannot cancel three
    // corroborating samples on the same face.
    for(int i=0;i<4;i++){
        if(!(matches[i]>0.))continue;
        vec2 axis=mix(1.-fraction,fraction,vec2(i&1,i>>1));
        int group=i;
        for(int j=0;j<i;j++){
            if(matches[j]>0. && all(equal(identities[j],identities[i]))){group=j;break;}
        }
        mass[group]+=matches[i]*axis.x*axis.y;
    }
    int reference=-1;float best=0.,conflict=0.;
    for(int i=0;i<4;i++){
        if(mass[i]>best){reference=i;conflict=best;best=mass[i];}
        else conflict=max(conflict,mass[i]);
    }
    if(reference<0)return vec4(0.);
    if(conflict==0.)return matches;
    for(int i=0;i<4;i++){
        if(matches[i]>0. && any(notEqual(identities[i],identities[reference])))matches[i]=0.;
    }
    return matches*smoothstep(0.,best,best-conflict);
}
#endif
#endif
LightingEvidence resolveSurface(SurfaceDescriptor s,ivec2 grid,ivec2 screen){
    LightingEvidence result=LightingEvidence(vec3(1.),vec3(0.),vec3(0.),vec3(0.));
    bool exact=all(equal(grid,screen))&&all(equal(s.rest,s.visible));
    ivec2 displayPixel=ivec2(gl_FragCoord.xy);
    ivec2 point=ivec2(displayPixel.x,screen.y-1-displayPixel.y);
    vec2 position=exact?vec2(point):gridPosition(s.rest.xy,grid);
    ivec2 base=ivec2(floor(position));vec2 fraction=fract(position);
#if defined(CUTOUT_LAYERS) && (RESOLVE_TRIAL & 2)
    if(any(notEqual(lastQuad,base))){lastQuad=base;residentPlanes=0;}
    else {WORK(37)}
#endif
#if RECEIVER_TRACE == 5
    probeGrid=vec4(position,vec2(grid));
    probeScreen=vec4(gl_FragCoord.xy,s.visible.z,s.rest.z);
    probeWeighted=vec4(1.,1.,1.,0.);
#endif
    if(!validPoint(s.rest)||!(s.coverage>0.))return result;
#if OPTICAL_DIFFUSE
#ifdef INLINE_RECEIVER_PLANE
    if(any(notEqual(textureSize(ReceiverDistanceSampler,0),grid)))return result;
#else
    if(any(notEqual(textureSize(ReceiverPlaneSampler,0),grid)))return result;
#endif
    if(!finite4(s.packet)||s.packet.y==0.)return result;
    if(EvidenceFlags.y==0 && !exact && !staticReceiver(s.packet.rg))return result;
    bool sharedSheet=false;
    int fast=0;
#ifdef CONTINUOUS_SHEET
    // The identity producer also proved one owner, ordinary gain, full
    // additive support and no special contour records at all four taps.
    if(!exact&&inside(base,grid)&&inside(base+1,grid)&&s.coverage==1.
            &&staticReceiver(s.packet.rg)&&s.packet.y>0.&&s.packet.a>=0.){
        float proof=texelFetch(ReceiverPlaneSampler,base,0).w;
        sharedSheet=proof<0.;
#if (RESOLVE_TRIAL & 1)
        if(sharedSheet)fast=evidenceMask(proof);
#else
        if(sharedSheet)fast=7;
#endif
    }
#endif
#ifdef RECEIVER_IDENTITY
    if(any(notEqual(textureSize(ReceiverIdentitySampler,0),grid)))return result;
#if defined(CONTINUOUS_SHEET) && FLOAT_GAIN
    if(sharedSheet){
        WORK(18) WORK(40+fast)
        vec2 uv=(position+.5)/vec2(grid);
        if((fast&1)!=0){result.direct=textureLod(InSampler,uv,0.).rgb;result.mass.x=1.;}
        if((fast&2)!=0&&EvidenceFlags.x!=0&&all(equal(textureSize(IndirectSampler,0),grid))){
            result.indirect=textureLod(IndirectSampler,uv,0.).rgb;result.mass.y=1.;
        }
#if DIRECTIONAL_SPECULAR
        if((fast&4)!=0&&all(equal(textureSize(SpecularSampler,0),grid))){
            result.reflection=textureLod(SpecularSampler,uv,0.).rgb;result.mass.z=1.;
        }
#endif
        if(fast==7){
            if(EvidenceFlags.z==0)result.direct=displayDirectGain(result.direct,grid,screen,s.visible.xy,s.visible.z);
            return result;
        }
    }
#endif
    if(!sharedSheet){WORK(19)}
    vec4 matches=sharedSheet?vec4(1.):surfaceMatches(s,grid,screen,base,fraction,exact);
#endif
#else
    // Without hit geometry only the primary ray at its own pixel is usable.
    if(!exact)return result;
#ifdef CUTOUT_LAYERS
    return result;
#endif
#endif
#if OPTICAL_DIFFUSE && SUN_PENUMBRA
    DirectFootprint f;f.base=base;f.support=vec4(0.);
    ivec2 anchor=ivec2(floor(position+.5));
    bool contours=!exact && all(equal(textureSize(PenumbraSampler,0),grid));
#if (RESOLVE_TRIAL & 1) && defined(CONTINUOUS_SHEET)
    contours=contours&&(fast&1)==0;
#endif
#ifdef CUTOUT_LAYERS
    // No opaque contour fitting on fractional sheets. Only the anchor
    // packet can identify a separate receiver with its own visibility mask.
    vec4 layerAnchor=contours&&inside(anchor,grid)?texelFetch(PenumbraSampler,anchor,0):vec4(0.);
    if(!finite4(layerAnchor))layerAnchor=vec4(0.);
#endif
#endif
    int taps=exact?1:4;
#if defined(CUTOUT_LAYERS) && defined(RECEIVER_IDENTITY)
    // Nothing on this layer can use a neighbour's RGB, GI or reflection.
    // The two independent display-site records are still eligible: the
    // secondary plane carries its own mask, the atlas its own hit distance.
    if(!any(greaterThan(matches,vec4(0.)))){taps=0;WORK(34)}
#endif
#if OPTICAL_DIFFUSE
    bool hasIndirect=EvidenceFlags.x!=0 && all(equal(textureSize(IndirectSampler,0),grid));
#endif
#if DIRECTIONAL_SPECULAR
    bool hasReflection=all(equal(textureSize(SpecularSampler,0),grid));
#endif
#if (RESOLVE_TRIAL & 1) && defined(CONTINUOUS_SHEET)
    hasIndirect=hasIndirect&&(fast&2)==0;
#if DIRECTIONAL_SPECULAR
    hasReflection=hasReflection&&(fast&4)==0;
#endif
#endif
    vec3 sum=vec3(0.);
    for(int i=0;i<taps;i++){
        ivec2 offset=ivec2(i&1,i>>1),tap=base+offset;
#if OPTICAL_DIFFUSE && SUN_PENUMBRA
        f.gain[i]=vec3(1.);
#ifndef CUTOUT_LAYERS
        f.contour[i]=vec4(0.);
#endif
#endif
        if(!inside(tap,grid))continue;
        vec2 axis=mix(1.-fraction,fraction,vec2(offset));
        float spatial=axis.x*axis.y;
#ifdef RECEIVER_IDENTITY
        float match=matches[i];
#elif OPTICAL_DIFFUSE
        float match=sharedSheet?1.:sameSurface(s,tap,grid,screen,exact);
#else
        float match=1.;
#endif
        float weight=spatial*match;
#if RECEIVER_TRACE
        traceTaps[i]=weight;
#if RECEIVER_TRACE == 5
        probeBilinear[i]=spatial;probeMatch[i]=match;
#endif
#endif
#if OPTICAL_DIFFUSE && SUN_PENUMBRA && !defined(CUTOUT_LAYERS)
        if(contours){
            vec4 packet=texelFetch(PenumbraSampler,tap,0);
            if(finite4(packet))f.contour[i]=packet;
        }
#endif
        if(!(match>0.))continue;
        WORK(27)
#if OPTICAL_DIFFUSE
        if(hasIndirect){
            WORK(28)
            vec4 irradiance=texelFetch(IndirectSampler,tap,0);
            if(validLight(irradiance.rgb)&&irradiance.a>0.&&irradiance.a<=1.){
                result.indirect+=weight*irradiance.a*irradiance.rgb;result.mass.y+=weight;
            }
        }
#endif
#if DIRECTIONAL_SPECULAR
        if(hasReflection){
            WORK(29)
            vec4 spec=texelFetch(SpecularSampler,tap,0);
            if(validLight(spec.rgb)&&spec.a>=0.&&spec.a<=1.){
                result.reflection+=weight*spec.a*spec.rgb;result.mass.z+=weight;
            }
        }
#endif
#if (RESOLVE_TRIAL & 1) && defined(CONTINUOUS_SHEET)
        if((fast&1)!=0)continue;
#endif
        WORK(26)
        vec4 direct=texelFetch(InSampler,tap,0);
#if OPTICAL_DIFFUSE
        if(!usableDirect(direct))continue;
#else
        if(!finite4(direct))continue;
#endif
        vec3 gain=decodeGain(direct.rgb);
        if(!validLight(gain))continue;
#if RECEIVER_TRACE == 5
        probeR[i]=gain.r;probeG[i]=gain.g;probeB[i]=gain.b;
#endif
#if OPTICAL_DIFFUSE && SUN_PENUMBRA
        if(contours){
#ifdef CUTOUT_LAYERS
            vec4 e=all(equal(tap,anchor))?layerAnchor:texelFetch(PenumbraSampler,tap,0);
            if(!finite4(e))e=vec4(0.);
#else
            vec4 e=f.contour[i];
#endif
            if(e.r==0.&&e.g<=-5.&&e.g>=-7.&&!onEmitterFace(e,tap,grid,s.rest.xy,s.rest.z))continue;
            if(e.r>=2.&&any(notEqual(tap,anchor)))continue;
            f.support[i]=match;f.gain[i]=gain;
        }
#endif
        sum+=weight*gain;result.mass.x+=weight;
    }
    // Exact hits have no missing neighbours. Do not normalize away a partial
    // plane match, and do not pay for a coarse contour or atlas lookup.
    if(exact){
        result.direct=sum+vec3(1.-result.mass.x);
        PATH(20)
    }else{
#if (RESOLVE_TRIAL & 1) && defined(CONTINUOUS_SHEET)
        if((fast&1)==0)
#endif
            result.direct=supportedGain(sum,result.mass.x);
        result.indirect*=evidenceSupport(result.mass.y)/max(result.mass.y,1.e-6);
        result.reflection*=evidenceSupport(result.mass.z)/max(result.mass.z,1.e-6);
    }
#if RECEIVER_TRACE == 5
    probeWeighted=vec4(result.direct,result.mass.x);
#endif
#if RECEIVER_TRACE
    probeBase=result.direct;
    float confidence=exact?result.mass.x:evidenceSupport(result.mass.x);
    traceRing=vec4(confidence,result.mass.y,result.mass.z,1.-confidence);
    traceAnchor=vec4(vec2(base),float(exact),result.mass.x);
#endif
#if OPTICAL_DIFFUSE && SUN_PENUMBRA
    if(contours){
        int k=footprintIndex(f,anchor);
        if(k>=0){
#ifdef CUTOUT_LAYERS
            vec4 packet=layerAnchor;
#else
            vec4 packet=f.contour[k];
#endif
            bool secondary=packet.r< -2.&&packet.r> -2048.;
            if(secondary||(result.mass.x>0.&&(packet.r>=2.||packet.r<= -2048.))){
                vec3 detail=packedDisplayGain(s,f,result.direct,anchor,packet,grid,screen);
                float confidence=secondary?1.:evidenceSupport(result.mass.x);
                result.direct=mix(result.direct,detail,confidence);
            }
#ifndef CUTOUT_LAYERS
            else if(abs(packet.r)==1.5 || packet.g!=0. || abs(f.contour[0].r)==1.5
                    || abs(f.contour[1].r)==1.5 || abs(f.contour[2].r)==1.5 || abs(f.contour[3].r)==1.5)
                result.direct=contourGain(f,result.direct,anchor,position,vec2(grid)/vec2(screen),result.mass.x);
            if(abs(f.contour[0].r)==1.5 && (any(greaterThan(f.contour[0].ba,vec2(0.))) || any(lessThan(f.support,vec4(1.)))))
                result.direct=resolveSegmentShadow(s,f,result.direct,grid,screen,fraction);
            else if(result.mass.x<.4 && (packet.r== -1. || packet.r==0.))
                result.direct=sheetShadow(s,f,result.direct,grid,screen,fraction,result.mass.x);
#endif
#if RECEIVER_TRACE
            traceAnchor=vec4(vec2(anchor),float(f.support[k]>0.),f.support[k]);
#endif
        }
    }
#endif
#if OPTICAL_DIFFUSE
    if(!exact&&EvidenceFlags.z==0&&staticReceiver(s.packet.rg)&&s.packet.r!=POINT_MASK_GAP&&receiverTag(s.packet)!=0u)
        result.direct=displayDirectGain(result.direct,grid,screen,s.visible.xy,s.visible.z);
#endif
    return result;
}
vec4 shadeSurface(float z,vec3 raster,vec4 packet,vec4 material,float coverage){
    ivec2 screen=textureSize(DepthSampler,0),grid=textureSize(InSampler,0);
    vec3 visible=vec3(gl_FragCoord.xy*2./vec2(screen)-1.,z);
    SurfaceDescriptor s=SurfaceDescriptor(visible,visible,packet,material,coverage);
#if OPTICAL_DIFFUSE
    if(finite4(packet))s.rest=translateReceiver(visible,-receiverOffset(packet.rg));
#endif
    LightingEvidence lighting=resolveSurface(s,grid,screen);
#if DEBUG_SPECULAR
    return vec4(displaySpecularDiagnostic(lighting.reflection),1.);
#else
    vec3 color=lightRasterReceiver(s,raster,lighting.direct,lighting.reflection,lighting.indirect);
#if RECEIVER_TRACE
#if RECEIVER_TRACE == 5
    probeSpecular=vec4(lighting.reflection,lighting.mass.z);probeIndirect=vec4(lighting.indirect,lighting.mass.y);
    probeLight=vec4(color,1.);probeSurface=vec4(receiverSheet(packet.rg),coverage);
    probeSupport=vec4(lighting.mass,receiverSupport(packet.rg));
    probeIdentity=vec4(float(receiverTag(packet)),float(mappedReceiver(packet)),receiverLight(packet));
    probeMapping=vec4(s.rest,packet.r);
    probeValidity=vec4(float(validPoint(s.rest)),float(EvidenceFlags.x),float(packet.y<0.),tracePath);
#endif
    return traceOutput(lighting.direct,probeBase,lighting.mass.x);
#else
    return vec4(color,1.);
#endif
#endif
}
