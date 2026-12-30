package top.ceroxe.luminaengine.renderer;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;
import top.ceroxe.luminaengine.RenderStatus;
import top.ceroxe.luminaengine.bridge.OpticalDiagnostics;
import top.ceroxe.luminaengine.diagnostics.StageTiming;
import top.ceroxe.luminaengine.lighting.BlockLightIndex;
import top.ceroxe.rt.renderer.api.*;
import top.ceroxe.rt.renderer.rtxpt.RtxptRenderers;
import top.ceroxe.rt.renderer.rtxpt.RtxptDiagnosticAccess;
import top.ceroxe.rt.renderer.rtxpt.RtxptDiagnostics;
import top.ceroxe.rt.renderer.rtxpt.RtxptWorldAccess;
import top.ceroxe.rt.renderer.rtxpt.RtxptWorldFrameLease;

/** One producer task per actual trace; leases cross to GL once, with GPU fences intact. */
final class NativeLightingDriver implements AutoCloseable {
    @jdk.jfr.Name("luminaengine.RtxptWarmup")
    @jdk.jfr.StackTrace(false)
    private static final class WarmupEvent extends jdk.jfr.Event {
        boolean completed;
    }
    private static final long STARTUP_SAMPLE_INTERVAL_NANOS = 250_000_000L;
    private static final String OPENING_STAGE = "创建原生 RTXPT 会话";
    private enum StartupStage {
        INITIAL("等待上一个 RTXPT 会话释放", 0, 8), OPENING(OPENING_STAGE, 8, 15),
        SHADERS("加载 RTXPT 着色器", 15, 23), DEVICE("初始化 RTXPT 图形设备", 23, 30),
        ADAPTER("选择 RTXPT 显卡", 30, 35), SESSION("初始化 RTXPT 会话", 35, 42),
        TRACER("创建 RTXPT 路径追踪器", 42, 49), INITIAL_PSO("准备 RTXPT 基础管线", 49, 66),
        CONFIGURE("配置原生光照扩展", 66, 70), PSO("预热 RTXPT 光照管线", 70, 76),
        WORLD_READY("预热完成，等待首帧场景", 76, 77), UPLOAD("上传 RTXPT 首帧场景和光照数据", 77, 84),
        SUBMIT("提交首个 RTXPT 帧", 84, 93), ACQUIRE("等待 RTXPT 首帧光照结果", 93, 97),
        PRESENT("等待首帧光照合成", 97, 100);

        final String label;
        final int floor, ceiling;

        StartupStage(String label, int floor, int ceiling) {
            this.label = label;
            this.floor = floor;
            this.ceiling = ceiling;
        }
    }
    private final Path runtimeCacheRoot;
    NativeLightingDriver(Path runtimeCacheRoot){this.runtimeCacheRoot=Objects.requireNonNull(runtimeCacheRoot);}
    record WorldPacket(RenderFrameRequest request,Optional<RtxptWorldFrameLease> lease) { }
    private final ExecutorService owner=Executors.newSingleThreadExecutor(r->{
        var thread=new Thread(r,"LuminaEngine-RTXPT-owner");thread.setDaemon(true);return thread;
    });
    private volatile boolean asyncClosing;
    private volatile boolean startupComplete;
    private volatile Future<?> opening;
    private volatile Throwable openingFailure;
    private volatile Thread startupSampler;
    private volatile StartupStage startupStage = StartupStage.INITIAL;
    private volatile RtxptRenderers.StartupProgress nativeStartupProgress;
    private volatile long nativeSessionGeneration;
    private final long startupStartedNanos = System.nanoTime();
    private final List<SceneTransaction> pending=new ArrayList<>();
    private final SparseLightingPublisher sources=new SparseLightingPublisher();
    private final NativeSlowFrameCapture slowFrames=Boolean.getBoolean("luminaengine.nativeSlowFrames")?new NativeSlowFrameCapture():null;
    private Renderer renderer;
    private RtxptDiagnosticAccess opticalDiagnosticAccess;
    private RtxptDiagnostics.NativeMonitor opticalNativeMonitor;
    private NativeLightingControl lighting;
    private SparseLightingControl sparse;
    private NativeLightingPlan plan;
    private volatile Throwable mutationFailure;
    private volatile boolean worldBusy;
    private long revision;
    private CompletableFuture<Void> asyncClose;
    private boolean closing;
    private volatile boolean closed;

