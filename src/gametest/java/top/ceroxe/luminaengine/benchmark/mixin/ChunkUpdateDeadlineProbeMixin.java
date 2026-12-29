package top.ceroxe.luminaengine.benchmark.mixin;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.ChunkBuildGameTest;

@Mixin(LevelRenderer.class)
abstract class ChunkUpdateDeadlineProbeMixin {
    @Unique private static final boolean luminaengine$VERIFY_DEADLINES = Boolean.getBoolean("luminaengine.chunkBuildSmoke");
    @Shadow @Final private LevelRenderState levelRenderState;

    @Inject(method = "render", at = @At("HEAD"))
    private void beginRenderFrame(CallbackInfo ci) {
        if (luminaengine$VERIFY_DEADLINES) ChunkBuildGameTest.beginRenderFrame();
    }

    @Inject(method = "compileSections", at = @At("HEAD"))
    private void inspectBuildInput(CallbackInfo ci) {
        if (!luminaengine$VERIFY_DEADLINES) return;
        for (var update : levelRenderState.sectionUpdateRenderStates) ChunkBuildGameTest.inspectBuildInput(update.sectionNode());
    }

    @Inject(method = "addMainPass", at = @At("HEAD"))
    private void inspectDrawSelection(CallbackInfo ci) {
        if (luminaengine$VERIFY_DEADLINES) ChunkBuildGameTest.inspectDrawSelection();
    }
}
