package mcopt.metal;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.pipeline.BindGroupLayout;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.PolygonMode;
import com.mojang.blaze3d.preprocessor.GlslPreprocessor;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.blaze3d.vulkan.VulkanBindGroupLayout;
import com.mojang.blaze3d.vulkan.glsl.GlslCompiler;
import com.mojang.blaze3d.vulkan.glsl.IntermediaryShaderModule;
import com.mojang.blaze3d.vulkan.glsl.ShaderCompileException;
import com.mojang.blaze3d.vulkan.glsl.SpvSampler;
import com.mojang.blaze3d.vulkan.glsl.SpvUniformBuffer;
import com.mojang.blaze3d.vulkan.glsl.SpvVariable;
import com.mojang.logging.LogUtils;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;

final class MetalPipeline implements CompiledRenderPipeline {
	private static final Logger LOGGER = LogUtils.getLogger();
	private static final ThreadLocal<GlslCompiler> GLSL = ThreadLocal.withInitial(GlslCompiler::new);
	private static final List<String> TERRAIN_SLOTS = List.of("u_Globals", "u_SectionTimeInfo", "u_LightTex", "u_BlockTex");

	final long withDepth;
	private long withoutDepth;
	private long depthStateWithoutDepth;
	private Pipelines.@Nullable Deferred noDepth;
	final long depthState;
	final List<MetalUniform> slots;
	final List<BindGroupLayout.UniformDescription> uniforms;
	final long pulled;
	final int depthCompare;
	final Map<String, Integer> slotIndex = new HashMap<>();
	final Map<String, String> aliases;
	final boolean cull;
	final boolean wireframe;
	final float depthBiasConstant;
	final float depthBiasSlope;
	final int primitive;
	final String name;
	final PipelineInfo info;
	private final MetalEncoder encoder;
	private boolean closed;

	private MetalPipeline(MetalEncoder encoder, RenderPipeline pipeline, long withDepth, long withoutDepth, long pulled, long depthState, int depthCompare, List<MetalUniform> slots, Map<String, String> aliases) {
		this.encoder = encoder;
		this.aliases = aliases;
		this.withDepth = withDepth;
		this.withoutDepth = withoutDepth;
		this.pulled = pulled;
		this.depthState = depthState;
		this.depthStateWithoutDepth = withoutDepth != 0 ? depthState : 0;
		this.depthCompare = depthCompare;
		this.slots = slots;
		this.uniforms = slots.stream().map(u -> new BindGroupLayout.UniformDescription(u.name(), u.format())).toList();
		for (int i = 0; i < slots.size(); i++) this.slotIndex.put(slots.get(i).name(), i);
		this.name = pipeline.getLocation().toString();
		this.cull = pipeline.isCull();
		this.wireframe = pipeline.getPolygonMode() == PolygonMode.WIREFRAME;
		DepthStencilState depth = pipeline.getDepthStencilState();
		this.depthBiasConstant = depth != null ? depth.depthBiasConstant() : 0;
		this.depthBiasSlope = depth != null ? depth.depthBiasScaleFactor() : 0;
		this.primitive = MetalConst.primitive(pipeline.getPrimitiveTopology());
		this.info = info(pipeline, depthCompare, slots);
	}

