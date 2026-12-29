package top.ceroxe.luminaengine.bridge;

import java.util.List;
import org.junit.jupiter.api.Test;
import top.ceroxe.rt.renderer.api.FrameClock;
import top.ceroxe.rt.renderer.api.LightingEvidence;
import top.ceroxe.rt.renderer.api.LightingFrameLease;
import top.ceroxe.rt.renderer.api.NativeLightingPlan;
import static org.junit.jupiter.api.Assertions.*;
import static top.ceroxe.rt.renderer.api.LightingFrameLease.Format.*;
import static top.ceroxe.rt.renderer.api.NativeLightingPlan.Signal.*;

class LightingFrameContractTest {
    private static final int WIDTH=854,HEIGHT=498;
    private static final long PIXELS=(long)WIDTH*HEIGHT;
    private static final LightingFrameLease.Plane DIRECT=new LightingFrameLease.Plane(DIRECT_GAIN,RGBA16_FLOAT,8*PIXELS,101);
    private static final LightingFrameLease.Plane GUIDE=new LightingFrameLease.Plane(NORMAL_DISTANCE,RGBA32_FLOAT,16*PIXELS,102);
    private static final LightingFrameLease.Plane DETAIL=new LightingFrameLease.Plane(DIRECT_GAIN_REFINEMENT,RGBA32_FLOAT,16*PIXELS,103);
    private static final LightingFrameLease.Plane MEDIA=new LightingFrameLease.Plane(DIELECTRIC_RADIANCE,RGBA32_FLOAT,16*PIXELS,104);
    private static final LightingFrameLease.Plane MEDIA_DETAIL=new LightingFrameLease.Plane(DIELECTRIC_REFINEMENT,RGBA32_FLOAT,16*PIXELS,105);
    private static final LightingFrameLease.Plane INDIRECT=new LightingFrameLease.Plane(INDIRECT_DIFFUSE,RGBA16_FLOAT,8*PIXELS,106);

    private static LightingFrameLease.Frame frame(long generation,long sequence,long revision,long attributes,int width,int height,
            long ready,long done,NativeLightingPlan.DiffuseOutput diffuse,LightingFrameLease.Plane... planes){
        return new LightingFrameLease.Frame(generation,sequence,revision,0xfeabcd0987000000L,width,height,
                77,ready,done,attributes,FrameClock.of(-1,0),List.of(planes),NativeLightingPlan.Encoding.HDR_FLOAT16,1,diffuse);
    }
    private static LightingFrameLease.Frame frame(LightingFrameLease.Plane... planes){
        return frame(3,10,9,5,WIDTH,HEIGHT,7,8,NativeLightingPlan.DiffuseOutput.MATERIAL_APPLIED,planes);
    }

    @Test void fullResolutionAndOddAnisotropicGridsShareTopDownPixelCentres(){
        for(var size:new int[][]{{2560,1494},{854,498},{641,373},{1,1}}){
            int w=size[0],h=size[1];
            for(int x:new int[]{0,w/2,w-1})assertEquals(x,LightingEvidence.gridX(LightingEvidence.ndcX(x+.5,w),w),1e-12);
            for(int y:new int[]{0,h/2,h-1})assertEquals(y,LightingEvidence.gridY(LightingEvidence.ndcY(y+.5,h),h),1e-12);
            assertEquals(-1,(int)Math.floor(LightingEvidence.gridX(-1,w)));
            assertEquals(-1,(int)Math.floor(LightingEvidence.gridY(1,h)));
            assertTrue(LightingEvidence.ndcY(.5,h)>=LightingEvidence.ndcY(h-.5,h));
        }
    }

    @Test void matchesPublishAndLayoutOwnershipIndependently(){
        var original=frame(DIRECT,GUIDE,DETAIL);
        assertEquals((1<<DIRECT_GAIN.ordinal())|(1<<NORMAL_DISTANCE.ordinal())|(1<<DIRECT_GAIN_REFINEMENT.ordinal()),
                LightingFrameCopy.validateLayout(original));
        var replaced=frame(4,10,9,5,WIDTH,HEIGHT,9,10,NativeLightingPlan.DiffuseOutput.MATERIAL_APPLIED,DIRECT,GUIDE,DETAIL);
        assertTrue(replaced.matchesContent(9,5,WIDTH,HEIGHT));
        assertFalse(replaced.samePublication(original),"Reallocation cannot validate stale texture views");
        var otherScene=frame(3,11,10,6,WIDTH,HEIGHT,9,10,NativeLightingPlan.DiffuseOutput.MATERIAL_APPLIED,DIRECT,GUIDE,DETAIL);
        assertFalse(otherScene.matchesContent(9,5,WIDTH,HEIGHT));
        assertFalse(otherScene.samePublication(original),"Fence reuse does not restore old geometry or light evidence");
    }

    @Test void validatesIndependentOptionalSignalsBeforeAnyGpuImport(){
        assertDoesNotThrow(()->LightingFrameCopy.validateLayout(frame(DIRECT,GUIDE,DETAIL,MEDIA,MEDIA_DETAIL)));
        assertDoesNotThrow(()->LightingFrameCopy.validateLayout(frame(3,10,9,5,WIDTH,HEIGHT,7,8,
                NativeLightingPlan.DiffuseOutput.MATERIAL_INDEPENDENT,DIRECT,GUIDE,INDIRECT)));
        for(var planes:List.of(new LightingFrameLease.Plane[]{DIRECT,DIRECT},new LightingFrameLease.Plane[]{DIRECT,DETAIL},
                new LightingFrameLease.Plane[]{DIRECT,MEDIA_DETAIL},new LightingFrameLease.Plane[]{DIRECT,GUIDE,INDIRECT},
                new LightingFrameLease.Plane[]{DIRECT,new LightingFrameLease.Plane(NORMAL_DISTANCE,RGBA16_FLOAT,16*PIXELS,109)},
                new LightingFrameLease.Plane[]{DIRECT,new LightingFrameLease.Plane(NORMAL_DISTANCE,RGBA32_FLOAT,16*PIXELS-1,109)}))
            assertThrows(IllegalArgumentException.class,()->LightingFrameCopy.validateLayout(frame(planes)));
        assertThrows(IllegalArgumentException.class,()->LightingFrameCopy.validateLayout(frame(3,10,9,5,WIDTH,HEIGHT,7,10,
                NativeLightingPlan.DiffuseOutput.MATERIAL_APPLIED,DIRECT)));
        assertThrows(IllegalArgumentException.class,()->LightingFrameCopy.validateLayout(frame(3,10,9,5,16385,1,7,8,
                NativeLightingPlan.DiffuseOutput.MATERIAL_APPLIED,DIRECT)));
    }
}