    private void live(){
        if(closing)throw new IllegalStateException("Lighting driver is closing");
        if(mutationFailure!=null)throw new IllegalStateException("Rebuild lighting session after rejected scene or attribute publication",mutationFailure);
    }
    private void captureOpticalNativeEvents(long frameSequence,long sceneRevision){
        if(opticalNativeMonitor==null)return;
        try{
            var snapshot=opticalNativeMonitor.poll();
            long matching=0;
            for(var event:snapshot.events())if(event.sequence()==frameSequence){
                matching++;
                top.ceroxe.luminaengine.LuminaEngineClient.LOG.info(
                        "OPTICAL_NATIVE_EVENT sequence={} revision={} stage={} scope={} parent={} thread={} beginNs={} inclusiveNs={} selfNs={} cpuNs={} cpuSelfNs={} items={} bytes={} flags={} tasks={} subject=0x{}",
                        event.sequence(),event.sceneRevision(),event.stage(),event.scopeId(),event.parentScopeId(),event.thread(),
                        event.beginNanos(),event.inclusiveNanos(),event.selfNanos(),event.threadCpuNanos(),event.threadCpuSelfNanos(),
                        event.items(),event.bytes(),event.flags(),event.tasks(),Long.toHexString(event.subject()));
            }
            top.ceroxe.luminaengine.LuminaEngineClient.LOG.info(
                    "OPTICAL_NATIVE_EVENTS sequence={} revision={} generation={} events={} matching={} lost={} cursor={}",
                    frameSequence,sceneRevision,snapshot.generation(),snapshot.events().size(),
                    matching,snapshot.lostEvents(),snapshot.nextOrdinal());
        }catch(RuntimeException failure){
            top.ceroxe.luminaengine.LuminaEngineClient.LOG.error("OPTICAL_NATIVE_EVENTS_FAILED sequence={} revision={}",
                    frameSequence,sceneRevision,failure);
            opticalNativeMonitor=null;
        }
    }
    void reportStartup(){reportStartup(null);}
    void reportStartup(String reason){
        StartupStage stage=startupStage;
        var progress=nativeStartupProgress;
        String activePso="";
        if(!startupComplete&&progress!=null){
            if (stage == StartupStage.OPENING) {
            stage=switch(progress.stage()){
                case "loading-packaged-shaders" -> StartupStage.SHADERS;
                case "initializing-device-factory" -> StartupStage.DEVICE;
                case "selecting-hardware-adapter" -> StartupStage.ADAPTER;
                case "initializing-rtxpt-session" -> StartupStage.SESSION;
                case "creating-path-tracer" -> StartupStage.TRACER;
                case "creating-compute-pso" -> StartupStage.INITIAL_PSO;
                default -> stage;
            };
            }
            if (stage.floor < StartupStage.WORLD_READY.floor) activePso=progress.activePso();
        }
        long resolved = progress == null ? 0 : progress.cacheHits() + progress.cacheMisses();
        RenderStatus.starting(reason==null?stage.label:reason,activePso,startupStartedNanos,stage.floor,stage.ceiling,resolved);
    }
    private void sampleNativeStartup(long priorSession, long expectedSession){
        try{
            while(!Thread.currentThread().isInterrupted()&&!asyncClosing){
                var progress=RtxptRenderers.startupProgress();
                boolean currentSession = expectedSession == 0 ? progress.sessionGeneration() > priorSession
                        : progress.sessionGeneration() == expectedSession;
                if (currentSession) nativeStartupProgress=progress;
                LockSupport.parkNanos(STARTUP_SAMPLE_INTERVAL_NANOS);
            }
        }catch(RuntimeException|LinkageError failure){
            nativeStartupProgress=null;
            top.ceroxe.luminaengine.LuminaEngineClient.LOG.debug("Unable to sample RTXPT startup progress",failure);
        }
    }
    private void startStartupSampling(){
        if(startupSampler!=null&&startupSampler.isAlive())return;
        long expectedSession=nativeSessionGeneration;
        long priorSession=expectedSession == 0 ? RtxptRenderers.startupProgress().sessionGeneration() : 0;
        startupSampler=Thread.ofVirtual().name("LuminaEngine-RTXPT-startup-status")
                .start(()->sampleNativeStartup(priorSession, expectedSession));
    }
    private void stopStartupSampling(){
        var sampler=startupSampler;
        startupSampler=null;
        if(sampler!=null)sampler.interrupt();
        nativeStartupProgress=null;
    }
    private void startupStage(StartupStage stage){
        if(stage==startupStage)return;
        startupStage=stage;
        top.ceroxe.luminaengine.LuminaEngineClient.LOG.info("RTXPT_STARTUP: stage={}",stage.label);
    }
    void warmup(NativeLightingPlan initialPlan,int viewportWidth,int viewportHeight,CompletionStage<Void> predecessor){
        live();
        if(opening!=null||renderer!=null)return;
        opening=owner.submit(()->{
            var recording = new WarmupEvent();
            recording.begin();
            try{
                try(var span=StageTiming.cpu("startup.waitRetirement",0,0)){await(predecessor.toCompletableFuture());}
                if(asyncClosing)return null;
                startStartupSampling();
                try(var span=StageTiming.cpu("startup.openNative",0,0)){openRenderer(initialPlan);}
                nativeSessionGeneration=RtxptRenderers.startupProgress().sessionGeneration();
                if(asyncClosing)return null;
                startupStage(StartupStage.PSO);
                try(var span=StageTiming.cpu("startup.nativeWarmup",0,1)){
                    submitWorldWarmupFrame(initialPlan,viewportWidth,viewportHeight);
                }
                if(opticalDiagnosticAccess!=null)opticalNativeMonitor=opticalDiagnosticAccess.nativeDiagnosticMonitor();
                if(slowFrames!=null)slowFrames.warmupComplete();
                recording.completed = true;
                startupStage(StartupStage.WORLD_READY);
                top.ceroxe.luminaengine.LuminaEngineClient.LOG.info("RTXPT_STARTUP_WARMUP_COMPLETE: width={}, height={}, nativeFrameSubmitted=true, leaseReturned=true",
                        initialPlan.width(),initialPlan.height());
            }
            catch(RuntimeException|LinkageError failure){
                if (asyncClosing && failure instanceof CancellationException) return null;
                openingFailure=failure;
                top.ceroxe.luminaengine.LuminaEngineClient.LOG.error("RTXPT_STARTUP_FAILED: stage={}, action=world-frame-will-report-failure",
                        startupStage.label,failure);
                throw failure;
            }finally{
                stopStartupSampling();
                recording.commit();
            }
            return null;
        });
    }
    boolean warmupReady() {
        if (!pollWarmup(opening)) return false;
        opening = null;
        return true;
    }
    static boolean pollWarmup(Future<?> task) {
        if (task == null) return true;
        if (!task.isDone()) return false;
        await(task);
        return true;
    }
    private void openRenderer(NativeLightingPlan requested){
        if(renderer!=null)return;
        if(openingFailure!=null)throw new IllegalStateException("RTXPT startup warmup failed",openingFailure);
        startupStage(StartupStage.OPENING);
        try{
            renderer=RtxptRenderers.openNativeLighting(TerrainRenderer.configuration(),requested,runtimeCacheRoot);
            startupStage(StartupStage.CONFIGURE);
            lighting=renderer.extension(NativeLightingControl.class).orElseThrow();
            sparse=renderer.extension(SparseLightingControl.class).orElseThrow();
            lighting.lightingReconstruction(NativeLightingReconstruction.NONE);
            plan=requested;
            var diagnostics=renderer.extension(RtxptDiagnosticAccess.class).orElseThrow();
            if(slowFrames!=null)slowFrames.initialize(diagnostics,owner);
            else if(!OpticalDiagnostics.ENABLED){
                boolean timing=Boolean.getBoolean("luminaengine.nativeGpuTiming");
                // Calibrated producer-list markers require the adapter's DEEP recorder.
                // Keep this out of the ordinary SUMMARY and all timed A/B sessions.
                boolean calibration=Boolean.getBoolean("luminaengine.nativeReadyClock");
                if(calibration&&!timing)throw new IllegalArgumentException("Ready clock requires native GPU timing");
                diagnostics.diagnosticLevel(calibration?RtxptDiagnostics.Level.DEEP:
                        timing?RtxptDiagnostics.Level.SUMMARY:RtxptDiagnostics.Level.OFF);
                if(calibration)top.ceroxe.luminaengine.LuminaEngineClient.LOG.info("RESOLVE_AUDIT_ACTIVE nativeReadyClock=true");
            }
            if(OpticalDiagnostics.ENABLED){
                diagnostics.diagnosticLevel(RtxptDiagnostics.Level.DEEP);
                opticalDiagnosticAccess=diagnostics;
            }
        }catch(RuntimeException|LinkageError failure){
            openingFailure=failure;
            throw failure;
        }
    }
    private void submitWorldWarmupFrame(NativeLightingPlan requested,int width,int height){
        var neutralResponse=new NativeLightingHostResponse(new float[NativeLightingHostResponse.SAMPLES]);
        lighting.publishLightingAttributes(new NativeLightingPublication(1,List.of(),List.of(),null,null,neutralResponse));
        var raster=new org.joml.Matrix4f().setPerspective((float)Math.toRadians(70),(float)width/height,1000f,.05f,true);
        var camera=top.ceroxe.luminaengine.bridge.CameraFrame.create(1,width,height,raster,new org.joml.Matrix4f(),0,0,0);
        var actual=RenderFrameRequest.builder(1,requested.width(),requested.height(),CameraState.exactProjection(startupProjection(width,height)))
                .environment(EnvironmentState.neutral()).build();
        var origin=new float[3];
        var view=new RtxptWorldAccess.View(width,height,1,camera.reversedClipFromRelative(origin),origin,new float[4],new long[0]);
        try(var lease=renderer.extension(RtxptWorldAccess.class).orElseThrow().submitWorld(actual,view)
                .orElseThrow(()->new IllegalStateException("No empty world output during native startup"))){
            if(lease.frame().sequence()!=1)throw new IllegalStateException("Native startup returned another world frame");
        }
    }
    static ExactProjectionState startupProjection(int width, int height) {
        var raster = new org.joml.Matrix4f().setPerspective((float)Math.toRadians(70),
                (float)width / height, 1000f, .05f, true);
        var camera = top.ceroxe.luminaengine.bridge.CameraFrame.create(1,width,height,raster,new org.joml.Matrix4f(),0,0,0);
        return ExactProjectionState.builder(width,height)
                .matrixLayout(ExactProjectionState.MatrixLayout.ROW_MAJOR)
                .coordinateSystem(ExactProjectionState.CoordinateSystem.RIGHT_HANDED_NEGATIVE_Z_FORWARD)
                .depthConvention(ExactProjectionState.DepthConvention.ZERO_TO_ONE)
                .cameraToWorld(camera.cameraToWorld()).clipFromView(camera.projection()).build();
    }
    void apply(SceneTransaction transaction){live();pending.add(transaction);}