	private static PipelineInfo info(RenderPipeline pipeline, int depthCompare, List<MetalUniform> slots) {
		List<PipelineInfo.Attrib> attribs = new ArrayList<>();
		int location = 0;
		VertexFormat[] buffers = pipeline.getVertexFormatBindings();
		for (int i = 0; i < buffers.length; i++) {
			if (buffers[i] == null) continue;
			for (VertexFormatElement element : buffers[i].getElements()) {
				attribs.add(new PipelineInfo.Attrib(element.name(), location++, i, element.offset(), element.format().name(), buffers[i].getVertexSize(), buffers[i].getStepRate()));
			}
		}
		DepthStencilState depth = pipeline.getDepthStencilState();
		ColorTargetState[] targets = pipeline.getColorTargetStates();
		ColorTargetState target = targets.length == 0 ? null : targets[0];
		int[] blend = null;
		int mask = 15;
		if (target != null) {
			mask = (target.writeRed() ? 8 : 0) | (target.writeGreen() ? 4 : 0) | (target.writeBlue() ? 2 : 0) | (target.writeAlpha() ? 1 : 0);
			if (target.blendFunction().isPresent()) {
				var b = target.blendFunction().get();
				blend = new int[] {MetalConst.blendFactor(b.color().sourceFactor()), MetalConst.blendFactor(b.color().destFactor()), MetalConst.blendOp(b.color().op()),
					MetalConst.blendFactor(b.alpha().sourceFactor()), MetalConst.blendFactor(b.alpha().destFactor()), MetalConst.blendOp(b.alpha().op())};
			}
		}
		return new PipelineInfo(pipeline.getLocation().toString(), attribs, slots.stream().map(MetalUniform::name).toList(),
			MetalConst.topologyClass(pipeline.getPrimitiveTopology()), MetalConst.primitive(pipeline.getPrimitiveTopology()), pipeline.isCull(),
			pipeline.getPolygonMode() == PolygonMode.WIREFRAME, depth != null, depthCompare, depth != null && depth.writeDepth(),
			depth != null ? depth.depthBiasConstant() : 0, depth != null ? depth.depthBiasScaleFactor() : 0, blend, mask);
	}

	@Override
	public boolean isValid() {
		return this.withDepth != 0;
	}

	static MetalPipeline invalid(MetalEncoder encoder, RenderPipeline pipeline) {
		return new MetalPipeline(encoder, pipeline, 0, 0, 0, 0, 7, List.of(), Map.of());
	}

	/** Thread-safe: precompiles may run on worker threads (-Dmcopt.render.asyncPipelines), each with its own GLSL compiler. */
	static MetalPipeline compile(MetalEncoder encoder, RenderPipeline pipeline, ShaderSource source) {
		IntermediaryShaderModule vertex = null, fragment = null;
		try {
			vertex = module(source, pipeline, pipeline.getVertexShader(), ShaderType.VERTEX);
			fragment = module(source, pipeline, pipeline.getFragmentShader(), ShaderType.FRAGMENT);
			List<MetalUniform> slots = new ArrayList<>();
			Map<String, String> aliases = new HashMap<>();
			addSlots(slots, aliases, vertex, pipeline);
			addSlots(slots, aliases, fragment, pipeline);
			String name = pipeline.getLocation().toString();
			if (Pipelines.builtinTerrain(name)) slots.sort(java.util.Comparator.comparingInt(u -> TERRAIN_SLOTS.indexOf(u.name())));
			List<VulkanBindGroupLayout.Entry> entries = new ArrayList<>();
			for (MetalUniform s : slots) {
				VulkanBindGroupLayout.VulkanBindGroupEntryType type = switch (s.kind()) {
					case UNIFORM_BUFFER -> VulkanBindGroupLayout.VulkanBindGroupEntryType.UNIFORM_BUFFER;
					case SAMPLED_IMAGE -> VulkanBindGroupLayout.VulkanBindGroupEntryType.SAMPLED_IMAGE;
					case TEXEL_BUFFER -> VulkanBindGroupLayout.VulkanBindGroupEntryType.TEXEL_BUFFER;
					case INPUT_ATTACHMENT -> throw new IllegalStateException("no input attachments before 26.4");
				};
				entries.add(new VulkanBindGroupLayout.Entry(type, s.name(), s.format()));
			}
			List<String> inputs = new ArrayList<>();
			for (VertexFormat format : pipeline.getVertexFormatBindings()) {
				if (format != null) for (VertexFormatElement element : format.getElements()) inputs.add(element.name());
			}
			List<String> outputs = new ArrayList<>();
			for (SpvVariable output : vertex.outputs()) outputs.add(output.name());
			vertex.rebind(inputs, entries);
			fragment.rebind(outputs, entries);
			DepthStencilState depth = pipeline.getDepthStencilState();
			Pipelines.Handles h = Pipelines.build(encoder, name, vertex.spirv(), fragment.spirv(), slots.size(), (stack, hasDepth, vertexInput) -> describe(stack, pipeline, hasDepth, vertexInput),
				depth != null, depth == null ? 7 : MetalConst.compare(depth.depthTest()), depth != null && depth.writeDepth(), MetalConst.primitive(pipeline.getPrimitiveTopology()) == 0);
			MetalPipeline compiled = new MetalPipeline(encoder, pipeline, h.withDepth(), h.withoutDepth(), h.pulled(), h.depthState(), h.depthCompare(), slots, aliases);
			compiled.noDepth = h.noDepth();
			return compiled;
		} catch (ShaderCompileException | IllegalStateException e) {
			LOGGER.error("Couldn't compile pipeline {}: {}", pipeline.getLocation(), e.getMessage());
			return invalid(encoder, pipeline);
		} finally {
			if (vertex != null) vertex.close();
			if (fragment != null) fragment.close();
		}
	}

