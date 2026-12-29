package top.ceroxe.luminaengine.bridge;

import com.mojang.blaze3d.textures.GpuTexture;

/** Level-zero write provenance for Minecraft's managed GL command encoder. */
public interface GpuTextureContent {
    long luminaengine$contentRevision();
    void luminaengine$written();

    static void written(GpuTexture texture){
        if(texture instanceof GpuTextureContent content)content.luminaengine$written();
    }
}
