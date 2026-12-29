package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.opengl.GlSurface;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTextureView;
import com.mojang.blaze3d.systems.CommandEncoderBackend;
import com.mojang.blaze3d.systems.GpuSurface;
import com.mojang.blaze3d.textures.GpuTextureView;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.FrameDeliveryProbe;
import top.ceroxe.luminaengine.bridge.FrameGenerationInputs;
import top.ceroxe.luminaengine.diagnostics.StageTiming;

@Mixin(GlSurface.class)
abstract class FrameDeliveryMixin {
    @Shadow @Final private long windowHandle;
    @Shadow private int swapchainWidth;
    @Shadow private int swapchainHeight;
    @Shadow public abstract void blitFromTexture(CommandEncoderBackend encoder, GpuTextureView color);

    @Unique private FrameDeliveryProbe luminaengine$delivery;
    @Unique private GlTextureView luminaengine$color;
    @Unique private CommandEncoderBackend luminaengine$encoder;
    @Unique private boolean luminaengine$vsync;
    @Unique private boolean luminaengine$sizeMismatch;
    @Unique private StageTiming.Span luminaengine$swap;

    @Inject(method = "configure", at = @At("RETURN"))
    private void capturePresentMode(GpuSurface.Configuration configuration, CallbackInfo ci) {
        luminaengine$vsync = configuration.presentMode() == GpuSurface.PresentMode.FIFO;
    }

    @Inject(method = "blitFromTexture", at = @At("HEAD"), cancellable = true)
    private void stageFinalColor(CommandEncoderBackend encoder, GpuTextureView color, CallbackInfo ci) {
        top.ceroxe.luminaengine.bridge.WorldFrameCapture.display(color);
        luminaengine$color = null;
        luminaengine$encoder = null;
        if (!FrameDeliveryProbe.available()) return;
        luminaengine$sizeMismatch = swapchainWidth != color.getWidth(0) || swapchainHeight != color.getHeight(0);
        if (luminaengine$delivery == null) return;
        if (luminaengine$delivery.canPresent(swapchainWidth, swapchainHeight)
                && color instanceof GlTextureView gl && color.baseMipLevel() == 0
                && !luminaengine$sizeMismatch) {
            luminaengine$color = gl;
            luminaengine$encoder = encoder;
            ci.cancel();
        }
    }

    @Inject(method = "present", at = @At("HEAD"), cancellable = true)
    private void deliverFinalColor(CallbackInfo ci) {
        GlTextureView color = luminaengine$color;
        CommandEncoderBackend encoder = luminaengine$encoder;
        luminaengine$color = null;
        luminaengine$encoder = null;
        if (color == null) {
            if(StageTiming.ENABLED)luminaengine$swap=StageTiming.render("display.vanillaSwap");
            return;
        }
        GlStateManager._disableScissorTest();
        if (FrameDeliveryProbe.available() && luminaengine$delivery.present(color.glId(), swapchainWidth, swapchainHeight, luminaengine$vsync)) {
            try(var timing=StageTiming.render("diagnostic.pollGl")){StageTiming.afterFrame();}
            ci.cancel();
        }
        else {
            try(var timing=StageTiming.gl("display.fallbackBlit")){blitFromTexture(encoder, color);}
            if(StageTiming.ENABLED)luminaengine$swap=StageTiming.render("display.fallbackSwap");
        }
    }

    @Inject(method = "present", at = @At("RETURN"))
    private void afterVanillaSwap(CallbackInfo ci) {
        if(luminaengine$swap!=null){luminaengine$swap.close();luminaengine$swap=null;}
        try(var timing=StageTiming.render("diagnostic.pollGl")){StageTiming.afterFrame();}
        if (!FrameDeliveryProbe.available()) {
            if (luminaengine$delivery != null) luminaengine$delivery.pauseAfterOpenGlPresent();
            return;
        }
        if (swapchainWidth <= 0 || swapchainHeight <= 0) return;
        if (luminaengine$delivery == null) luminaengine$delivery = new FrameDeliveryProbe();
        boolean sizeMismatch = luminaengine$sizeMismatch;
        luminaengine$sizeMismatch = false;
        luminaengine$delivery.afterOpenGlPresent(GLFWNativeWin32.glfwGetWin32Window(windowHandle),
                swapchainWidth, swapchainHeight, sizeMismatch);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void closeDelivery(CallbackInfo ci) {
        StageTiming.closeGl();
        if (luminaengine$delivery != null) luminaengine$delivery.close();
        FrameGenerationInputs.release();
    }
}
