package mcopt.metal;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * Uniforms are bound lazily at the next draw, and only when the slot's content actually changed: the frontend re-sends
 * every uniform on each pipeline switch, but Metal's argument slots survive pipeline changes, so most of that is a no-op.
 */
abstract class MetalRenderPass implements RenderPassBackend {
	private static final int MAX_UNIFORMS = MetalConst.PUSH_CONSTANTS_INDEX;

	final MetalEncoder encoder;
	final long enc;
	private final int areaX, areaY, areaWidth, areaHeight;
	@Nullable MetalPipeline pipeline;
	private final Object[] pending = new Object[MAX_UNIFORMS];
	private final Object[] bound = new Object[MAX_UNIFORMS];
	private int dirtyUpTo;
	/** Metal draw calls issued, multi-draws counted per element, and indices drawn (terrain multi-draws only counted while tracing); for the trace. */
	int draws;
	long indices;
	/** Texel buffers need an MTLTexture view per (buffer, range); build each once per pass. */
	private final Map<GpuBufferSlice, Long> texelViews = new HashMap<>();
	/** Last vertex buffer in slot 0, for MetalTerrain and MetalProbe. */
	private @Nullable GpuBufferSlice vertexBuffer0;
	/** Set while the current pipeline is Sodium terrain with a pulled twin: its draws go to MetalTerrain, not the encoder. */
	private @Nullable MetalPipeline recording;
	/** The frontend's index buffer, restored after MetalTerrain draws with its own. */
	private long indexHandle;
	private int indexInt;
	/** What the frontend set in the encoder besides uniforms, for MetalTerrain.OCC to put back after it splits the pass. */
	private final int[] scissor = new int[4];
	private final @Nullable GpuBufferSlice[] vertexBuffers = new GpuBufferSlice[4];
	private final byte[] pushConstants = new byte[128];
	private int pushConstantsLength;

	/** Set by setViewport (26.4 on); otherwise Metal's default, the whole attachment. */
	private final int[] viewport = new int[4];
	private boolean hasViewport;

	private boolean hasDepth;
	MetalRenderPass(MetalEncoder encoder, boolean hasDepth, int x, int y, int width, int height) {
		this.encoder = encoder;
		this.enc = encoder.enc;
		this.hasDepth = hasDepth;
		this.areaX = x;
		this.areaY = y;
		this.areaWidth = width;
		this.areaHeight = height;
		this.enableScissor(x, y, width, height);
	}

	@Override
	public void pushDebugGroup(Supplier<String> label) {
	}

	@Override
	public void popDebugGroup() {
	}

	void setMetalPipeline(@Nullable MetalPipeline p) {
		if (p == null) {
			this.flushTerrain(false);
			this.pipeline = null;
			return;
		}
		boolean terrain = p.pulled != 0 && this.hasDepth, record = terrain && this.encoder.terrain.split;
		if (terrain) this.encoder.terrain.terrainPixels = (long) this.areaWidth * this.areaHeight;
		this.flushTerrain(record);
		if (this.encoder.tracing()) this.encoder.trace("  pipeline", p.name, "after draws:", this.draws, "triangles:", this.indices / 3);
		this.pipeline = p;
		this.recording = record ? p : null;
		Native.pipeline(this.enc, this.hasDepth ? p.withDepth : p.withoutDepth(), this.hasDepth ? p.depthState : p.depthStateWithoutDepth(), p.cull ? 1 : 0, p.wireframe ? 1 : 0, p.depthBiasConstant, p.depthBiasSlope, p.primitive);
		Arrays.fill(this.pending, 0, p.slots.size(), null);
		this.dirtyUpTo = p.slots.size();
	}

	void forget() {
		this.setMetalPipeline(null);
		Arrays.fill(this.pending, null);
		Arrays.fill(this.bound, null);
		this.dirtyUpTo = 0;
	}

