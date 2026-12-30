package top.ceroxe.luminaengine.renderer;

import java.time.Duration;
import top.ceroxe.luminaengine.diagnostics.StageTiming;
import top.ceroxe.luminaengine.diagnostics.WorldFaultTrace;
import java.util.*;
import top.ceroxe.luminaengine.*;
import top.ceroxe.luminaengine.bridge.*;
import top.ceroxe.luminaengine.lighting.*;
import top.ceroxe.rt.renderer.api.*;
import top.ceroxe.rt.renderer.rtxpt.RtxptRenderers;
import top.ceroxe.rt.renderer.rtxpt.RtxptWorldAccess;
import top.ceroxe.rt.renderer.rtxpt.RtxptWorldFrameLease;

/** The only frame submitted for display is the immutable native world snapshot. */
public final class TerrainRenderer implements TerrainBridge.Sink {
    // Startup remains nonblocking while native pipelines are created. After startup,
    // retain the exact world/RT pair instead of alternating with unlit world frames.
    private static final long MAX_PRESENTATION_WAIT_NANOS=Duration.ofSeconds(2).toNanos();
    private final java.nio.file.Path runtimeCacheRoot;
    public TerrainRenderer() {
        this(RuntimeCache.root(System.getProperties(), net.minecraft.client.Minecraft.getInstance().gameDirectory.toPath()));
    }
    TerrainRenderer(java.nio.file.Path runtimeCacheRoot) { this.runtimeCacheRoot = Objects.requireNonNull(runtimeCacheRoot); }
    private static volatile long deliveredFrames,tracedFrames;
    private static volatile int shadowWidth,shadowHeight;
    public static long deliveredFrames(){return deliveredFrames;}
    public static long tracedFrames(){return tracedFrames;}
    // Retain the benchmark counter contract. Every delivery consumes a fresh packet.
    public static long reusedFrames(){return 0;}
    public static int shadowWidth(){return shadowWidth;}
    public static int shadowHeight(){return shadowHeight;}
    private final AtlasReader atlas=new AtlasReader();
    @Override public void atlasesReady() {
        atlas.prepareAtlases(net.minecraft.client.Minecraft.getInstance());
    }
    private final FeatureScene features=new FeatureScene();
    private WorldFrameHandoff worldHandoff;
    private WorldPending worldPending;
    private record WorldPending(TerrainFrame terrain,CameraFrame camera,long generation,long atlasContent,long settingsRevision,long started,String rejected,
            java.util.concurrent.CompletableFuture<NativeLightingDriver.WorldPacket> future) {
        boolean submitted(){return rejected==null;}
    }
    private java.util.concurrent.CompletionStage<Void> nativeRetirement = java.util.concurrent.CompletableFuture.completedStage(null);
    private boolean worldResourcesUsed;
    private final RetainedTerrainScene scene=new RetainedTerrainScene();
    private final OpticalTerrainScene optics=new OpticalTerrainScene();
    private final NativeLightSources sources=new NativeLightSources();
    private NativeLightingDriver driver;
    private boolean firstWorldPresented;
    // Native warmup and even a produced lease are not a successful handoff.
    // Keep publishing startup milestones while the first real world is pending.
    void reportWait(String reason){
        if(!firstWorldPresented&&driver!=null)driver.reportStartup(reason);
        else RenderStatus.waiting(reason);
    }
    private static final Duration FRAME_TIMEOUT = Duration.ofMillis(
            Math.clamp(Long.getLong("luminaengine.timeoutMs", 2_000L), 50L, 30_000L));
    private long revision,sequence,atlasRevision=-1,lightRevision=-1,attributeGeneration;
    private List<ResourceData> lightData=List.of();
    private NativeLightingHostResponse response;
    private FrameClock previousClock;
    private boolean lightsDisabled;
    public static RendererConfig configuration() {
        return RtxptRenderers.nativeLightingConfiguration().copyBuilder()
                .resources(RendererResourceOptions.medium().withAssetBytes(1024L<<20,256L<<20,1280L<<20)).build();
    }

