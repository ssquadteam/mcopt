package mcopt.metal;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import org.jspecify.annotations.Nullable;
import org.lwjgl.sdl.SDLMetal;

final class Versioned {
	private Versioned() {
	}

	static @Nullable MetalEncoder encoder() {
		return RenderSystem.getDevice().createCommandEncoder() instanceof FrontendCommandEncoder frontend && frontend.backend() instanceof MetalEncoder encoder ? encoder : null;
	}

	static boolean metalActive() {
		return encoder() != null;
	}

	static TextureTarget target(String label, RenderTarget like) {
		return new TextureTarget(label, like.width, like.height, like.getColorTexture().getFormat(), like.getDepthTexture().getFormat());
	}

	static RenderPass.RenderArea renderArea(RenderPassDescriptor descriptor) {
		return descriptor.renderArea();
	}

	static PassTargets targets(RenderPassDescriptor descriptor, int subpass) {
		RenderPassLayout.Subpass s = descriptor.layout().subpass(subpass);
		java.util.List<RenderPassDescriptor.Attachment> all = descriptor.attachments();
		java.util.List<PassTargets.@Nullable Target> colors = new java.util.ArrayList<>(s.colorAttachments().size());
		for (int i = 0; i < s.colorAttachments().size(); i++) {
			int a = s.colorAttachments().getByte(i);
			colors.add(a < 0 ? null : target(all.get(a)));
		}
		int depth = s.depthStencilAttachment();
		return new PassTargets(colors, depth < 0 ? null : target(all.get(depth)));
	}

	private static PassTargets.Target target(RenderPassDescriptor.Attachment a) {
		RenderPassDescriptor.Attachment.@Nullable ClearValue clear = a.clearValue();
		return new PassTargets.Target(a.textureView(), clear == null ? null : clear.color(), clear == null ? Double.NaN : clear.depth(), a.load(), a.store());
	}

	static long createView(long window) {
		return SDLMetal.SDL_Metal_CreateView(window);
	}

	static long layer(long view) {
		return SDLMetal.SDL_Metal_GetLayer(view);
	}

	static void destroyView(long view) {
		SDLMetal.SDL_Metal_DestroyView(view);
	}
}