	/** The frontend moved on to the next subpass, drawn by an encoder of its own that has none of the old one's state. */
	void subpass() {
		this.setMetalPipeline(null);
		this.hasDepth = this.encoder.nextSubpass();
		Arrays.fill(this.pending, null);
		Arrays.fill(this.bound, null);
		this.dirtyUpTo = 0;
		this.restoreEncoderState();
		if (this.indexHandle != 0) Native.index(this.enc, this.indexHandle, this.indexInt);
	}

	void viewport(int x, int y, int width, int height) {
		ApiNative.viewport(this.enc, x, y, width, height);
		this.viewport[0] = x;
		this.viewport[1] = y;
		this.viewport[2] = width;
		this.viewport[3] = height;
		this.hasViewport = true;
	}

	/** Scissor, viewport and vertex buffers, for a reopened encoder. */
	private void restoreEncoderState() {
		Native.scissor(this.enc, this.scissor[0], this.scissor[1], this.scissor[2], this.scissor[3]);
		if (this.hasViewport) ApiNative.viewport(this.enc, this.viewport[0], this.viewport[1], this.viewport[2], this.viewport[3]);
		for (int slot = 0; slot < this.vertexBuffers.length; slot++) {
			GpuBufferSlice vb = this.vertexBuffers[slot];
			if (vb != null) Native.vertexBuffer(this.enc, MetalConst.VERTEX_BUFFER_BASE + slot, this.encoder.use(vb.buffer()).handle, vb.offset());
		}
	}

	/** Called by the encoder when the frontend ends the pass. */
	void end() {
		this.flushTerrain(false);
	}

	/**
	 * Draws the Sodium terrain recorded under the current pipeline, then puts back what that draw changed. more: the next
	 * pipeline is pulled terrain too, so MetalTerrain.OCC's split can wait for its flush and serve both (Sodium's terrain
	 * pipelines only multi-draw, which is recorded, so nothing is encoded in between).
	 */
	private void flushTerrain(boolean more) {
		MetalPipeline p = this.recording;
		if (p == null) return;
		this.encoder.terrain.flush(this.enc, p, (GpuBufferSlice) Objects.requireNonNull(this.bound[uniform(p, "u_Globals")]), this.areaWidth, this.areaHeight,
			this.restorer(p));
		if (!more) this.encoder.terrain.split(this.enc, this::rebind);
		if (this.indexHandle != 0) Native.index(this.enc, this.indexHandle, this.indexInt);
		Arrays.fill(this.bound, MetalTerrain.QUADS_SLOT, MetalTerrain.ARENAS_SLOT + 1, null);
		this.recording = null;
	}

	/**
	 * A draw MetalTerrain can't record arrived under a recorded pipeline (Polydium draws Sodium's terrain indirect): draws
	 * what was recorded so far, then binds the pipeline itself, so this draw and the pipeline's later ones are encoded directly.
	 */
	private void stopRecording() {
		MetalPipeline p = this.recording;
		if (p == null) return;
		this.flushTerrain(false);
		Native.pipeline(this.enc, p.withDepth, p.depthState, p.cull ? 1 : 0, p.wireframe ? 1 : 0, p.depthBiasConstant, p.depthBiasSlope, p.primitive);
		this.rebind();
	}

