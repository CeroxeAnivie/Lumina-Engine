package top.ceroxe.luminaengine.renderer;

import java.util.List;
import org.junit.jupiter.api.Test;
import top.ceroxe.luminaengine.bridge.OpticalMediumMesh;
import top.ceroxe.luminaengine.bridge.TerrainFrame;
import top.ceroxe.rt.renderer.api.EnvironmentState;
import top.ceroxe.rt.renderer.api.Medium;
import top.ceroxe.rt.renderer.api.NativeLightingPlan;

import static org.junit.jupiter.api.Assertions.*;
import static top.ceroxe.rt.renderer.api.NativeLightingPlan.Encoding.HDR_FLOAT16;
import static top.ceroxe.rt.renderer.api.NativeLightingPlan.Signal.DIELECTRIC_RADIANCE;
import static top.ceroxe.rt.renderer.api.NativeLightingPlan.Signal.DIELECTRIC_REFINEMENT;
import static top.ceroxe.rt.renderer.api.NativeLightingPlan.Signal.DIRECT_GAIN;
import static top.ceroxe.rt.renderer.api.NativeLightingPlan.Signal.INDIRECT_DIFFUSE;
import static top.ceroxe.rt.renderer.api.NativeLightingPlan.Signal.NORMAL_DISTANCE;

class OpticalDiffusePlanTest {
    @Test void worldPlanKeepsGeometryAndHdrForAllDisplayGrids() {
        for (int width : new int[]{2560,1280,854,640,37}) {
            var plan=TerrainRenderer.worldPlan(width,747,EnvironmentState.neutral(),null,0,0,false,false,false);
            assertEquals(width,plan.width());
            assertEquals(747,plan.height());
            assertEquals(HDR_FLOAT16,plan.encoding());
            assertEquals(java.util.Set.of(DIRECT_GAIN,NORMAL_DISTANCE),plan.signals());
            assertEquals(0,plan.giSamples());
            assertEquals(0,plan.giStrength());
        }
    }

    @Test void optionalBounceUsesOneMaterialIndependentSignal() {
        for(boolean optical:new boolean[]{false,true}) {
            var plan=TerrainRenderer.worldPlan(33,25,EnvironmentState.neutral(),null,0,2,optical,false,false);
            assertEquals(2,plan.giSamples());assertTrue(plan.giStrength()>0);
            assertEquals(NativeLightingPlan.DiffuseOutput.MATERIAL_INDEPENDENT,plan.diffuseOutput());
            assertEquals(java.util.Set.of(DIRECT_GAIN,INDIRECT_DIFFUSE,NORMAL_DISTANCE),plan.signals());
        }
    }

    @Test void opticalTransmissionAndSpecularAreIndependentWithoutGlRefinementPlanes() {
        var moon=new NativeLightingPlan.Directional(0,1,0,1,1,1,1);
        for(int mask=0;mask<8;mask++)for(int width:new int[]{2560,854}) {
            boolean diffuse=(mask&1)!=0,dielectric=(mask&2)!=0,specular=(mask&4)!=0;
            var plan=TerrainRenderer.worldPlan(width,747,EnvironmentState.neutral(),moon,0,0,diffuse,dielectric,specular);
            assertEquals(diffuse,plan.signals().contains(INDIRECT_DIFFUSE));
            assertEquals(dielectric,plan.signals().contains(DIELECTRIC_RADIANCE));
            assertEquals(specular,plan.signals().contains(NativeLightingPlan.Signal.DIRECTIONAL_SPECULAR));
            assertFalse(plan.signals().contains(DIELECTRIC_REFINEMENT));
            assertFalse(plan.signals().contains(NativeLightingPlan.Signal.DIRECT_SHADOW_CONTOURS));
            assertFalse(plan.signals().contains(NativeLightingPlan.Signal.DIRECT_GAIN_REFINEMENT));
            assertEquals(0,plan.giSamples());
        }
    }

    @Test void refinementRequiresAJobThatFitsTheAtlasAndViewportBudgets() {
        assertTrue(ShadowSampling.canRefineDielectric(854,498,2560,1494));
        assertTrue(ShadowSampling.canRefineDielectric(640,374,2560,1494));
        assertTrue(ShadowSampling.canRefineDielectric(2560,747,2560,1494));
        assertFalse(ShadowSampling.canRefineDielectric(639,374,2560,1494));
        assertFalse(ShadowSampling.canRefineDielectric(600,747,599,1494));
        assertFalse(ShadowSampling.canRefineDielectric(1,1,2,2));
        assertFalse(ShadowSampling.canRefineDielectric(4,4,8,8));
        assertTrue(ShadowSampling.canRefineDielectric(8,8,16,16));
    }

    @Test void explicitTransmissionQualityIsIndependentOfMediumNameAndShadowDivisor() {
        String previous=System.getProperty("luminaengine.pixelAlignedTransmission");
        try {
            System.clearProperty("luminaengine.pixelAlignedTransmission");
            for (String profile : List.of("glass", "stained_glass:cyan"))
                assertFalse(ShadowSampling.pixelAlignedTransmission(optics(profile),true));
            System.setProperty("luminaengine.pixelAlignedTransmission","true");
            assertFalse(ShadowSampling.pixelAlignedTransmission(optics(null),true));
            for (String profile : List.of("glass", "stained_glass:cyan", "water", "pack:custom")) {
                var optics=optics(profile);
                assertTrue(ShadowSampling.pixelAlignedTransmission(optics,true));
                assertFalse(ShadowSampling.pixelAlignedTransmission(optics,false));
                for(int divisor=1;divisor<=5;divisor++) {
                    assertEquals(961,ShadowSampling.extent(961,divisor,true));
                    assertEquals(541,ShadowSampling.extent(541,divisor,true));
                }
            }
        } finally {
            if(previous==null)System.clearProperty("luminaengine.pixelAlignedTransmission");
            else System.setProperty("luminaengine.pixelAlignedTransmission",previous);
        }
    }

    @Test void dryAndWaterOnlyScenesRetainConfiguredShadowGrid() {
        assertFalse(ShadowSampling.pixelAlignedTransmission(optics(null),true));
        assertFalse(ShadowSampling.pixelAlignedTransmission(optics("water"),true));
        assertEquals(321,ShadowSampling.extent(961,3,false));
        assertEquals(181,ShadowSampling.extent(541,3,false));
    }

    @Test void quarterGridRoundsEachAxisUpWithoutLosingOpticalDiffuse() {
        int width=ShadowSampling.extent(2560,4,false),height=ShadowSampling.extent(1494,4,false);
        assertEquals(640,width);
        assertEquals(374,height);
        var plan=TerrainRenderer.worldPlan(width,height,EnvironmentState.neutral(),null,0,0,true,true,false);
        assertTrue(plan.signals().contains(INDIRECT_DIFFUSE));
        assertTrue(plan.signals().contains(NORMAL_DISTANCE));
    }

    private static TerrainFrame.OpticalSections optics(String profile) {
        var sections=profile==null ? List.<TerrainFrame.OpticalSection>of() : List.of(
                new TerrainFrame.OpticalSection(64,0,0,List.of(new OpticalMediumMesh(profile,Medium.vacuum(),
                        new float[]{0,0,0,1,0,0,0,1,0},new int[]{0,1,2}))));
        return new TerrainFrame.OpticalSections(new Object(),1,0,sections,sections,List.of());
    }
}
