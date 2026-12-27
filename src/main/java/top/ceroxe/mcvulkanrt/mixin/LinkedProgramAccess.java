package top.ceroxe.mcvulkanrt.mixin;

import com.mojang.blaze3d.opengl.GlProgram;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(GlProgram.class)
public interface LinkedProgramAccess {
    @Invoker("<init>")
    static GlProgram mcvulkanrt$create(int id,String label){throw new AssertionError();}
}
