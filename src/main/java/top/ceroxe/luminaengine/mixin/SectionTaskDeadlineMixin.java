package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection.SectionTask;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import top.ceroxe.luminaengine.terrain.ChunkUpdateDeadline;

@Mixin(SectionTask.class)
abstract class SectionTaskDeadlineMixin implements ChunkUpdateDeadline.Task {
    @Unique private @Nullable ChunkUpdateDeadline luminaengine$deadline;

    @Override public @Nullable ChunkUpdateDeadline luminaengine$deadline() { return luminaengine$deadline; }

    @Override public void luminaengine$deadline(ChunkUpdateDeadline deadline) { luminaengine$deadline = deadline; }
}
