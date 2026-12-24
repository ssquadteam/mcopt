package mcopt.metal.iris.mixin;

import mcopt.metal.iris.IrisMetal;
import net.irisshaders.iris.gl.IrisLimits;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 26.4 dropped maxColorAttachments from DeviceLimits, so Iris asks the Vulkan device, which Metal isn't; Apple GPUs take 8. */
@Mixin(value = IrisLimits.class, remap = false)
public abstract class IrisLimitsMixin {
	@Inject(method = "maxColorAttachments", at = @At("HEAD"), cancellable = true)
	private static void mcopt$metal(CallbackInfoReturnable<Integer> cir) {
		if (IrisMetal.active) cir.setReturnValue(8);
	}
}
