package top.ceroxe.luminaengine.bridge;

import top.ceroxe.luminaengine.diagnostics.StageTiming;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import top.ceroxe.luminaengine.terrain.TerrainTranslucency;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Vector4fc;
import top.ceroxe.rt.renderer.api.EnvironmentState;
import top.ceroxe.rt.renderer.api.DistanceFogState;
import top.ceroxe.rt.renderer.api.NativeLightingPlan;
import top.ceroxe.luminaengine.LuminaEngineClient;
import top.ceroxe.luminaengine.RenderStatus;
import top.ceroxe.luminaengine.mixin.FogRendererAccess;

/** The render thread owns selection, camera pairing, lifecycle and delivery. */
public final class TerrainBridge {
    private static Matrix4f finalProjection;
    private static long projectionSequence, frameSequence;
    private static CameraFrame camera;
    private static TerrainFrame frame;
    private static Object world;
    private static final List<TerrainFrame.Section> selected = new ArrayList<>();
    private static final List<TerrainFrame.Section> worldDraws = new ArrayList<>();
    private static boolean worldPresented;
    private static boolean worldDrawsComplete;
    private static float[] worldFogColor;
    private static boolean opaqueReached;
    private static boolean mainPassEntered;
    private static String admissionFailure;
    private static boolean tookOver;
    private static int missedStreak;
    private static long missedAfterTakeover;
    private static boolean resourceReloading;
    /** True only after the complete native color and depth have been committed. */
    public static boolean worldPresented(){return worldPresented;}
    public static boolean nativeWorldPresented(){return worldPresented;}
    private static void clearPresentedWorld() {
        worldPresented = false;
        FrameGenerationInputs.invalidate();
    }
    public static void afterOpaqueFeatures() {
        if(worldPresented)WorldAtmosphere.prepareNativePost(finalProjection);
    }
    /** Number of unlit world frames after an initial take-over, excluding normal startup. */
    public static long missedAfterTakeover(){return missedAfterTakeover;}
    public static void beginWorld(){worldPresented=false;opaqueReached=false;mainPassEntered=false;admissionFailure=null;worldFogColor=null;}
    public static void worldFogColor(Vector4fc color){
        worldFogColor=new float[]{linearUnit(color.x()),linearUnit(color.y()),linearUnit(color.z()),color.w()};
    }
    private static float linearUnit(float s){return s<=.04045f?s/12.92f:(float)Math.pow((s+.055f)/1.055f,2.4);}
    private static boolean complete;
    private static Sink sink;
    private static Sink pendingShutdown;
    private static boolean clientStarted;
    private static EnvironmentState environment = EnvironmentState.neutral();
    private static float rainAmount;
    private static NativeLightingPlan.Directional moonlight;
    private static DistanceFogState fog = DistanceFogState.disabled();
    private static boolean underwaterExterior;

