package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.opengl.GlProgram;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(GlProgram.class)
public interface LinkedProgramAccess {
    @Invoker("<init>")
    static GlProgram luminaengine$create(int id,String label){throw new AssertionError();}
}