    boolean worldBusy(){return worldBusy;}

    CompletableFuture<WorldPacket> prepareWorld(RenderFrameRequest request,NativeLightingPlan requested,
            NativeLightingPublication attributes,List<SparseLightSource> blocks,List<SparseLightSource> dynamic,
            BlockLightIndex.SectionRange receiverRange,RtxptWorldAccess.View view){
        live();
        if(worldBusy)
            throw new IllegalStateException("Previous renderer frame still owns submission");
        var transactions=List.copyOf(pending);
        var delivery=new CompletableFuture<WorldPacket>();
        long queued=StageTiming.recording()?System.nanoTime():0;
        long camera=StageTiming.ENABLED?StageTiming.camera():0;
        worldBusy=true;
        try{
            owner.execute(()->{
                boolean applying=true;
                try(var timing=StageTiming.steps("owner.worldInputs",camera,request.sequence())){
                    if(queued!=0)timing.enqueued(queued);
                    timing.units(transactions.size());
                    if(asyncClosing)throw new CancellationException("Renderer closed before world submission");
                    if(renderer==null)openRenderer(requested);
                    else if(!requested.equals(plan)){lighting.nativeLightingPlan(requested);plan=requested;}
                    if(!startupComplete)startupStage(StartupStage.UPLOAD);
                    applyFrameInputs(transactions,blocks,dynamic,receiverRange,attributes);
                    applying=false;
                    if(view!=null&&!startupComplete)startupStage(StartupStage.SUBMIT);
                    var actual=request.toBuilder().minimumSceneRevision(revision).build();
                    timing.next(view==null?"owner.publishOnly":"owner.submitWorld");
                    var output=view==null?Optional.<RtxptWorldFrameLease>empty():
                            renderer.extension(RtxptWorldAccess.class).orElseThrow().submitWorld(actual,view);
                    timing.next("owner.delivery");
                    if(view!=null)captureOpticalNativeEvents(actual.sequence(),revision);
                    if(output.isPresent()&&!startupComplete){startupComplete=true;startupStage(StartupStage.PRESENT);}
                    // The main pass may already be running the same-frame vanilla
                    // fallback. The native producer must then retire its own lease.
                    if(!delivery.complete(new WorldPacket(actual,output)))output.ifPresent(RtxptWorldFrameLease::close);
                }catch(RuntimeException|Error failure){
                    if(applying&&!asyncClosing)mutationFailure=failure;
                    delivery.completeExceptionally(failure);
                }finally{worldBusy=false;}
            });
        }catch(RuntimeException|Error failure){worldBusy=false;throw failure;}
        pending.clear();
        return delivery;
    }