    public interface Sink extends AutoCloseable {
        default void atlasesReady() {}
        default void warmup(int framebufferWidth,int framebufferHeight) {}
        default boolean reportWarmup() { return false; }
        default boolean startupReady() { return false; }
        default void resetWorld() { close(); }
        void prepareWorld(TerrainFrame terrain,CameraFrame camera,List<TerrainFrame.Section> drawn,float[] fogColor);
        boolean presentWorld(TerrainFrame terrain,CameraFrame camera);
        default void shutdown(){close();}
        @Override void close();
    }
    private TerrainBridge() {}
    public static void install(Sink value) { close(); sink = value; }
    public static void atlasesReady() {
        if(sink!=null)sink.atlasesReady();
    }
    public static void projection(Matrix4fc value) { finalProjection = new Matrix4f(value); projectionSequence++; }
    public static void lighting(LevelRenderState state) {
        var sky = state.skyRenderState;
        boolean overworld = sky.skybox == net.minecraft.world.level.dimension.DimensionType.Skybox.OVERWORLD;
        int color = sky.skyColor;
        float angle = sky.sunAngle;
        // SkyRenderer rotates +Y by Rx(angle), then Ry(-90°), for both disks.
        float sunX = -(float)Math.sin(angle), sunY = (float)Math.cos(angle);
        float skyFactor = overworld ? MinecraftLighting.skyFactor() : 0f;
        rainAmount = overworld ? clamp(1f - sky.rainBrightness) : 0f;
        // Preserve a single Minecraft-aligned key through rain; the host sky
        // lightmap continues to supply the broad overcast fill.
        float overcastKey = .68f * rainAmount * skyFactor;
        float daylight = overworld ? Math.max(0, sunY) * Math.max(clamp(sky.rainBrightness), overcastKey) : 0f;
        environment = EnvironmentState.builder()
                .skyRadiance(linear((color >>> 16) & 255), linear((color >>> 8) & 255), linear(color & 255))
                .ambientIntensity(.25f * skyFactor).sunDirection(-sunX, -sunY, 0)
                .sunRadiance(1f, .95f, .85f).sunIntensity(daylight).build();
        float moonAngle=sky.moonAngle;
        float moonX=-(float)Math.sin(moonAngle),moonY=(float)Math.cos(moonAngle);
        float phase=(1f+(float)Math.cos(sky.moonPhase.index()*Math.PI/4))*.5f;
        float lunarWeight=overworld ? Math.max(0,moonY)*skyFactor*phase : 0f;
        moonlight=lunarWeight>0 ? new NativeLightingPlan.Directional(moonX,moonY,0,lunarWeight,.8f,.9f,1f) : null;
        top.ceroxe.luminaengine.lighting.ClientDynamicLights.moon(moonX,moonY,0,lunarWeight);
        var f = state.cameraRenderState.fogData;
        var air = f.getData(AtmosphericMedium.KEY);
        boolean fogEnabled = FogRendererAccess.luminaengine$fogEnabled();
        if (top.ceroxe.luminaengine.diagnostics.WorldFaultTrace.ENABLED) {
            top.ceroxe.luminaengine.diagnostics.WorldFaultTrace.log("fog.build", "camera=" + projectionSequence + " enabled=" + fogEnabled
                    + " rain=" + rainAmount + " rainBrightness=" + sky.rainBrightness + " air=" + air + " "
                    + top.ceroxe.luminaengine.diagnostics.WorldFaultTrace.fog(f));
        }
        try {
            fog = fogEnabled ? AtmosphericMedium.frameFog(f, air) : DistanceFogState.disabled();
        } catch (RuntimeException failure) {
            if (top.ceroxe.luminaengine.diagnostics.WorldFaultTrace.ENABLED)
                top.ceroxe.luminaengine.diagnostics.WorldFaultTrace.log("fog.rejected", "camera=" + projectionSequence
                        + " fogId=" + System.identityHashCode(f) + " error=" + failure);
            throw failure;
        }
        if (top.ceroxe.luminaengine.diagnostics.WorldFaultTrace.ENABLED)
            top.ceroxe.luminaengine.diagnostics.WorldFaultTrace.log("fog.accepted", "camera=" + projectionSequence
                    + " fogId=" + System.identityHashCode(f) + " spherical=" + fog.sphericalStart() + "," + fog.sphericalEnd()
                    + " cylindrical=" + fog.cylindricalStart() + "," + fog.cylindricalEnd() + " extinction=" + fog.exteriorExtinction());
        underwaterExterior = fogEnabled && air != null && air.underwater();
    }
    private static float clamp(float value) { return Math.clamp(value, 0f, 1f); }
    private static float linear(int value) { float s = value / 255f; return s <= .04045f ? s / 12.92f : (float)Math.pow((s + .055f) / 1.055f, 2.4); }
    public static EnvironmentState environment() { return environment; }
    public static NativeLightingPlan.Directional moonlight() { return moonlight; }
    public static float rainAmount() { return rainAmount; }
    public static DistanceFogState fog() { return fog; }
    public static boolean requiresCameraWaterMedium() { return underwaterExterior; }
    /** Render-thread snapshot for diagnostics; the frame and mesh data are immutable. */
    public static TerrainFrame snapshot() { return frame; }
    public static CameraFrame cameraFrame() { return camera; }
    public static void camera(CameraRenderState state) {
        StageTiming.camera(projectionSequence);
        try {
            var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            if (finalProjection == null) { camera = null; return; }
            camera = CameraFrame.create(projectionSequence, target.width, target.height, finalProjection,
                    state.viewRotationMatrix, state.pos.x, state.pos.y, state.pos.z);
        } catch (RuntimeException failure) { camera = null; }
    }
    public static void beginSelection() {
        selected.clear();worldDraws.clear();worldDrawsComplete=true;complete=true;frame=null;
    }
    /** Vanilla already validated the GPU slice. The resident scene only needs visibility overrides. */
    public static void admitted(SectionMesh mesh,ChunkSectionLayer layer,SectionMesh.SectionDraw draw,
            net.minecraft.core.BlockPos origin,float visibility) {
        admitted(mesh,layer,draw,origin,visibility,true);
    }
    public static void admitted(SectionMesh mesh,ChunkSectionLayer layer,SectionMesh.SectionDraw draw,
            net.minecraft.core.BlockPos origin,float visibility,boolean display) {
        boolean primary=layer==ChunkSectionLayer.SOLID||layer==ChunkSectionLayer.CUTOUT;
        if(!(mesh instanceof CompiledTerrain terrain)||!terrain.luminaengine$complete()){
            if(admissionFailure==null)admissionFailure="snapshot missing: "+layer+" at "+origin+" mesh="+mesh.getClass().getName();
            if(display)worldDrawsComplete=false;if(primary)complete=false;return;
        }
        var cpuMesh=terrain.luminaengine$mesh(layer);
        int captured=cpuMesh==null?-1:cpuMesh.displayIndexCount();
        if(captured!=draw.indexCount()&&!matchesTranslucentSplit(mesh,layer,draw,captured)){
            if(admissionFailure==null)admissionFailure="index mismatch: "+layer+" at "+origin+" captured="+captured+" draw="+draw.indexCount();
            if(display)worldDrawsComplete=false;if(primary)complete=false;return;
        }
        var section=cpuMesh.section(origin.getX(),origin.getY(),origin.getZ(),visibility);
        if(display)worldDraws.add(section);
        if(visibility!=1f)selected.add(section);
    }
    private static boolean matchesTranslucentSplit(SectionMesh mesh,ChunkSectionLayer layer,SectionMesh.SectionDraw draw,int captured){
        if(layer!=ChunkSectionLayer.TRANSLUCENT||captured<=0||!draw.hasCustomIndexBuffer()
                ||!(mesh instanceof CompiledSectionMesh compiled)||compiled.getSectionDraw(layer)!=draw)return false;
        var layout=TerrainTranslucency.of(compiled.getTransparencyState());
        return layout!=null&&layout.matchesSplitDraw(captured,draw.indexCount());
    }
    public static void endSelection() {
        try(var span=StageTiming.render("selection.residentFrame")){
            frame = OffscreenTerrain.residentFrame(++frameSequence,complete,selected);
            if(span!=null)span.units(frame.sections().size());
        }
        synchronizeWorld();
        if(!resourceReloading&&frame!=null&&frame.complete()&&camera!=null&&sink!=null&&world!=null) {
            try(var span=StageTiming.render("selection.prepareInclusive")){
                if(worldDrawsComplete&&worldFogColor!=null)sink.prepareWorld(frame,camera,List.copyOf(worldDraws),worldFogColor);
            }
            catch(RuntimeException|LinkageError failure){stopFailedSink("early-preparation",failure);}
        }
    }
    private static void synchronizeWorld(){
        var level=Minecraft.getInstance().level;
        if(level==world)return;
        boolean replacing=world!=null;
        clearPresentedWorld();world=level;tookOver=false;missedStreak=0;
        if(replacing){
            frame=null;
            if(sink!=null){sink.resetWorld();startupWarmup();}
        }
    }
    /** Called at the vanilla main pass entry, after sky, before any world geometry or depth copies. */
    public static boolean tryNativeWorld(){
        mainPassEntered=true;
        if(resourceReloading||sink==null||frame==null||!frame.complete()||camera==null||!worldDrawsComplete)return false;
        opaqueReached=true;
        try{
            worldPresented=sink.presentWorld(frame,camera);
            return worldPresented;
        }catch(RuntimeException|LinkageError problem){
            stopFailedSink("world-color-depth",problem);return false;
        }
    }
    /** Account for the final world even if the opaque pass never called the RT hook. */
    public static void endWorld() {
        if(worldPresented){
            if(missedStreak!=0) LuminaEngineClient.LOG.info("RT_WORLD_FRAME_RESUMED: cameraSequence={}, missedFrames={}",projectionSequence,missedStreak);
            tookOver=true; missedStreak=0;
        }else if(tookOver){
            if(RenderStatus.current().mode()==RenderStatus.Mode.ACTIVE)RenderStatus.waiting("本帧 RT 未接管");
            missedAfterTakeover++;
            if(missedStreak++==0) LuminaEngineClient.LOG.warn("RT_WORLD_FRAME_UNLIT: cameraSequence={}, opaqueReached={}, reason={}, mainPass={}, reload={}, sink={}, frame={}, complete={}, camera={}, draws={}, admission={}",
                    projectionSequence,opaqueReached,RenderStatus.current().detail(),mainPassEntered,resourceReloading,sink!=null,
                    frame!=null,frame!=null&&frame.complete(),camera!=null,worldDrawsComplete,admissionFailure);
        }
    }
    private static void stopFailedSink(String phase,Throwable failure) {
        pendingShutdown=sink;sink=null;
        clearPresentedWorld();
        RenderStatus.failed();
        LuminaEngineClient.LOG.error("RT_WORLD_PRESENTATION_STOPPED: phase={}, cameraSequence={}; original terrain remains available",
                phase,projectionSequence,failure);
        // Do not turn a presentation timeout into a synchronous join on the same GPU task.
        try { retryShutdown(); }
        catch(RuntimeException|LinkageError releaseFailure){LuminaEngineClient.LOG.error("Could not start RT shutdown",releaseFailure);}
    }
    private static void retryShutdown(){
        if(pendingShutdown==null)return;
        pendingShutdown.shutdown();
        pendingShutdown=null;
    }
    /** Atlas UVs change before vanilla retires the compiled terrain using the old layout. */
    public static void beginResourceReload() {
        resourceReloading = true;
        // The menu renderer owns no world geometry or atlas-derived resources.
        if (world != null) reset();
        else clearPresentedWorld();
        LuminaEngineClient.LOG.info("RT_RESOURCE_HANDOFF: atlasReplacing=true, waitingForNativeGeometry=true");
    }
    /** Called only after vanilla has replaced its compiler, cleared uploads and retired the old ViewArea. */
    public static void endResourceReload() {
        if (!resourceReloading) return;
        resourceReloading = false;
        frame = null;
        selected.clear();
        worldDraws.clear();
        startupWarmup();
        LuminaEngineClient.LOG.info("RT_RESOURCE_HANDOFF: nativeGeometryInvalidated=true, automaticResume=true");
    }
    public static void clientStarted() {
        clientStarted = true;
        startupWarmup();
    }
    public static void startupWarmup() {
        if (!clientStarted || sink == null) return;
        var window = Minecraft.getInstance().getWindow();
        sink.warmup(window.getWidth(), window.getHeight());
    }
    public static boolean startupReady() { return sink != null && sink.startupReady(); }
    public static void reset() {
        clearPresentedWorld();
        fog = DistanceFogState.disabled();
        underwaterExterior = false;
        LiquidMedia.close();
        retryShutdown();
        if (sink != null) sink.resetWorld();
        frame = null; camera = null; finalProjection = null; world = null; selected.clear();worldDraws.clear();worldFogColor=null;
        tookOver=false; missedStreak=0;
        RenderStatus.waiting("等待世界");
    }
    public static void close() {
        clearPresentedWorld();
        LiquidMedia.close();
        retryShutdown();
        if (sink != null) { sink.close(); sink = null; }
    }
    public static void shutdown() {
        clearPresentedWorld();
        clientStarted = false;
        Throwable failure=null;
        if(sink!=null){pendingShutdown=sink;sink=null;}
        for(Runnable release:new Runnable[]{DrySurfaceAtlas::close,LiquidMedia::close,TerrainBridge::retryShutdown}){
            try{release.run();}catch(RuntimeException|Error e){
                if(failure==null)failure=e;else if(failure!=e)failure.addSuppressed(e);
            }
        }
        frame=null;camera=null;finalProjection=null;world=null;selected.clear();
        if(failure instanceof RuntimeException e)throw e;
        if(failure instanceof Error e)throw e;
    }
}
