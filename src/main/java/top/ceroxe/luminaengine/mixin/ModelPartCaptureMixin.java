package top.ceroxe.luminaengine.mixin;

import java.util.List;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.model.geom.ModelPart;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import org.spongepowered.asm.mixin.*;
import top.ceroxe.luminaengine.bridge.*;

@Mixin(ModelPart.class)
abstract class ModelPartCaptureMixin implements ModelPartGeometry.BakedPart {
    @Shadow @Final private List<ModelPart.Cube> cubes;
    @Unique private ModelPartGeometry.BakedVariants luminaengine$variants;

    @Override public ModelPartGeometry.BakedVariants luminaengine$bakedVariants(){
        if(luminaengine$variants==null)luminaengine$variants=new ModelPartGeometry.BakedVariants();
        return luminaengine$variants;
    }
    @WrapMethod(method="compile")
    private void capture(PoseStack.Pose pose,VertexConsumer consumer,int light,int overlay,int color,Operation<Void> original){
        boolean rigid=ModelPartGeometry.capture(this,cubes,pose,color);
        if(rigid&&ModelPartGeometry.shadowOutput(consumer))return;
        if(rigid)RigidFeatureCapture.beginRigid();
        try{original.call(pose,consumer,light,overlay,color);}
        finally{if(rigid)RigidFeatureCapture.endRigid();}
    }
}
