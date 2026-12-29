package top.ceroxe.luminaengine.bridge;

import com.mojang.blaze3d.platform.NativeImage;

/** Stable bridge interface; mixin implementation classes are never application types. */
public interface SpritePixels {
    NativeImage luminaengine$image();
    void luminaengine$animation(SpriteAnimation animation);
    SpriteAnimation luminaengine$animation();
    long luminaengine$revision();
    boolean luminaengine$writeRgba(int width,int height,boolean rgb,byte[] destination);
    int luminaengine$currentFrameIndex();
    int luminaengine$frameColumns();
}
