package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.LiquidOptics;
import top.ceroxe.luminaengine.bridge.TerrainSurfaceFlags;
import top.ceroxe.luminaengine.bridge.WaterMediumGeometry;

@Mixin(FluidRenderer.class)
abstract class FluidBoundaryMixin {
    @Unique private boolean luminaengine$rasterOnly;
    @Unique private boolean luminaengine$boundary;
    @Unique private boolean luminaengine$emissive;

    @Inject(method="tesselate",at=@At("HEAD"))
    private void fluid(BlockAndTintGetter level,BlockPos pos,FluidRenderer.Output output,BlockState block,FluidState fluid,CallbackInfo ci){
        luminaengine$rasterOnly=fluid.is(FluidTags.WATER);
        var profile=luminaengine$rasterOnly?null:LiquidOptics.profile(fluid);
        luminaengine$emissive=profile!=null&&profile.emissive();
        boolean registered=profile!=null&&!profile.emissive();
        luminaengine$boundary=(WaterMediumGeometry.ENABLED&&luminaengine$rasterOnly)||registered;
        luminaengine$rasterOnly|=registered;
        if(luminaengine$boundary){
            if(registered)WaterMediumGeometry.registeredCell(profile,pos,fluid.getHeight(level,pos));
            else WaterMediumGeometry.waterCell(pos.getX()&15,pos.getY()&15,pos.getZ()&15,fluid.getHeight(level,pos));
            WaterMediumGeometry.captureContinuations(level,pos);
        }
    }
    // Capture the joined height locals before vanilla subtracts polygon offsets. The slot order
    // is NE, NW, SE, SW in 26.2; the unit-top triangulation uses NW, SW, SE, NE.
    @Inject(method="tesselate",at=@At(value="INVOKE",target="Lnet/minecraft/core/BlockPos;getX()I",ordinal=0))
    private void waterTopHeights(BlockAndTintGetter level,BlockPos pos,FluidRenderer.Output output,BlockState block,
            FluidState fluid,CallbackInfo ci,@Local(index=29) float ne,@Local(index=30) float nw,
            @Local(index=31) float se,@Local(index=32) float sw){
        if(luminaengine$boundary)
            WaterMediumGeometry.cornerHeights(pos.getX()&15,pos.getY()&15,pos.getZ()&15,nw,sw,se,ne);
    }
    // Tag the vanilla geometry before its vertices are written, including any reverse face.
    @Inject(method="addFace",at=@At("HEAD"))
    private void boundary(VertexConsumer builder,float x0,float y0,float z0,float u0,float v0,
            float x1,float y1,float z1,float u1,float v1,float x2,float y2,float z2,float u2,float v2,
            float x3,float y3,float z3,float u3,float v3,int color,int light,boolean back,CallbackInfo ci){
        if(luminaengine$rasterOnly){
            if(luminaengine$boundary) WaterMediumGeometry.rasterFace(x0,z0,x1,z1,x2,z2);
            if(builder instanceof BufferBuilder buffer)
                ((TerrainSurfaceFlags.Writer)buffer).luminaengine$rasterOnlyQuads(((BufferBuilderAccess)buffer).luminaengine$vertices()/4,back?2:1);
        }else if(luminaengine$emissive&&builder instanceof BufferBuilder buffer){
            ((TerrainSurfaceFlags.Writer)buffer).luminaengine$emissiveVertices(((BufferBuilderAccess)buffer).luminaengine$vertices(),back?8:4);
        }
    }
}