    private SceneTransaction applyFrameInputs(List<SceneTransaction> transactions,List<SparseLightSource> blocks,
            List<SparseLightSource> dynamic,BlockLightIndex.SectionRange receiverRange,NativeLightingPublication attributes){
        SceneTransaction combined=null;
        for(int i=0;i<transactions.size();i++){
            var transaction=transactions.get(i);
            if(i+1==transactions.size())combined=transaction;
            else{
                long accepted=renderer.apply(transaction).acceptedSceneRevision();
                if(accepted!=transaction.revision())throw new IllegalStateException("Lighting transaction revision mismatch");
                revision=accepted;
                if(transaction.reset())sources.reset();
            }
        }
        var accepted=sources.apply(sparse,combined,revision,blocks,dynamic,receiverRange);
        if(accepted!=null)revision=accepted.revision();
        if(attributes!=null){
            lighting.publishLightingAttributes(attributes);
        }
        return accepted;
    }
    static boolean awaitWithin(Future<?> future,long nanos){
        if(future.isDone())return true;
        try{future.get(nanos,TimeUnit.NANOSECONDS);return true;}
        catch(ExecutionException ignored){return true;} // The consumer propagates it from join().
        catch(TimeoutException ignored){return false;}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();return false;}
    }
    private static <T> T await(Future<T> future){
        boolean interrupted=false;
        try{
            // Keep ownership recoverable on interruption; never abandon a live native lease.
            while(true)try{return future.get();}catch(InterruptedException e){interrupted=true;}
        }catch(ExecutionException e){
            if(e.getCause() instanceof RuntimeException failure)throw failure;
            if(e.getCause() instanceof Error failure)throw failure;
            throw new IllegalStateException("RTXPT owner failed",e.getCause());
        }finally{if(interrupted)Thread.currentThread().interrupt();}
    }
    /** Call on the presentation thread after retiring its imported GPU resources. */
    CompletionStage<Void> closeAsync(){
        if(closed)return CompletableFuture.completedStage(null);
        if(asyncClose!=null&&!asyncClose.isDone())return asyncClose.minimalCompletionStage();
        closing=true;
        asyncClosing=true;
        pending.clear();
        var completion=new CompletableFuture<Void>();
        asyncClose=completion;
        try{owner.execute(()->finishAsyncClose(completion));}
        catch(RuntimeException|Error failure){
            completion.completeExceptionally(failure);
        }
        return completion.minimalCompletionStage();
    }

    private void finishAsyncClose(CompletableFuture<Void> completion){
        // The same serial owner runs this after the last submission or cancellation.
        Throwable failure=null;
        if(renderer!=null)try{renderer.close();renderer=null;}
            catch(RuntimeException|Error e){failure=e;}
        if(slowFrames!=null)try{slowFrames.close();}catch(RuntimeException|Error e){failure=append(failure,e);}
        if(renderer==null){
            sources.reset();owner.shutdown();closed=true;
        }
        if(failure==null)completion.complete(null);else completion.completeExceptionally(failure);
    }

    private static Throwable append(Throwable failure,Throwable next){
        if(failure==null)return next;
        if(failure!=next)failure.addSuppressed(next);
        return failure;
    }

    @Override public void close(){
        if(closed)return;
        await(closeAsync().toCompletableFuture());
    }
}
