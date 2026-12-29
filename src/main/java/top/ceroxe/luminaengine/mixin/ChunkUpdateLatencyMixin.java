package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import java.util.ArrayList;
import net.minecraft.client.PrioritizeChunkUpdates;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.RenderSettings;
import top.ceroxe.luminaengine.terrain.ChunkUpdateDeadline;
import top.ceroxe.luminaengine.terrain.ChunkUpdateLatency;

@Mixin(LevelRenderer.class)
abstract class ChunkUpdateLatencyMixin {
    @Shadow private SectionRenderDispatcher sectionRenderDispatcher;
    @Shadow protected abstract void compileSections(CameraRenderState camera);
    @Shadow protected abstract void scheduleTranslucentSectionResort(Vec3 camera);

    @Unique private ChunkUpdateLatency luminaengine$latency = ChunkUpdateLatency.VANILLA;
    @Unique private final ArrayList<Runnable> luminaengine$lateUpdates = new ArrayList<>();

    @Inject(method = "render", at = @At(value = "INVOKE", shift = At.Shift.AFTER, target =
            "Lnet/minecraft/client/renderer/LevelRenderer;repositionCamera(Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
    private void startDeadlineBuilds(CallbackInfo ci, @Local(argsOnly = true) CameraRenderState camera) {
        luminaengine$latency = RenderSettings.chunkUpdateLatency();
        if (!luminaengine$latency.hasFrameDeadline()) return;
        compileSections(camera);
        if (luminaengine$latency == ChunkUpdateLatency.IMMEDIATE) {
            ((ChunkUpdateDeadline.Dispatcher) sectionRenderDispatcher).luminaengine$finishDeadlineBuilds();
        }
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/renderer/LevelRenderer;compileSections(Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
    private void finishFrameBuilds(LevelRenderer renderer, CameraRenderState camera, Operation<Void> vanilla) {
        if (!luminaengine$latency.hasFrameDeadline()) {
            vanilla.call(renderer, camera);
            return;
        }
        if (luminaengine$latency == ChunkUpdateLatency.SOON) {
            ((ChunkUpdateDeadline.Dispatcher) sectionRenderDispatcher).luminaengine$finishDeadlineBuilds();
        }
        for (var build : luminaengine$lateUpdates) build.run();
        luminaengine$lateUpdates.clear();
        scheduleTranslucentSectionResort(camera.pos);
    }

    @ModifyExpressionValue(method = "compileSections", at = @At(value = "FIELD", target =
            "Lnet/minecraft/client/renderer/state/OptionsRenderState;prioritizeChunkUpdates:Lnet/minecraft/client/PrioritizeChunkUpdates;"))
    private PrioritizeChunkUpdates choosePriority(PrioritizeChunkUpdates vanilla) {
        return luminaengine$latency.hasFrameDeadline() ? PrioritizeChunkUpdates.NEARBY : vanilla;
    }

    @WrapOperation(method = "compileSections", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;compileSync(Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;)V"))
    private void chooseBuildLatency(RenderSection section, RenderSectionRegion region, Operation<Void> compile) {
        switch (luminaengine$latency) {
            case VANILLA -> compile.call(section, region);
            case DEFERRED -> section.compileAsync(region);
            case IMMEDIATE, SOON -> ((ChunkUpdateDeadline.Dispatcher) sectionRenderDispatcher)
                    .luminaengine$scheduleDeadlineBuild(section, region);
        }
    }

    @WrapOperation(method = "compileSections", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;compileAsync(Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;)V"))
    private void keepBackgroundBuildsAtFrameEnd(RenderSection section, RenderSectionRegion region, Operation<Void> compile) {
        if (luminaengine$latency.hasFrameDeadline()) luminaengine$lateUpdates.add(() -> section.compileAsync(region));
        else compile.call(section, region);
    }

    @WrapOperation(method = "compileSections", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/renderer/LevelRenderer;scheduleTranslucentSectionResort(Lnet/minecraft/world/phys/Vec3;)V"))
    private void keepResortsAtFrameEnd(LevelRenderer renderer, Vec3 camera, Operation<Void> schedule) {
        if (!luminaengine$latency.hasFrameDeadline()) schedule.call(renderer, camera);
    }

}
