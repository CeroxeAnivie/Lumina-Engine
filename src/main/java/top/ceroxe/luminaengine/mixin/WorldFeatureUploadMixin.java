package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import top.ceroxe.luminaengine.RenderSettings;
import top.ceroxe.luminaengine.bridge.WorldFeatureUpload;

@Mixin(FeatureRenderDispatcher.class)
abstract class WorldFeatureUploadMixin implements WorldFeatureUpload {
    @Unique private SubmitNodeStorage luminaengine$worldNodes;
    @Unique private Runnable luminaengine$ready;

    @Override public void luminaengine$beforeUpload(SubmitNodeStorage nodes, Runnable ready) {
        luminaengine$worldNodes = nodes;
        luminaengine$ready = ready;
    }

    @WrapOperation(method = "prepareFrameWithContext", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/renderer/StagedVertexBuffer;upload()V"))
    private void prepareWorldBeforeUpload(StagedVertexBuffer vertices, Operation<Void> upload,
            @Local(argsOnly = true) SubmitNodeStorage nodes) {
        if (luminaengine$ready != null && nodes == luminaengine$worldNodes) {
            var ready = luminaengine$ready;
            luminaengine$beforeUpload(null, null);
            // append() captures the last entity mesh and equipment light. upload() subsequently
            // sees an empty builder and runs the ordinary packing, sorting and GPU copies.
            var worldVertices = (WorldFeatureUpload.Vertices) vertices;
            worldVertices.luminaengine$finishVertices();
            ready.run();
            worldVertices.luminaengine$sortWorldTranslucency(RenderSettings.ENTITY_TRANSLUCENT_SORTING.enabled());
            try {
                upload.call(vertices);
            } finally {
                worldVertices.luminaengine$sortWorldTranslucency(false);
            }
            return;
        }
        upload.call(vertices);
    }
}
