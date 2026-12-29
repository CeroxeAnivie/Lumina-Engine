package top.ceroxe.luminaengine.bridge;

import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.opengl.GlTexture;
public final class HostColorBarrier {
    private HostColorBarrier() {}
    static boolean canCompositeInPlace(GpuTexture color){
        if(!(color instanceof GlTexture)||Boolean.getBoolean("luminaengine.forceNativeColorCopy"))return false;
        var caps=org.lwjgl.opengl.GL.getCapabilities();return caps.OpenGL45||caps.GL_ARB_texture_barrier;
    }
    public static void nativeColorBarrier(){
        if(org.lwjgl.opengl.GL.getCapabilities().OpenGL45)org.lwjgl.opengl.GL45.glTextureBarrier();
        else org.lwjgl.opengl.ARBTextureBarrier.glTextureBarrier();
    }
}
