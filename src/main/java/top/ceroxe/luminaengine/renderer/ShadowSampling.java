package top.ceroxe.luminaengine.renderer;

import top.ceroxe.luminaengine.RenderSettings;
import top.ceroxe.luminaengine.bridge.TerrainFrame;

/** Sizes the shared RT lighting grid; raster color, depth and output stay native. */
public final class ShadowSampling {
    private static final int NATIVE_MAX_EXTENT=16384;
    private static final int REFINEMENT_MAX_AXIS_STRIDE=4;
    private ShadowSampling() {}
    public static int extent(int nativeExtent) {
        return extent(nativeExtent,RenderSettings.SHADOW_SCALE.value(),false);
    }

    static int extent(int nativeExtent,int divisor,boolean pixelAlignedTransmission) {
        if (nativeExtent<=0||divisor<=0) throw new IllegalArgumentException("Invalid viewport or sampling divisor");
        return pixelAlignedTransmission ? nativeExtent : 1 + (nativeExtent - 1) / divisor;
    }

    /** The early lease requires the same plane mask as the actual native packet. */
    static boolean canRefineDielectric(int width,int height,int viewportWidth,int viewportHeight) {
        if(!canRefineDirect(width,height,viewportWidth,viewportHeight))return false;
        long rays=(long)Math.ceilDiv(viewportWidth,width)*Math.ceilDiv(viewportHeight,height);
        return (long)viewportWidth*viewportHeight>=32*rays;
    }

    static boolean canRefineDirect(int width,int height,int viewportWidth,int viewportHeight) {
        if(width<=0||height<=0||viewportWidth<width||viewportHeight<height
                ||viewportWidth>NATIVE_MAX_EXTENT||viewportHeight>NATIVE_MAX_EXTENT
                ||viewportWidth>(long)REFINEMENT_MAX_AXIS_STRIDE*width||viewportHeight>(long)REFINEMENT_MAX_AXIS_STRIDE*height
                ||(viewportWidth==width&&viewportHeight==height))return false;
        long rays=(long)Math.ceilDiv(viewportWidth,width)*Math.ceilDiv(viewportHeight,height);
        long texels=(long)width*height;
        return texels-(texels+3)/4>=rays;
    }

    static boolean pixelAlignedTransmission(TerrainFrame.OpticalSections optics,boolean indirectDiffuse) {
        // Explicit full-raster transmission applies to the shared grid, regardless
        // of how a resident medium was named or whether it is directly visible.
        if (!indirectDiffuse || !RenderSettings.PIXEL_TRANSMISSION.enabled()) return false;
        for (var section : optics.resident()) if (!section.media().isEmpty()) return true;
        return false;
    }

}
