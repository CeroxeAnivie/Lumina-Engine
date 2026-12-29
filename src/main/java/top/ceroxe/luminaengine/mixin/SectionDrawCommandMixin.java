package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPass;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSectionBufferSlice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import top.ceroxe.luminaengine.bridge.SectionDrawCommands;

@Mixin(RenderSectionBufferSlice.class)
abstract class SectionDrawCommandMixin implements SectionDrawCommands.Slice {
    @Unique private RenderPass.Draw<GpuBufferSlice[]> luminaengine$command;
    @Unique private RenderPass.Draw<GpuBufferSlice[]> luminaengine$firstSpan;
    @Unique private RenderPass.Draw<GpuBufferSlice[]> luminaengine$secondSpan;

    @Override public RenderPass.Draw<GpuBufferSlice[]> luminaengine$lastDraw() { return luminaengine$command; }
    @Override public void luminaengine$lastDraw(RenderPass.Draw<GpuBufferSlice[]> draw) {
        luminaengine$command = draw;
        luminaengine$firstSpan = null;
        luminaengine$secondSpan = null;
    }

    @Override public RenderPass.Draw<GpuBufferSlice[]> luminaengine$faceDraw(RenderPass.Draw<GpuBufferSlice[]> draw,
            int range, int firstQuad, int quads) {
        int firstVertex = draw.baseVertex() + 4 * firstQuad;
        int count = 6 * quads;
        var previous = range == 0 ? luminaengine$firstSpan : luminaengine$secondSpan;
        if (previous != null && previous.baseVertex() == firstVertex && previous.indexCount() == count) return previous;
        var span = new RenderPass.Draw<>(draw.slot(), draw.vertexBuffer(), null, null, 0, count, firstVertex,
                draw.uniformUploaderConsumer());
        if (range == 0) luminaengine$firstSpan = span;
        else luminaengine$secondSpan = span;
        return span;
    }
}