	private static IntermediaryShaderModule module(ShaderSource source, RenderPipeline pipeline, Identifier id, ShaderType type) throws ShaderCompileException {
		String key = type + " " + id;
		String text = source.get(id, type);
		if (text == null) text = injectedSource(id, type);
		if (text == null) text = KNOWN_SOURCES.get(key);
		if (text == null) throw new ShaderCompileException("Couldn't find source for " + type + " shader " + id);
		KNOWN_SOURCES.put(key, text);
		return GLSL.get().createIntermediary(id.toDebugFileName(), GlslPreprocessor.injectDefines(text, pipeline.getShaderDefines()), type);
	}

	private static final Map<String, String> KNOWN_SOURCES = new java.util.concurrent.ConcurrentHashMap<>();
	private static @Nullable List<ShaderSource> injected;

	private static synchronized List<ShaderSource> injectedSources() {
		if (injected == null) {
			injected = new ArrayList<>();
			for (String name : List.of("com.mojang.blaze3d.vulkan.VulkanDevice", "com.mojang.blaze3d.opengl.GlDevice")) {
				try {
					for (Field field : Class.forName(name).getDeclaredFields()) {
						if (!Modifier.isStatic(field.getModifiers()) || !ShaderSource.class.isAssignableFrom(field.getType())) continue;
						field.setAccessible(true);
						if (field.get(null) instanceof ShaderSource shaderSource) injected.add(shaderSource);
					}
				} catch (ReflectiveOperationException | RuntimeException e) {
					LOGGER.warn("Couldn't read shader sources from {}: {}", name, e.toString());
				}
			}
		}
		return injected;
	}

	private static @Nullable String injectedSource(Identifier id, ShaderType type) {
		for (ShaderSource shaderSource : injectedSources()) {
			try {
				String text = shaderSource.get(id, type);
				if (text != null) return text;
			} catch (RuntimeException e) {
				LOGGER.debug("Injected shader source failed for {}: {}", id, e.toString());
			}
		}
		return null;
	}

	private static final Set<String> DEFAULT_UNIFORMS = Set.of("Projection", "Lighting", "Fog", "Globals");

	private static void addSlots(List<MetalUniform> slots, Map<String, String> aliases, IntermediaryShaderModule shader, RenderPipeline pipeline) throws ShaderCompileException {
		List<BindGroupLayout.UniformDescription> uniforms = BindGroupLayout.flattenUniforms(pipeline.getBindGroupLayouts());
		List<String> samplers = BindGroupLayout.flattenSamplers(pipeline.getBindGroupLayouts());
		for (SpvUniformBuffer buffer : shader.uniformBuffers()) {
			if (uniforms.stream().noneMatch(d -> d.name().equals(buffer.name())) && !DEFAULT_UNIFORMS.contains(buffer.name())) {
				throw new ShaderCompileException("Unable to find shader defined uniform (" + buffer.name() + ")");
			}
			if (slots.stream().noneMatch(s -> s.kind() == MetalUniform.Kind.UNIFORM_BUFFER && s.name().equals(buffer.name()))) slots.add(new MetalUniform(buffer.name(), MetalUniform.Kind.UNIFORM_BUFFER, null));
		}
		for (SpvSampler sampler : shader.samplers()) {
			var texel = uniforms.stream().filter(d -> d.name().equals(sampler.name())).findFirst();
			MetalUniform.Kind kind = texel.isPresent() ? MetalUniform.Kind.TEXEL_BUFFER : MetalUniform.Kind.SAMPLED_IMAGE;
			if (texel.isEmpty() && !samplers.contains(sampler.name())) {
				if (samplers.isEmpty()) throw new ShaderCompileException("Unable to find shader defined uniform (" + sampler.name() + ")");
				if (aliases.put(sampler.name(), samplers.getFirst()) == null) {
					LOGGER.warn("{} samples {}, which the pipeline does not define; reading {} instead", pipeline.getLocation(), sampler.name(), samplers.getFirst());
				}
			}
			if (slots.stream().noneMatch(s -> s.kind() == kind && s.name().equals(sampler.name()))) {
				slots.add(new MetalUniform(sampler.name(), kind, texel.map(BindGroupLayout.UniformDescription::gpuFormat).orElse(null)));
			}
		}
	}

