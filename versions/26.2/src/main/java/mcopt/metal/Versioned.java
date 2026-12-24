package mcopt.metal;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import org.jspecify.annotations.Nullable;
import org.lwjgl.glfw.GLFWNativeCocoa;

final class Versioned {
	private Versioned() {
	}

	static @Nullable MetalEncoder encoder() {
		return MetalBackend.encoder;
	}

	static boolean metalActive() {
		return MetalBackend.isActive();
	}

	static TextureTarget target(String label, RenderTarget like) {
		return new TextureTarget(label, like.width, like.height, true, like.getColorTexture().getFormat());
	}

	static RenderPass.RenderArea renderArea(RenderPassDescriptor descriptor) {
		return descriptor.renderArea;
	}

	static PassTargets targets(RenderPassDescriptor descriptor, int subpass) {
		java.util.List<PassTargets.@Nullable Target> colors = new java.util.ArrayList<>();
		for (var c : descriptor.colorAttachments()) colors.add(c == null ? null : new PassTargets.Target(c.textureView(), c.clearValue().orElse(null), Double.NaN, true, true));
		var depth = descriptor.depthAttachment();
		return new PassTargets(colors, depth == null ? null : new PassTargets.Target(depth.textureView(), null, depth.clearValue().orElse(Double.NaN), true, true));
	}

	static long createView(long window) {
		return Native.layerAttach(GLFWNativeCocoa.glfwGetCocoaWindow(window));
	}

	static long layer(long view) {
		return view;
	}

	static void destroyView(long view) {
		Native.release(view);
	}
}
