package top.ceroxe.luminaengine.bridge;

import com.mojang.blaze3d.vertex.CompactVectorArray;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.particle.SingleQuadParticle;
import org.jspecify.annotations.Nullable;
import top.ceroxe.luminaengine.renderer.TranslucentQuadSorting;

/** Metadata travels with the native draw, never with a borrowed vertex buffer. */
public interface FeatureDraw {
    void luminaengine$renderType(RenderType type);
    RenderType luminaengine$renderType();
    void luminaengine$particleLayer(SingleQuadParticle.Layer layer);

    /** Returns camera-relative sorting points during upload, or null to keep the draw's original policy. */
    @Nullable CompactVectorArray luminaengine$closestSortingPoints(TranslucentQuadSorting decoder);
}
