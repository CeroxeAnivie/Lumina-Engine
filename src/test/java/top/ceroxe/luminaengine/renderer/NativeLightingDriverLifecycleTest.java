package top.ceroxe.luminaengine.renderer;

import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import top.ceroxe.rt.renderer.rtxpt.RtxptWorldAccess;
import top.ceroxe.luminaengine.RenderStatus;
import org.junit.jupiter.api.Test;
import top.ceroxe.rt.renderer.api.*;
import static org.junit.jupiter.api.Assertions.*;

/** Pure CPU ownership checks: no provider discovery, native initialization or GL context. */
class NativeLightingDriverLifecycleTest {
    @Test void startupSurvivesTimeoutAndStaleLeaseUntilActualWorldHandoff() throws Exception {
        var driver=new NativeLightingDriver(Path.of("build/test-runtime"));
        try(var terrain=new TerrainRenderer(Path.of("build/test-runtime"))){
            var owner=TerrainRenderer.class.getDeclaredField("driver");owner.setAccessible(true);owner.set(terrain,driver);
            var stage=NativeLightingDriver.class.getDeclaredField("startupStage");stage.setAccessible(true);
            for(var milestone:stage.getType().getEnumConstants()){
                stage.set(driver,milestone);driver.reportStartup();
                var original=RenderStatus.current().startup();assertNotNull(original);
                terrain.reportWait("使用原版绘制");
                assertEquals(original,RenderStatus.current().startup());
                assertEquals("使用原版绘制",RenderStatus.current().detail());
                driver.reportStartup();assertEquals(original,RenderStatus.current().startup());
            }
            assertEquals(97,RenderStatus.current().startup().floor());
            var presented=TerrainRenderer.class.getDeclaredField("firstWorldPresented");presented.setAccessible(true);presented.set(terrain,true);
            RenderStatus.active(1,1);terrain.reportWait("本帧未就绪");
            assertNull(RenderStatus.current().startup());
        }finally{RenderStatus.waiting("等待世界");}
    }
    @Test void warmupGateReturnsImmediatelyAndSurfacesCompletedFailure() {
        var task = new CompletableFuture<Void>();
        assertFalse(NativeLightingDriver.pollWarmup(task));
        task.complete(null);
        assertTrue(NativeLightingDriver.pollWarmup(task));
        var failure = new IllegalStateException("warmup failed");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> NativeLightingDriver.pollWarmup(CompletableFuture.failedFuture(failure))));
    }
    @Test void steadyPresentationWaitsForItsOwnSubmissionOnlyWithinBudget() {
        var completion = new CompletableFuture<Void>();
        assertFalse(NativeLightingDriver.awaitWithin(completion,0));
        assertFalse(completion.isDone());
        CompletableFuture.delayedExecutor(60,TimeUnit.MILLISECONDS).execute(()->completion.complete(null));
        assertTrue(NativeLightingDriver.awaitWithin(completion,TimeUnit.SECONDS.toNanos(1)));
    }
    @Test void interruptedWaitKeepsTheOutstandingRequestAndInterruptFlag() {
        var pending=new CompletableFuture<NativeLightingDriver.WorldPacket>();
        Thread.currentThread().interrupt();
        try {
            assertFalse(NativeLightingDriver.awaitWithin(pending,TimeUnit.SECONDS.toNanos(1)));
            assertTrue(Thread.currentThread().isInterrupted());
            assertFalse(pending.isDone());
        } finally { Thread.interrupted(); }
    }
    @Test void presentationWaitBudgetDoesNotWaitBeyondDeadline() {
        var pending=new CompletableFuture<NativeLightingDriver.WorldPacket>();
        assertFalse(NativeLightingDriver.awaitWithin(pending,0));
        pending.complete(null);
        assertTrue(NativeLightingDriver.awaitWithin(pending,0));
    }

    private static NativeLightingDriver driver() { return new NativeLightingDriver(Path.of("build/test-runtime")); }
    private static void field(Object target,String name,Object value) throws Exception {
        var field=target.getClass().getDeclaredField(name);field.setAccessible(true);field.set(target,value);
    }
    private static Object field(Object target,String name) throws Exception {
        var field=target.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(target);
    }
    private static Renderer renderer(AtomicInteger closes,AtomicReference<Thread> owner) {
        return (Renderer)Proxy.newProxyInstance(Renderer.class.getClassLoader(),new Class<?>[]{Renderer.class},(proxy,method,args)->{
            if(method.getName().equals("close")){closes.incrementAndGet();owner.set(Thread.currentThread());return null;}
            throw new AssertionError("Unexpected renderer operation: "+method);
        });
    }
    @Test void successfulCloseIsIdempotentAndRejectsNewSceneWork() throws Exception {
        var driver=driver();var closes=new AtomicInteger();var closeThread=new AtomicReference<Thread>();
        field(driver,"renderer",renderer(closes,closeThread));driver.close();
        assertDoesNotThrow(driver::close);assertEquals(1,closes.get());
        assertThrows(IllegalStateException.class,()->driver.apply(SceneTransaction.empty(1)));
        assertTrue(((ExecutorService)field(driver,"owner")).isShutdown());
    }
    @Test void nativeCloseFailureKeepsTheOwnerAliveAndRetriesOnTheSameThread() throws Exception {
        var driver=driver();var attempts=new AtomicInteger();var closeThread=new AtomicReference<Thread>();
        var failure=new IllegalStateException("Consumer completion has not retired yet");
        var renderer=(Renderer)Proxy.newProxyInstance(Renderer.class.getClassLoader(),new Class<?>[]{Renderer.class},(proxy,method,args)->{
            if(!method.getName().equals("close"))throw new AssertionError("Unexpected renderer operation: "+method);
            if(attempts.getAndIncrement()==0){closeThread.set(Thread.currentThread());throw failure;}
            assertSame(closeThread.get(),Thread.currentThread(),"Retry must preserve native owner identity");return null;
        });
        field(driver,"renderer",renderer);
        try {
            assertSame(failure,assertThrows(IllegalStateException.class,driver::close));
            assertFalse(((ExecutorService)field(driver,"owner")).isShutdown(),"A rejected close must remain recoverable");
            assertSame(renderer,field(driver,"renderer"));
            assertThrows(IllegalStateException.class,()->driver.apply(SceneTransaction.empty(1)),"Closing driver cannot accept new publications");
            assertDoesNotThrow(driver::close);assertEquals(2,attempts.get());
            assertTrue(((ExecutorService)field(driver,"owner")).isShutdown());
            assertDoesNotThrow(driver::close);assertEquals(2,attempts.get());
        } finally {((ExecutorService)field(driver,"owner")).shutdownNow();}
    }
    @Test void asyncCloseRetriesNativeCloseOnTheSameOwner() throws Exception {
        var driver=driver();var firstOwner=new AtomicReference<Thread>();
        var failure=new IllegalStateException("Consumer GPU completion is still pending");
        var renderer=(Renderer)Proxy.newProxyInstance(Renderer.class.getClassLoader(),new Class<?>[]{Renderer.class},(proxy,method,args)->{
            assertEquals("close",method.getName());
            if(firstOwner.compareAndSet(null,Thread.currentThread()))throw failure;
            assertSame(firstOwner.get(),Thread.currentThread());return null;
        });
        field(driver,"renderer",renderer);
        try {
            assertSame(failure,assertThrows(ExecutionException.class,
                ()->driver.closeAsync().toCompletableFuture().get(2,TimeUnit.SECONDS)).getCause());
            assertSame(renderer,field(driver,"renderer"));
            driver.closeAsync().toCompletableFuture().get(2,TimeUnit.SECONDS);
            assertTrue(((ExecutorService)field(driver,"owner")).isShutdown());
        } finally {((ExecutorService)field(driver,"owner")).shutdown();}
    }
    @Test void noOutputMeansVanillaAndNeverPublishesAnIntermediatePacket() throws Exception {
        verifySubmission(null,false);
    }
    @Test void failedSubmissionIsObservableAndDoesNotSkipRendererClose() throws Exception {
        verifySubmission(new IllegalStateException("native submission failed"),false);
    }
    @Test void asyncCloseWaitsForCancelledSubmissionOnTheSameOwner() throws Exception {
        verifySubmission(null,true);
    }
    private static void verifySubmission(RuntimeException failure,boolean cancel) throws Exception {
        var plan=NativeLightingPlan.defaults(16,16);
        var request=RenderFrameRequest.builder(1,16,16,CameraState.lookAt(0,0,4,0,0,0).build()).build();
        var view=new RtxptWorldAccess.View(16,16,1,new org.joml.Matrix4f().get(new float[16]),new float[3],new float[4],new long[0]);
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var closes=new AtomicInteger();var thread=new AtomicReference<Thread>();
        RtxptWorldAccess world=(actual,snapshot)->{
            thread.set(Thread.currentThread());
            assertSame(view,snapshot);assertEquals(request.sequence(),actual.sequence());
            entered.countDown();
            try {assertTrue(release.await(5,TimeUnit.SECONDS));}
            catch(InterruptedException e){throw new AssertionError(e);}
            if(failure!=null)throw failure;
            return Optional.empty();
        };
        var renderer=(Renderer)Proxy.newProxyInstance(Renderer.class.getClassLoader(),new Class<?>[]{Renderer.class},(proxy,method,args)->{
            if(method.getName().equals("extension")){assertSame(RtxptWorldAccess.class,args[0]);return Optional.of(world);}
            if(method.getName().equals("close")){assertSame(thread.get(),Thread.currentThread());closes.incrementAndGet();return null;}
            throw new AssertionError(method);
        });
        try(var driver=driver()){
            var sparse=(SparseLightingControl)Proxy.newProxyInstance(SparseLightingControl.class.getClassLoader(),
                    new Class<?>[]{SparseLightingControl.class},(proxy,method,args)->{
                assertEquals("sparseLightingCapacity",method.getName());
                return new SparseLightingControl.Capacity(1,1,1);
            });
            field(driver,"renderer",renderer);field(driver,"sparse",sparse);
            field(driver,"plan",plan);field(driver,"startupComplete",true);
            var frame=driver.prepareWorld(request,plan,null,List.of(),List.of(),null,view);
            try {
                assertTrue(entered.await(2,TimeUnit.SECONDS));
                assertTrue(driver.worldBusy());assertFalse(frame.isDone());
                assertThrows(IllegalStateException.class,()->driver.prepareWorld(request,plan,null,List.of(),List.of(),null,view));
                if(cancel){
                    assertTrue(frame.cancel(false));
                    var retiring=driver.closeAsync().toCompletableFuture();
                    assertFalse(retiring.isDone());assertEquals(0,closes.get());
                    release.countDown();retiring.get(2,TimeUnit.SECONDS);
                    assertTrue(frame.isCancelled());
                }else{
                    release.countDown();
                    if(failure!=null)assertSame(failure,assertThrows(ExecutionException.class,()->frame.get(2,TimeUnit.SECONDS)).getCause());
                    else {
                        var result=frame.get(2,TimeUnit.SECONDS);
                        assertTrue(result.lease().isEmpty());assertEquals(request.sequence(),result.request().sequence());
                    }
                }
            }finally{release.countDown();}
        }
        assertEquals(1,closes.get());
    }
}
