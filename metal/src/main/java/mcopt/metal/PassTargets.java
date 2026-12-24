package mcopt.metal;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.List;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

/** The attachments one Metal render encoder draws to: a whole pass, or one subpass of it. */
record PassTargets(List<@Nullable Target> colors, @Nullable Target depth) {
	/** clearDepth is NaN for no clear; load false means the old contents may be dropped, store false that the new ones may be. */
	record Target(GpuTextureView view, @Nullable Vector4fc clearColor, double clearDepth, boolean load, boolean store) {
	}
}