	private static long describe(MemoryStack stack, RenderPipeline pipeline, boolean hasDepth, boolean vertexInput) {
		VertexFormat[] buffers = vertexInput ? pipeline.getVertexFormatBindings() : new VertexFormat[0];
		ColorTargetState[] targets = pipeline.getColorTargetStates();
		int attributes = 0;
		for (VertexFormat format : buffers) if (format != null) attributes += format.getElements().size();
		IntBuffer d = stack.mallocInt(5 + buffers.length * 3 + attributes * 4 + targets.length * 9);
		int bufferCount = 0;
		for (VertexFormat format : buffers) if (format != null) bufferCount++;
		d.put(bufferCount);
		for (int i = 0; i < buffers.length; i++) {
			if (buffers[i] != null) d.put(MetalConst.VERTEX_BUFFER_BASE + i).put(buffers[i].getVertexSize()).put(buffers[i].getStepRate());
		}
		d.put(attributes);
		int location = 0;
		for (int i = 0; i < buffers.length; i++) {
			if (buffers[i] == null) continue;
			for (VertexFormatElement element : buffers[i].getElements()) {
				d.put(location++).put(MetalConst.VERTEX_BUFFER_BASE + i).put(element.offset()).put(MetalConst.vertexFormat(element.format()));
			}
		}
		d.put(targets.length);
		for (@Nullable ColorTargetState c : targets) {
			if (c == null) {
				d.put(new int[9]);
				continue;
			}
			int mask = (c.writeRed() ? 8 : 0) | (c.writeGreen() ? 4 : 0) | (c.writeBlue() ? 2 : 0) | (c.writeAlpha() ? 1 : 0);
			d.put(MetalConst.pixelFormat(c.format())).put(mask);
			if (c.blendFunction().isPresent()) {
				var b = c.blendFunction().get();
				d.put(1).put(MetalConst.blendFactor(b.color().sourceFactor())).put(MetalConst.blendFactor(b.color().destFactor())).put(MetalConst.blendOp(b.color().op()))
					.put(MetalConst.blendFactor(b.alpha().sourceFactor())).put(MetalConst.blendFactor(b.alpha().destFactor())).put(MetalConst.blendOp(b.alpha().op()));
			} else {
				d.put(new int[] {0, 1, 0, 0, 1, 0, 0});
			}
		}
		d.put(hasDepth ? MetalConst.pixelFormat(GpuFormat.D32_FLOAT) : 0);
		d.put(MetalConst.topologyClass(pipeline.getPrimitiveTopology()));
		return MemoryUtil.memAddress(d.flip());
	}

	/** The pipeline state for a pass without a depth attachment, built on first use for a pipeline with a depth test. */
	long withoutDepth() {
		if (this.withoutDepth == 0 && this.noDepth != null) {
			long[] h = Pipelines.buildWithoutDepth(this.encoder, this.noDepth);
			this.withoutDepth = h[0];
			this.depthStateWithoutDepth = h[1];
			this.noDepth = null;
		}
		return this.withoutDepth;
	}

	/** The depth state to bind with {@link #withoutDepth()}, which must have been called first. */
	long depthStateWithoutDepth() {
		return this.depthStateWithoutDepth;
	}

	void close() {
		if (!this.closed && this.isValid()) {
			this.closed = true;
			this.encoder.releaseLater(this.withDepth);
			if (this.withoutDepth != 0) this.encoder.releaseLater(this.withoutDepth);
			if (this.depthStateWithoutDepth != 0 && this.depthStateWithoutDepth != this.depthState) this.encoder.releaseLater(this.depthStateWithoutDepth);
			if (this.pulled != 0) this.encoder.releaseLater(this.pulled);
			this.encoder.releaseLater(this.depthState);
		}
	}
}
