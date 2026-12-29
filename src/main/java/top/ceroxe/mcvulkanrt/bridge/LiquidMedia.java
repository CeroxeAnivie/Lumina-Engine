package top.ceroxe.mcvulkanrt.bridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import top.ceroxe.mcvulkanrt.RenderControl;
import top.ceroxe.mcvulkanrt.RenderSettings;
/** Camera medium only. Vanilla keeps its fog and all liquid draws on a missed world frame. */
public final class LiquidMedia {
    private static LiquidOptics.Profile interior;
    private LiquidMedia(){}
    public static boolean enabled() {
        return RenderSettings.LIQUID_MEDIA.enabled() && !RenderControl.disabled() && top.ceroxe.mcvulkanrt.shaders.AsyncGlPrograms.ready();
    }
    public static boolean dielectricSurfaceEnabled() {
        return enabled() && RenderSettings.LIQUID_SURFACE.enabled();
    }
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
