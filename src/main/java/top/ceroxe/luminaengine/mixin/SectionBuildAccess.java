package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection.SectionTask;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(RenderSection.class)
interface SectionBuildAccess {
    @Invoker("createCompileTask") SectionTask luminaengine$createCompileTask(RenderSectionRegion region);
    @Invoker("setSectionMesh") SectionMesh luminaengine$setSectionMesh(SectionMesh mesh);
    @Invoker("releaseSectionMesh") void luminaengine$releaseSectionMesh(SectionMesh mesh);
}
