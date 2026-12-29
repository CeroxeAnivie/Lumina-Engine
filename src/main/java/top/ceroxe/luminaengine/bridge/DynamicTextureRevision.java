package top.ceroxe.luminaengine.bridge;

import com.mojang.blaze3d.textures.GpuTexture;

/** Only feature textures requested by the native scene retain an upload snapshot. */
public interface DynamicTextureRevision {
    record Upload(GpuTexture texture,long revision,int width,int height,byte[] rgba) {}
    long luminaengine$revision();
    Upload luminaengine$watchUpload();
    void luminaengine$stopWatchingUpload();
}
