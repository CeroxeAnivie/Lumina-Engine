package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.CompactVectorArray;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import top.ceroxe.luminaengine.bridge.FeatureDraw;
import top.ceroxe.luminaengine.bridge.WorldFeatureUpload;
import top.ceroxe.luminaengine.renderer.TranslucentQuadSorting;

@Mixin(StagedVertexBuffer.class)
abstract class StagedWorldVerticesMixin implements WorldFeatureUpload.Vertices {
    @Unique private final TranslucentQuadSorting luminaengine$worldSortingDecoder = new TranslucentQuadSorting();
    @Unique private boolean luminaengine$sortWorldTranslucency;

    @Override @Invoker("finishLastVertexBuilder") public abstract void luminaengine$finishVertices();

    @Override public void luminaengine$sortWorldTranslucency(boolean enabled) {
        luminaengine$sortWorldTranslucency = enabled;
    }

    @WrapOperation(method = "uploadDrawsToBuffers", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/renderer/StagedVertexBuffer;decodeSortingPoints(Lnet/minecraft/client/renderer/StagedVertexBuffer$Draw;)Lcom/mojang/blaze3d/vertex/CompactVectorArray;"))
    private CompactVectorArray worldSortingPoints(StagedVertexBuffer.Draw draw, Operation<CompactVectorArray> original) {
        if (luminaengine$sortWorldTranslucency) {
            var points = ((FeatureDraw) draw).luminaengine$closestSortingPoints(luminaengine$worldSortingDecoder);
            if (points != null) return points;
        }
        return original.call(draw);
    }
}