    @Override public void warmup(int framebufferWidth,int framebufferHeight){
        if (RenderControl.disabled() || framebufferWidth <= 0 || framebufferHeight <= 0 || driver != null) return;
        driver=new NativeLightingDriver(runtimeCacheRoot);
        int width=ShadowSampling.extent(framebufferWidth),height=ShadowSampling.extent(framebufferHeight);
        var environment=EnvironmentState.neutral();
        var plan=worldPlan(width,height,environment,null,0);
        sequence=Math.max(sequence,1);
        attributeGeneration=Math.max(attributeGeneration,1);
        driver.warmup(plan,framebufferWidth,framebufferHeight,nativeRetirement);
    }

    @Override public boolean reportWarmup() {
        if(!top.ceroxe.luminaengine.shaders.AsyncGlPrograms.ready()) { RenderStatus.waiting("后台准备显示管线");return true; }
        if (driver == null || driver.warmupReady()) return false;
        driver.reportStartup();
        return true;
    }

    @Override public boolean startupReady() { return driver != null && driver.warmupReady() && top.ceroxe.luminaengine.shaders.AsyncGlPrograms.ready(); }

    private final RainExposure exposure=new RainExposure();
    @Override public void prepareWorld(TerrainFrame terrain,CameraFrame camera,List<TerrainFrame.Section> drawn,float[] fogColor){
        retireStaleWorld();
        if(RenderControl.disabled())return;
        if(worldPending!=null){if(!firstWorldPresented)driver.reportStartup();return;}
        var minecraft=net.minecraft.client.Minecraft.getInstance();
        // Fabulous copies opaque depth into several independent color targets
        // before translucent composition. One final main color/depth pair
        // cannot replace those passes without changing their layer order.
        if(minecraft.gameRenderer.gameRenderState().useShaderTransparency()){
            RenderStatus.waiting("独立透明目标使用原版世界绘制");return;
        }
        if(minecraft.wireframe||!WorldFrameHandoff.supported(minecraft.gameRenderer.mainRenderTarget()))return;
        if(driver==null){warmup(camera.width,camera.height);if(driver!=null)driver.reportStartup();return;}
        if(!firstWorldPresented)driver.reportStartup();
        if(!driver.warmupReady())return;
        if(driver.worldBusy())return;
        prepareFrame(terrain,camera,drawn,fogColor);
    }

    @Override public boolean presentWorld(TerrainFrame terrain,CameraFrame camera){
        if(RenderControl.disabled()){
            retireStaleWorld();RenderStatus.disabled();return false;
        }
        var value=worldPending;
        if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("present.enter","camera="+camera.sequence+" seq="+sequence+" rev="+revision
                +" pending="+(value!=null)+" matching="+(value!=null&&value.terrain()==terrain&&value.camera()==camera)
                +" submitted="+(value!=null&&value.submitted())+" done="+(value!=null&&value.future().isDone())
                +" waitLimitNs="+Math.min(FRAME_TIMEOUT.toNanos(),MAX_PRESENTATION_WAIT_NANOS));
        if(value==null||value.terrain()!=terrain||value.camera()!=camera){retireStaleWorld();return false;}
        if(!value.submitted()){
            reportWait(value.rejected());retireStaleWorld();return false;
        }
        if(!value.future().isDone()&&!NativeLightingDriver.awaitWithin(value.future(),Math.min(FRAME_TIMEOUT.toNanos(),MAX_PRESENTATION_WAIT_NANOS))){
            if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("present.timeout","camera="+camera.sequence+" seq="+sequence+" rev="+revision
                    +" elapsedNs="+(System.nanoTime()-value.started()));
            reportWait("本帧原生世界未就绪，使用原版绘制");return false;
        }
        worldPending=null;
        var completed=value.future().join();
        acceptNativePacket(completed.request());
        var output=completed.lease().orElse(null);
        if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("present.lease","camera="+camera.sequence+" seq="+sequence+" rev="+revision
                +" available="+(output!=null)+" nativeSeq="+(output==null?-1:output.frame().sequence())
                +" outputGeneration="+(output==null?-1:output.frame().resourceGeneration())+" expectedGeneration="+value.generation()
                +" atlasGeneration="+atlas.generation()+" settings="+value.settingsRevision()+" currentSettings="+RenderSettings.revision());
        if(output==null){reportWait("本帧原生色深不可用，使用原版绘制");return false;}
        boolean passToDisplay=false;
        try{
            if(value.generation()!=atlas.generation()||output.frame().resourceGeneration()!=value.generation()
                    ||!atlas.stillPublished(value.atlasContent())){reportWait("本帧图集已更新，等待同步");return false;}
            if(value.settingsRevision()!=RenderSettings.revision()){reportWait("本帧渲染设置已更新");return false;}
            if(!features.currentWorldCapture(FeatureGeometry.snapshot())){reportWait("本帧动态几何已更新");return false;}
            if(worldHandoff==null)worldHandoff=new WorldFrameHandoff();
            passToDisplay=true;
        }finally{if(!passToDisplay)output.close();}
        long nativeSequence=output.frame().sequence();
        if(!worldHandoff.present(output,net.minecraft.client.Minecraft.getInstance().gameRenderer.mainRenderTarget())){
            if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("present.handoffFailed","camera="+camera.sequence+" seq="+nativeSequence+" rev="+revision);
            return false;
        }
        StageTiming.sequence(nativeSequence);
        firstWorldPresented=true;
        deliveredFrames++;tracedFrames++;
        RenderStatus.active(scene.size(),(System.nanoTime()-value.started())/1e6);
        if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("present.success","camera="+camera.sequence+" seq="+nativeSequence+" rev="+revision
                +" sections="+scene.size()+" delivered="+deliveredFrames+" elapsedNs="+(System.nanoTime()-value.started()));
        return true;
    }

