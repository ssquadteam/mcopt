package mcopt.metal.iris;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass.RenderArea;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

/** 26.4 builds a pass from a layout of its attachment formats: Iris's passes get one single-subpass layout per format list. */
final class Passes {
	private static final Map<List<GpuFormat>, RenderPassLayout> LAYOUTS = new ConcurrentHashMap<>();

	private Passes() {
	}

	static RenderPassDescriptor descriptor(Supplier<String> label, List<GpuTextureView> colors, @Nullable GpuTextureView depth, @Nullable Vector4fc clear,
		RenderArea area) {
		List<GpuFormat> formats = new ArrayList<>(colors.size() + 1);
		for (GpuTextureView color : colors) formats.add(color.texture().getFormat());
		if (depth != null) formats.add(depth.texture().getFormat());
		RenderPassLayout layout = LAYOUTS.computeIfAbsent(List.copyOf(formats),
			f -> RenderPassLayout.simple("Iris " + f, f.getFirst(), f.subList(1, f.size()).toArray(GpuFormat[]::new)));
		RenderPassDescriptor.Builder builder = RenderPassDescriptor.builder(label, layout);
		for (GpuTextureView color : colors) {
			if (clear != null) builder.withAttachment(color, clear);
			else builder.withAttachment(color);
		}
		if (depth != null) builder.withAttachment(depth);
		return builder.build(area);
	}
}