	/** After MetalTerrain split the pass: the reopened encoder has none of the frontend's state, so bind it all again. */
	private void rebind() {
		Arrays.fill(this.bound, null);
		this.dirtyUpTo = Objects.requireNonNull(this.pipeline).slots.size();
		this.bindUniforms(0);
		this.restoreEncoderState();
		if (this.pushConstantsLength == 0) return;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			ByteBuffer bytes = stack.malloc(this.pushConstantsLength).put(this.pushConstants, 0, this.pushConstantsLength).flip();
			Native.bytes(this.enc, MetalConst.PUSH_CONSTANTS_INDEX, MemoryUtil.memAddress(bytes), this.pushConstantsLength);
		}
	}

	/** Binds again what p's draws are bound with now (its uniforms and the scissor), for MetalTerrain to draw more of them after a split. */
	private Runnable restorer(MetalPipeline p) {
		Object[] values = Arrays.copyOf(this.bound, p.slots.size());
		int[] scissor = this.scissor.clone();
		return () -> {
			for (int i = 0; i < values.length; i++) this.bindUniform(p.slots.get(i), i, values[i]);
			Native.scissor(this.enc, scissor[0], scissor[1], scissor[2], scissor[3]);
		};
	}

	static int uniform(MetalPipeline p, String name) {
		for (int i = 0; i < p.slots.size(); i++) {
			if (p.slots.get(i).name().equals(name)) return i;
		}
		throw new IllegalStateException(p.name + " has no uniform " + name);
	}

	void setUniformAt(int index, @Nullable Object value) {
		this.pending[index] = value;
		this.dirtyUpTo = Math.max(this.dirtyUpTo, index + 1);
	}

	void pushConstants(long address, int length) {
		if (this.encoder.probe != null && length >= 12) this.encoder.probe.pushConstants(address);
		if (MetalTerrain.OCC && length <= this.pushConstants.length) {
			this.pushConstantsLength = length;
			MemoryUtil.memByteBuffer(address, length).get(0, this.pushConstants, 0, length);
		}
		if (this.recording != null) {
			this.encoder.terrain.pushConstants(address, length);
			return;
		}
		Native.bytes(this.enc, MetalConst.PUSH_CONSTANTS_INDEX, address, length);
	}

	@Override
	public void enableScissor(int x, int y, int width, int height) {
		Native.scissor(this.enc, x, y, width, height);
		this.scissor[0] = x;
		this.scissor[1] = y;
		this.scissor[2] = width;
		this.scissor[3] = height;
	}

	@Override
	public void disableScissor() {
		this.enableScissor(this.areaX, this.areaY, this.areaWidth, this.areaHeight);
	}

	@Override
	public void setVertexBuffer(int slot, @Nullable GpuBufferSlice vertexBuffer) {
		if (vertexBuffer == null) return;
		if (MetalConst.VERTEX_BUFFER_BASE + slot > 30) throw new IllegalArgumentException("Metal backend supports vertex buffer slots 0-3, got " + slot);
		if (slot == 0) this.vertexBuffer0 = vertexBuffer;
		this.vertexBuffers[slot] = vertexBuffer;
		if (this.recording != null) return;
		Native.vertexBuffer(this.enc, MetalConst.VERTEX_BUFFER_BASE + slot, this.encoder.use(vertexBuffer.buffer()).handle, vertexBuffer.offset());
	}

	@Override
	public void setIndexBuffer(GpuBuffer indexBuffer, IndexType indexType) {
		this.indexHandle = this.encoder.use(indexBuffer).handle;
		this.indexInt = indexType == IndexType.INT ? 1 : 0;
		Native.index(this.enc, this.indexHandle, this.indexInt);
	}

	private void bindUniforms(int drawCount) {
		this.draws += drawCount;
		if (this.dirtyUpTo == 0) return;
		List<MetalUniform> uniforms = Objects.requireNonNull(this.pipeline).slots;
		for (int i = 0; i < this.dirtyUpTo && i < uniforms.size(); i++) {
			Object value = this.pending[i];
			if (value == null) throw new IllegalStateException("Missing uniform " + uniforms.get(i).name());
			if (value.equals(this.bound[i])) continue;
			this.bound[i] = value;
			this.bindUniform(uniforms.get(i), i, value);
		}
		this.dirtyUpTo = 0;
	}

	private static final Set<String> warnedClosed = new HashSet<>();

	private static long closedView(MetalTexture.View view) {
		String label = view.texture().getLabel();
		if (warnedClosed.add(label)) System.err.println("mcopt: a draw sampled closed texture '" + label + "', binding nothing in its place");
		return 0;
	}

	private void bindUniform(MetalUniform uniform, int index, Object value) {
		int i = index;
		switch (uniform.kind()) {
			case UNIFORM_BUFFER -> {
				GpuBufferSlice slice = (GpuBufferSlice) value;
				Native.buffer(this.enc, i, this.encoder.use(slice.buffer()).handle, slice.offset());
			}
			case SAMPLED_IMAGE -> {
				MetalUniform.Texture ts = (MetalUniform.Texture) value;
				MetalTexture.View view = (MetalTexture.View) ts.view();
				// A closed view's MTLTexture may be freed already; GL samples deleted textures as black, so mods can keep stale views.
				long handle = view.isClosed() ? closedView(view) : view.handle;
				Native.texture(this.enc, i, handle, ((MetalSampler) ts.sampler()).handle());
			}
			case INPUT_ATTACHMENT -> {
				// An earlier subpass's attachment, read at the fragment's own pixel: SPIRV-Cross makes subpassLoad a texture read.
				MetalTexture.View view = (MetalTexture.View) value;
				Native.texture(this.enc, i, view.isClosed() ? closedView(view) : view.handle, 0);
			}
			case TEXEL_BUFFER -> {
				GpuBufferSlice slice = (GpuBufferSlice) value;
				var format = Objects.requireNonNull(uniform.format());
				long view = TexelViews.ON && TexelViews.active ? TexelViews.get(this.encoder, slice, MetalConst.pixelFormat(format), format.blockSize()) // opt-in
					: this.texelViews.computeIfAbsent(slice, s -> {
					long handle = Native.textureBuffer(this.encoder.ctx, this.encoder.use(s.buffer()).handle, MetalConst.pixelFormat(format), s.offset(),
						s.length(), format.blockSize());
					this.encoder.releaseLater(handle);
					return handle;
				});
				Native.texture(this.enc, i, view, 0);
			}
		}
	}

	@Override
	public void drawIndexed(int indexCount, int instanceCount, int firstIndex, int vertexOffset, int firstInstance) {
		if (this.pipeline == null) return;
		this.bindUniforms(1);
		this.stopRecording();
		this.indices += (long) indexCount * instanceCount;
		String name = Objects.requireNonNull(this.pipeline).name;
		boolean clouds = name.equals("minecraft:pipeline/clouds") || name.equals("minecraft:pipeline/flat_clouds");
		if (this.encoder.terrain.split && clouds && instanceCount == 1 && firstIndex == 0 && vertexOffset == 0 && this.drawClouds(indexCount / 6)) return;
		Native.drawIndexed(this.enc, indexCount, instanceCount, firstIndex, vertexOffset, firstInstance);
	}

	/**
	 * Vanilla's clouds, drawn from MetalTerrain.cullClouds' list: the same pixels, from only the faces that can be on screen.
	 * Only in frames that split, where it pays (ap5: 1080p spin 1156 -> 1175 fps); in plain ones its compute pass in the
	 * pre command buffer costs more than it saves (ap4: 3456x2234 spin 702 -> 714 fps without it).
	 */
	private boolean drawClouds(int faces) {
		MetalPipeline p = Objects.requireNonNull(this.pipeline);
		int at = uniform(p, "CloudFaces");
		MetalBuffer kept = this.encoder.terrain.cullClouds((GpuBufferSlice) this.bound[at], faces, (GpuBufferSlice) this.bound[uniform(p, "DynamicTransforms")],
			(GpuBufferSlice) this.bound[uniform(p, "Projection")], (GpuBufferSlice) this.bound[uniform(p, "CloudInfo")]);
		if (kept == null) return false;
		this.bindUniform(p.slots.get(at), at, kept.slice(MetalTerrain.CLOUD_FACES, MetalTerrain.cloudFacesLength(faces)));
		this.bound[at] = null; // so the next draw binds the frontend's faces again
		this.dirtyUpTo = Math.max(this.dirtyUpTo, at + 1);
		Native.drawIndexedIndirect(this.enc, kept.handle, 0, 1);
		return true;
	}

	@Override
	public void multiDrawIndexed(IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
		if (this.pipeline == null) return;
		this.bindUniforms(drawCount);
		this.stopRecording();
		Native.multiDrawIndexed(this.enc, MemoryUtil.memAddress(drawParameters), drawCount, instanceCount, firstInstance);
	}

	@Override
	public void multiDrawIndexed(PointerBuffer firstIndexOffsets, IntBuffer indexCounts, IntBuffer vertexOffsets, int drawCount) {
		if (this.pipeline == null) return;
		this.bindUniforms(drawCount);
		if (this.encoder.tracing()) for (int i = 0; i < drawCount; i++) this.indices += indexCounts.get(indexCounts.position() + i);
		if (this.encoder.probe != null) this.probe(indexCounts, vertexOffsets, drawCount);
		if (this.recording != null) {
			this.encoder.terrain.record(Objects.requireNonNull(this.vertexBuffer0), indexCounts, vertexOffsets, drawCount);
			return;
		}
		Native.multiDrawIndexedSeparate(this.enc, MemoryUtil.memAddress(firstIndexOffsets), MemoryUtil.memAddress(indexCounts),
			MemoryUtil.memAddress(vertexOffsets), drawCount);
	}

	/** Hands Sodium's terrain draws to the visibility probe; its compact vertex format is what mcprobe.m decodes. */
	private void probe(IntBuffer indexCounts, IntBuffer vertexOffsets, int drawCount) {
		MetalPipeline p = Objects.requireNonNull(this.pipeline);
		if (!p.name.startsWith("sodium:") || !p.name.contains("terrain") || this.vertexBuffer0 == null) return;
		GpuBufferSlice globals = null;
		long atlas = 0, atlasSampler = 0;
		for (int i = 0; i < p.slots.size(); i++) {
			String name = p.slots.get(i).name();
			if (name.equals("u_Globals")) globals = (GpuBufferSlice) this.bound[i];
			if (name.equals("u_BlockTex")) {
				MetalUniform.Texture ts = (MetalUniform.Texture) this.bound[i];
				atlas = ((MetalTexture.View) ts.view()).handle;
				atlasSampler = ((MetalSampler) ts.sampler()).handle();
			}
		}
		if (globals == null) return;
		this.encoder.probe.record(p, (MetalBuffer) this.vertexBuffer0.buffer(), this.vertexBuffer0.offset(), (MetalBuffer) globals.buffer(),
			globals.offset(), atlas, atlasSampler, indexCounts, vertexOffsets, drawCount, this.areaWidth, this.areaHeight);
	}

	@Override
	public void drawIndexedIndirect(GpuBufferSlice commands, int drawCount) {
		if (this.pipeline == null) return;
		this.bindUniforms(drawCount);
		this.stopRecording();
		Native.drawIndexedIndirect(this.enc, this.encoder.use(commands.buffer()).handle, commands.offset(), drawCount);
	}

	@Override
	public void draw(int vertexCount, int instanceCount, int firstVertex, int firstInstance) {
		if (this.pipeline == null) return;
		this.bindUniforms(1);
		this.stopRecording();
		this.indices += (long) vertexCount * instanceCount;
		Native.draw(this.enc, vertexCount, instanceCount, firstVertex, firstInstance);
	}

	@Override
	public void multiDraw(IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
		if (this.pipeline == null) return;
		this.bindUniforms(drawCount);
		this.stopRecording();
		Native.multiDraw(this.enc, MemoryUtil.memAddress(drawParameters), drawCount, instanceCount, firstInstance);
	}

	@Override
	public void multiDraw(IntBuffer firstVertices, IntBuffer vertexCounts, int drawCount) {
		if (this.pipeline == null) return;
		this.bindUniforms(drawCount);
		this.stopRecording();
		Native.multiDrawSeparate(this.enc, MemoryUtil.memAddress(firstVertices), MemoryUtil.memAddress(vertexCounts), drawCount);
	}

	@Override
	public void drawIndirect(GpuBufferSlice commands, int drawCount) {
		if (this.pipeline == null) return;
		this.bindUniforms(drawCount);
		this.stopRecording();
		Native.drawIndirect(this.enc, this.encoder.use(commands.buffer()).handle, commands.offset(), drawCount);
	}

	@Override
	public void writeTimestamp(GpuQueryPool pool, int index) {
	}
}
