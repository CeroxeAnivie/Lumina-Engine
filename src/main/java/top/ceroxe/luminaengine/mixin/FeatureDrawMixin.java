package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.CompactVectorArray;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.particle.SingleQuadParticle;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.FeatureDraw;
import top.ceroxe.luminaengine.bridge.FeatureGeometry;
import top.ceroxe.luminaengine.bridge.BlockAtlas;
import top.ceroxe.luminaengine.bridge.VisibleBlockAnimations;
import top.ceroxe.luminaengine.renderer.TranslucentQuadSorting;

@Mixin(StagedVertexBuffer.Draw.class)
abstract class FeatureDrawMixin implements FeatureDraw {
    @Shadow @Final private VertexFormat format;
    @Shadow @Final private @Nullable VertexSorting quadSorting;
    @Shadow @Final private List<ByteBufferBuilder.Result> vertexBufferSlices;
    @Shadow private int vertexCount;

    @Unique private RenderType luminaengine$type;
    @Unique private SingleQuadParticle.Layer luminaengine$particleLayer;
    @Override public void luminaengine$renderType(RenderType type) { luminaengine$type = type; }
    @Override public RenderType luminaengine$renderType() { return luminaengine$type; }
    @Override public void luminaengine$particleLayer(SingleQuadParticle.Layer layer) { luminaengine$particleLayer = layer; }

    @Override public @Nullable CompactVectorArray luminaengine$closestSortingPoints(TranslucentQuadSorting decoder) {
        if (quadSorting != VertexSorting.DISTANCE_TO_ORIGIN) return null;
        var position = format.getElement("Position");
        if (position == null || position.format() != GpuFormat.RGB32_FLOAT) return null;

        var points = new CompactVectorArray(vertexCount / 4);
        int offset = 0;
        int stride = format.getVertexSize();
        for (var slice : vertexBufferSlices) {
            int quads = slice.size() / (4 * stride);
            decoder.decode(slice.byteBuffer(), stride, position.offset(), points, offset, quads);
            offset += quads;
        }
        return points;
    }

    @Inject(method = "append", at = @At("HEAD"))
    private void capture(MeshData mesh, CallbackInfo ci) {
        top.ceroxe.luminaengine.lighting.EquipmentLightCapture.vertices(mesh);
        if (luminaengine$particleLayer != null) {
            if (BlockAtlas.TEXTURE_LOCATION.equals(luminaengine$particleLayer.textureAtlasLocation()) && VisibleBlockAnimations.enabled()) {
                VisibleBlockAnimations.mark(mesh);
            }
            FeatureGeometry.captureParticleDraw(this,luminaengine$particleLayer,mesh);
        }
        if (luminaengine$type != null) {
            if (VisibleBlockAnimations.enabled()) {
                var setup = (RenderSetupAccess) (Object) ((RenderTypeAccess) luminaengine$type).luminaengine$setup();
                for (var binding : setup.luminaengine$textures().values()) {
                    if (binding instanceof TextureBindingAccess texture && BlockAtlas.TEXTURE_LOCATION.equals(texture.luminaengine$location())) {
                        if (mesh.indexBuffer() == null) VisibleBlockAnimations.mark(mesh);
                        else VisibleBlockAnimations.markAll();
                        break;
                    }
                }
            }
            FeatureGeometry.captureDraw(this,luminaengine$type,mesh);
        }
    }
}