    private void retireStaleWorld(){
        var value=worldPending;
        if(value==null||!value.future().isDone())return;
        worldPending=null;
        var completed=value.future().join();
        completed.lease().ifPresent(RtxptWorldFrameLease::close);
        acceptNativePacket(completed.request());
    }

    private void prepareFrame(TerrainFrame terrain,CameraFrame camera,List<TerrainFrame.Section> worldDraws,float[] worldFog){
        worldResourcesUsed = true;
        try(var step=StageTiming.steps("prepare.atlasEnsure",camera.sequence,0)){
        atlas.ensureAtlases(net.minecraft.client.Minecraft.getInstance());
        step.next("prepare.gridPolicy");
        int divisor=RenderSettings.SHADOW_SCALE.value();
        boolean aligned=ShadowSampling.pixelAlignedTransmission(terrain.optics(),RenderSettings.OPTICAL_DIFFUSE.enabled()
                &&!RenderSettings.COMPACT_LIGHTING.startedEnabled());
        int width=ShadowSampling.extent(camera.width,divisor,aligned);
        int height=ShadowSampling.extent(camera.height,divisor,aligned);
        step.next("prepare.casters");
        var featureFrame=FeatureGeometry.snapshot();
        if(!features.poll(featureFrame,camera,atlas,terrain))
            top.ceroxe.luminaengine.diagnostics.ComponentTiming.count("entity.incompleteCapture",1);
        step.next("prepare.atlasPoll");
        if(!atlas.poll(terrain,features.atlasParts())){reportWait("等待镂空纹理");return;}
        if(MinecraftLighting.hostResponse()==null){reportWait("等待原生光照表");return;}
        long started=System.nanoTime();
        step.next("prepare.transaction");
        shadowWidth=width;shadowHeight=height;
        var transaction=SceneTransaction.builder(revision+1);
        boolean reset=atlasRevision!=atlas.generation();
        if(reset){transaction.resetScene();scene.reset();features.resetAssets();response=null;
            transaction.upsert(MaterialAsset.builder(1).doubleSided(false).roughness(SurfaceRoughness.UNSPECIFIED).build());
            transaction.upsert(MaterialAsset.builder(TerrainSurfaceFlags.EMISSIVE_MATERIAL).baseColorRgba8(0xff000000)
                .emissive(new Rgb(1,1,1)).doubleSided(false).build());}
        step.next("prepare.atlasPublish");
        boolean changed=reset|atlas.publish(transaction);
        step.next("prepare.terrainSync");
        var wind=TerrainWind.currentFrame();
        changed|=scene.synchronize(terrain,atlas,transaction,wind);
        step.next("prepare.featureSync");
        changed|=features.synchronize(transaction);
        step.next("prepare.opticalSync");
        changed|=optics.synchronize(terrain.optics(),transaction,reset);
        if(changed){step.next("prepare.buildMutation");var mutation=transaction.build();
            step.next("prepare.enqueueMutation");driver.apply(mutation);revision=mutation.revision();}
        step.next("prepare.atlasAccept");
        atlas.accepted();atlasRevision=atlas.generation();
        long[] nativeDraws=null;
        // A missing native instance means the main pass must retain every
        // original terrain draw, not just fill a hole in a native result.
        var terrainIds=scene.worldDrawIds(worldDraws);
        var featureIds=features.worldDrawIds(featureFrame);
        if(terrainIds!=null&&featureIds!=null){
            nativeDraws=Arrays.copyOf(terrainIds,terrainIds.length+featureIds.length);
            System.arraycopy(featureIds,0,nativeDraws,terrainIds.length,featureIds.length);
        }
        step.next("prepare.blockLights");
        var blocks=blockLights();var range=features.lightRange(scene.lightRange());
        step.next("prepare.dynamicLights");
        var dynamic=ClientDynamicLights.capture(range).finish(range);
        step.next("prepare.environment");
        var environment=TerrainBridge.environment();
        var moon=TerrainBridge.moonlight();
        var fog=TerrainBridge.fog();
        boolean cameraWater=TerrainBridge.requiresCameraWaterMedium();
        float rain=TerrainBridge.rainAmount();
        step.next("prepare.cameraMedia");
        var cameraMedia=optics.containingInstances(camera.x(),camera.y(),camera.z(),LiquidMedia.tracesLiquid());
        if (OpticalDiagnostics.ENABLED) OpticalDiagnostics.opticalScene(terrain.optics(), camera);
        step.next("prepare.lightingPlan");
        var requested=worldPlan(width,height,environment,moon,rain);
        step.next("prepare.triangleEmitters");
        var triangleEmitters=lightsDisabled?List.<OpticalTriangleEmitter>of():scene.opticalTriangleEmitters(atlas);
        step.units(triangleEmitters.size());
        step.next("prepare.projection");
        OpticalDiagnostics.waterPhotonPath(terrain.optics(),camera,cameraMedia,triangleEmitters);
        // The light grid is independent; exact pixel refinement uses the real raster viewport.
        var projection=ExactProjectionState.builder(camera.width,camera.height)
            .matrixLayout(ExactProjectionState.MatrixLayout.ROW_MAJOR)
            .coordinateSystem(ExactProjectionState.CoordinateSystem.RIGHT_HANDED_NEGATIVE_Z_FORWARD)
            .depthConvention(ExactProjectionState.DepthConvention.ZERO_TO_ONE)
            .cameraToWorld(camera.cameraToWorld()).clipFromView(camera.projection()).build();
        var clock=FrameClock.system();if(previousClock!=null)clock=clock.fromPrevious(previousClock);
        step.next("prepare.request");
        var request=RenderFrameRequest.builder(++sequence,width,height,CameraState.exactProjection(projection))
            .minimumSceneRevision(revision).environment(environment).fog(fog)
            .cameraMediumInstanceIds(cameraMedia)
            .opticalTriangleEmitters(triangleEmitters)
            .primitiveBatch(features.primitives()).clock(clock).build();
        step.next("prepare.attributes");
        var currentResponse=MinecraftLighting.hostResponse();
        var publication=attributes(currentResponse);
        step.next("prepare.blockSources");
        var blockSources=sources.blocks(blocks);
        step.next("prepare.dynamicSources");
        var dynamicSources=sources.dynamic(dynamic);
        RtxptWorldAccess.View view=null;
        if(nativeDraws!=null&&(!cameraWater||!cameraMedia.isEmpty())){
            var origin=new float[]{(float)camera.x(),(float)camera.y(),(float)camera.z()};
            var level=net.minecraft.client.Minecraft.getInstance().level;
            boolean fill=level!=null&&RenderSettings.LOCAL_DIFFUSE_FILL.enabled()&&WorldAtmosphere.airView();
            var field=fill?SectionIrradiance.prepare(level,camera):null;
            var nearby=fill&&(BOUNCE_SAMPLES<=0||RenderSettings.COMPACT_LIGHTING.startedEnabled())?NearDiffuse.snapshot(level,camera):null;
            view=new RtxptWorldAccess.View(camera.width,camera.height,atlasRevision,camera.reversedClipFromRelative(origin),origin,worldFog,nativeDraws,field,
                    level==null?null:exposure.surfaceFrame(level,LiquidMedia.tracesLiquid()&&!cameraMedia.isEmpty()),nearby);
        }
        if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("submit.world","camera="+camera.sequence+" seq="+sequence+" rev="+revision
                +" view="+(view!=null)+" grid="+width+"x"+height+" output="+camera.width+"x"+camera.height
                +" sections="+scene.size()+" terrain="+(terrainIds==null?-1:terrainIds.length)+" features="+(featureIds==null?-1:featureIds.length)
                +" atlas="+atlasRevision+" reset="+reset+" changed="+changed+" rain="+rain+" water="+cameraWater
                +" fogStart="+fog.sphericalStart()+" fogEnd="+fog.sphericalEnd());
        var future=driver.prepareWorld(request,requested,publication,blockSources,dynamicSources,range,view);
        String rejected=view!=null?null:!OpticalFallbackDraw.worldSupported()?"透明模型网格不完整":
                terrainIds==null?"可见地形与驻留场景尚未同步":featureIds==null?"动态模型尚未就绪":"水下相机尚未匹配介质";
        worldPending=new WorldPending(terrain,camera,atlasRevision,atlas.contentRevision(),RenderSettings.revision(),started,rejected,future);
        if(view!=null)previousClock=clock;
        }
    }

