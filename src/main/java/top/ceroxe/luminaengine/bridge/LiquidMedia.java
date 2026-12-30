package top.ceroxe.luminaengine.bridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import top.ceroxe.luminaengine.RenderControl;
import top.ceroxe.luminaengine.RenderSettings;
/** Camera medium only. Vanilla keeps its fog and all liquid draws on a missed world frame. */
public final class LiquidMedia {
    private static LiquidOptics.Profile interior;
    public static final net.fabricmc.fabric.api.client.rendering.v1.RenderStateDataKey<Boolean> LAVA_FOG=
            net.fabricmc.fabric.api.client.rendering.v1.RenderStateDataKey.create(()->"Lumina Engine lava environment");
    static float[] cameraExtinction(net.minecraft.client.renderer.fog.FogData fog,boolean integrated){
        if(interior==null||integrated&&!interior.emissive())return new float[4];
        var a=interior.medium().absorption();
        boolean lavaFog=Boolean.TRUE.equals(fog.getData(LAVA_FOG));
        float density=lavaFog?Math.clamp((interior.emissive()?1:96)/Math.max(1f,fog.environmentalEnd),.025f,4f):1f;
        float k=density/1.2f;
        return new float[]{a.red()*k,a.green()*k,a.blue()*k,lavaFog?1:0};
    }
    private LiquidMedia(){}
    public static boolean enabled() {
        return RenderSettings.LIQUID_MEDIA.enabled() && !RenderControl.disabled() && top.ceroxe.luminaengine.shaders.AsyncGlPrograms.ready();
    }
    public static boolean dielectricSurfaceEnabled() {
        return enabled() && RenderSettings.LIQUID_SURFACE.enabled();
    }
    public static boolean tracesWater(){
        return WaterMediumGeometry.ENABLED && tracesLiquid();
    }
    public static boolean tracesLiquid(){return RenderSettings.LIQUID_MEDIA.enabled() && RenderSettings.DIELECTRIC_RADIANCE.enabled();}
    public static boolean submerged(){return interior!=null;}
    public static String profile(){return interior==null?"air":interior.emissive()?"lava":"registered-fluid";}
    public static void begin(CameraRenderState current){
        interior=null;
        var world=Minecraft.getInstance().level;
        if(world!=null&&enabled()){
            var pos=BlockPos.containing(current.pos);var f=world.getFluidState(pos);
            if(!f.isEmpty()&&current.pos.y<pos.getY()+f.getHeight(world,pos))interior=LiquidOptics.profile(f);
        }
    }
    public static void close(){interior=null;}
}
