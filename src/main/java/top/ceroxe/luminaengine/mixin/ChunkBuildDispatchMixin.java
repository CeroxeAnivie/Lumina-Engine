package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.CrashReport;
import net.minecraft.TracingExecutor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.SectionBufferBuilderPool;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection.SectionTask;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection.SectionTask.SectionTaskResult;
import net.minecraft.client.renderer.chunk.SectionTaskDynamicQueue;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.RenderSettings;
import top.ceroxe.luminaengine.terrain.ChunkBuildDispatch;
import top.ceroxe.luminaengine.terrain.ChunkUpdateDeadline;

@Mixin(SectionRenderDispatcher.class)
abstract class ChunkBuildDispatchMixin implements ChunkUpdateDeadline.Dispatcher {
    @Shadow @Final private SectionTaskDynamicQueue queue;
    @Shadow @Final private SectionBufferBuilderPool bufferPool;
    @Shadow @Final private SectionBufferBuilderPack fixedBuffers;
    @Shadow @Final private TracingExecutor executor;
    @Shadow @Final private AtomicReference<Vec3> cameraPosition;
    @Shadow private volatile boolean closed;
    @Shadow public abstract void lock();
    @Shadow public abstract void unlock();
    @Shadow public abstract void uploadTerrainBuffersToGpu();
    @Unique private ChunkBuildDispatch<SectionBufferBuilderPack> luminaengine$buildDispatch;
    @Unique private final ArrayDeque<SectionTask> luminaengine$urgent = new ArrayDeque<>();
    @Unique private final ArrayList<SectionTask> luminaengine$deadlineBuilds = new ArrayList<>();
    @Unique private boolean luminaengine$uploadAllLayers;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void createBuildDispatch(CallbackInfo ci) {
        luminaengine$buildDispatch = new ChunkBuildDispatch<>(executor, bufferPool::acquire, bufferPool::release,
                this::luminaengine$buildNext, () -> !closed, this::luminaengine$queueSize, bufferPool::getFreeBufferCount,
                RenderSettings.CHUNK_BUILD_THREADS::value);
    }

    @Unique private int luminaengine$queueSize() {
        synchronized (queue) { return queue.size() + luminaengine$urgent.size(); }
    }

    @Inject(method = "schedule", at = @At("HEAD"), cancellable = true)
    private void enqueueBuild(SectionTask task, CallbackInfo ci) {
        ci.cancel();
        synchronized (queue) {
            if (closed) {
                task.cancel();
                return;
            }
            queue.add(task);
        }
        luminaengine$buildDispatch.request();
    }

    @Unique private void luminaengine$buildNext(SectionBufferBuilderPack buffers) {
        SectionTask task;
        synchronized (queue) {
            if (closed) return;
            task = luminaengine$urgent.pollFirst();
            if (task == null) task = queue.poll(cameraPosition.get());
        }
        if (task != null) luminaengine$runBuild(task, buffers);
    }

    @Unique private void luminaengine$runBuild(SectionTask task, SectionBufferBuilderPack buffers) {
        var state = (SectionTaskAccess) task;
        var deadline = ((ChunkUpdateDeadline.Task) task).luminaengine$deadline();
        if (state.luminaengine$cancelled().get() || state.luminaengine$completed().get()) {
            if (deadline != null) deadline.complete();
            return;
        }
        boolean success = false;
        try {
            success = task.doTask(buffers) == SectionTaskResult.SUCCESSFUL;
        } catch (Exception failure) {
            Minecraft.getInstance().delayCrash(CrashReport.forThrowable(failure, "Building terrain section"));
        } finally {
            state.luminaengine$completed().set(true);
            if (deadline != null) deadline.complete();
            if (success) buffers.clearAll();
            else buffers.discardAll();
        }
    }

    @Override public void luminaengine$scheduleDeadlineBuild(RenderSection section, RenderSectionRegion region) {
        if (closed) return;
        var task = ((SectionBuildAccess) section).luminaengine$createCompileTask(region);
        ((ChunkUpdateDeadline.Task) task).luminaengine$deadline(new ChunkUpdateDeadline());
        luminaengine$deadlineBuilds.add(task);
        synchronized (queue) { luminaengine$urgent.addLast(task); }
        luminaengine$buildDispatch.request();
    }

    @Override public void luminaengine$finishDeadlineBuilds() {
        if (luminaengine$deadlineBuilds.isEmpty()) return;
        luminaengine$uploadAllLayers = true;
        try {
            for (var task : luminaengine$deadlineBuilds) {
                boolean queued;
                synchronized (queue) { queued = luminaengine$urgent.remove(task); }
                // Take jobs which still have no worker. A job already running can request
                // a staging upload while the render thread waits for it to finish.
                if (queued) luminaengine$runBuild(task, fixedBuffers);
                ((ChunkUpdateDeadline.Task) task).luminaengine$deadline().await(this::luminaengine$uploadDeadlineMeshes);
            }
            lock();
            try {
                for (var task : luminaengine$deadlineBuilds) {
                    ((ChunkUpdateDeadline.Task) task).luminaengine$deadline().publishEmptyMesh();
                }
                uploadTerrainBuffersToGpu();
            } finally {
                unlock();
            }
        } finally {
            luminaengine$deadlineBuilds.clear();
            luminaengine$uploadAllLayers = false;
        }
    }

    @Unique private void luminaengine$uploadDeadlineMeshes() {
        lock();
        try {
            uploadTerrainBuffersToGpu();
        } finally {
            unlock();
        }
    }

    @ModifyExpressionValue(method = "uploadTerrainBuffersToGpu", at = @At(value = "INVOKE", ordinal = 0, target =
            "Lcom/mojang/blaze3d/vertex/UberGpuBuffer;uploadStagedAllocations(Lcom/mojang/blaze3d/systems/GpuDevice;Lcom/mojang/blaze3d/vertex/StagingBuffer$Uploader;)Z"))
    private boolean honorDeadlineAcrossAllLayers(boolean resized) {
        return resized && !luminaengine$uploadAllLayers;
    }

    @Inject(method = "clearCompileQueue", at = @At("HEAD"))
    private void clearDeadlineQueue(CallbackInfo ci) {
        synchronized (queue) {
            luminaengine$deadlineBuilds.forEach(SectionTask::cancel);
            luminaengine$urgent.clear();
        }
        luminaengine$deadlineBuilds.clear();
    }

    @Inject(method = "uploadTerrainBuffersToGpu", at = @At("RETURN"))
    private void checkBuildBacklog(CallbackInfo ci) {
        // Also pick up a hot limit increase or buffers returned by the previous world.
        luminaengine$buildDispatch.request();
    }
}