    private NativeLightingPublication attributes(NativeLightingHostResponse currentResponse){
        boolean responseChanged=currentResponse!=response;
        var updates=new ArrayList<NativeLightingPublication.Instance>(scene.attributes());updates.addAll(optics.attributes());
        if(updates.isEmpty()&&!responseChanged)return null;
        response=currentResponse;
        return new NativeLightingPublication(++attributeGeneration,updates,List.of(),null,null,responseChanged?currentResponse:null);
    }
    private ResourceData blockLights(){
        var index=ClientBlockLights.index();
        boolean disabled=!RenderSettings.LOCAL_LIGHTS.enabled();
        if(lightRevision!=index.revision()||lightData.isEmpty()||lightsDisabled!=disabled){
            try(var phase=RenderPhaseEvent.start("block-lights")){
                var packed=(disabled?new BlockLightIndex():index).pack();
                lightData=List.of(new ResourceData(java.nio.ByteBuffer.wrap(packed.bytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)));
                lightRevision=index.revision();lightsDisabled=disabled;
                if(phase!=null){
                    phase.payloadBytes=packed.bytes().length;phase.selectedLights=packed.sources();phase.indexedLights=index.sourceCount();
                }
            }
        }
        return lightData.getFirst();
    }
    // Do not switch on an extra light transport budget for existing players.
    // The optional finite bounce uses the same irradiance plane as transmission.
    private static final int BOUNCE_SAMPLES=Integer.getInteger("luminaengine.nativeBounceSamples",0);
    private static NativeLightingPlan worldPlan(int width,int height,EnvironmentState environment,NativeLightingPlan.Directional moon,float rain){
        boolean compact=RenderSettings.COMPACT_LIGHTING.startedEnabled();
        var plan=worldPlan(width,height,environment,moon,rain,compact?0:BOUNCE_SAMPLES,!compact&&RenderSettings.OPTICAL_DIFFUSE.enabled(),
                RenderSettings.DIELECTRIC_RADIANCE.enabled(),RenderSettings.DIRECTIONAL_SPECULAR.enabled());
        if(!RenderSettings.SHADOW_RECONSTRUCTION.enabled()||!RenderSettings.SUN_PENUMBRA.enabled())plan=plan.withSunAngularRadius(0);
        return compact?plan.withEncoding(NativeLightingPlan.Encoding.COMPACT_RESPONSE_UNORM8):plan;
    }
    static NativeLightingPlan worldPlan(int width,int height,EnvironmentState environment,NativeLightingPlan.Directional moon,
            float rain,int bounceSamples,boolean opticalDiffuse,boolean dielectric,boolean specular){
        var sun=new NativeLightingPlan.Directional(-environment.sunDirectionX(),-environment.sunDirectionY(),-environment.sunDirectionZ(),
                environment.sunIntensity(),1,1,1);
        var style=new NativeLightingStyle(NativeLightingStyle.AdditionMode.HOST_VERTEX_RESPONSE_PARTIAL_SKY_V1,
                0,0,MinecraftLighting.DAYLIGHT_DIMMING,MinecraftLighting.MOONLIGHT_DIMMING,.8f,.9f,1,0,255,1);
        int samples=Math.clamp(bounceSamples,0,8);
        var signals=EnumSet.of(NativeLightingPlan.Signal.DIRECT_GAIN,NativeLightingPlan.Signal.NORMAL_DISTANCE);
        if(opticalDiffuse||samples>0)signals.add(NativeLightingPlan.Signal.INDIRECT_DIFFUSE);
        if(dielectric)signals.add(NativeLightingPlan.Signal.DIELECTRIC_RADIANCE);
        if(specular)signals.add(NativeLightingPlan.Signal.DIRECTIONAL_SPECULAR);
        var plan=new NativeLightingPlan(width,height,signals,samples,6,samples==0?0:.35f,style,sun,moon)
                .withEncoding(NativeLightingPlan.Encoding.HDR_FLOAT16)
                .withSurfaceWetness(rain).withWetFilmRoughnessResponse(.55f,.72f,1.15f)
                .withSunAngularRadius(MinecraftLighting.sunAngularRadius(rain));
        return signals.contains(NativeLightingPlan.Signal.INDIRECT_DIFFUSE)
                ?plan.withDiffuseOutput(NativeLightingPlan.DiffuseOutput.MATERIAL_INDEPENDENT):plan;
    }
    private void acceptNativePacket(RenderFrameRequest request){
        revision=request.minimumSceneRevision();features.submitted(request.primitiveBatch());
    }
    @Override public void resetWorld(){if(worldResourcesUsed)close();}
    @Override public void close(){
        SectionIrradiance.close();
        exposure.close();
        Throwable failure=null;
        var world=worldPending;worldPending=null;
        if(world!=null&&!world.future().cancel(false)&&!world.future().isCompletedExceptionally())
            failure=cleanup(failure,()->world.future().join().lease().ifPresent(RtxptWorldFrameLease::close));
        // Imported textures and pending GL completions borrow native handles.
        // A failed drain must leave the native owner available for a retry.
        if(worldHandoff!=null){worldHandoff.close();worldHandoff=null;}
        if(driver!=null){
            var retiring=driver;
            nativeRetirement=retiring.closeAsync().exceptionallyCompose(closeFailure->{
                LuminaEngineClient.LOG.warn("Native lighting retirement failed; retrying on its owner",closeFailure);
                return retiring.closeAsync();
            }).whenComplete((ignored,error)->{
                if(error!=null)LuminaEngineClient.LOG.error("Cannot reopen native lighting after failed retirement",error);
            });
            driver=null;
        }
        failure=cleanup(failure,atlas::close);failure=cleanup(failure,features::close);
        scene.reset();optics.reset();sources.reset();
        revision=sequence=attributeGeneration=0;atlasRevision=lightRevision=-1;lightData=List.of();response=null;previousClock=null;
        firstWorldPresented=false;worldResourcesUsed=false;shadowWidth=shadowHeight=0;
        lightsDisabled=false;
        if(failure instanceof RuntimeException e)throw e;
        if(failure instanceof Error e)throw e;
    }
    private static Throwable cleanup(Throwable failure,Runnable release){
        try{release.run();}catch(RuntimeException|Error e){if(failure==null)return e;failure.addSuppressed(e);}
        return failure;
    }
}
