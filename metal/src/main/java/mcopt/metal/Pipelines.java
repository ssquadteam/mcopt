package mcopt.metal;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import mcopt.metal.Msl.Translated;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

final class Pipelines {
	interface Describer {
		long describe(MemoryStack stack, boolean hasDepth, boolean vertexInput);
	}

	record Handles(long withDepth, long withoutDepth, long pulled, long depthState, int depthCompare, @Nullable Deferred noDepth) {
	}

	/** What a pipeline with a depth test needs to build its colour-only variant later, the first time a pass without depth draws with it. */
	record Deferred(String name, Translated v, Translated f, Describer describe) {
	}

	private Pipelines() {
	}

	/** Time spent creating pipelines so far, by step, for the bench's startup breakdown (read reflectively). */
	private static long compiled, translateNs, libraryNs, stateNs;

	static synchronized Map<String, Object> compileStats() {
		return Map.of("count", compiled, "translateMs", translateNs / 1e6, "libraryMs", libraryNs / 1e6, "stateMs", stateNs / 1e6, "mslCacheHits", mslHits, "mslCacheMismatches", mslMismatches);
	}

	/**
	 * Pipelines that use the hand-written MSL in resources/mcopt/metal/msl, with the ALPHA_CUTOUT define Sodium's
	 * ShaderChunkRenderer gives each. Only these exact names: Sodium's OIT variants are named differently and keep their SPIR-V.
	 */
	private static final Map<String, String> SODIUM_TERRAIN = Map.of(
		"sodium:pipeline/solid_terrain", "",
		"sodium:pipeline/cutout_terrain", "#define ALPHA_CUTOUT 0.5\n",
		"sodium:pipeline/translucent_terrain", "#define ALPHA_CUTOUT 0.01\n");

	/** Sodium 0.9.4's solid and cutout terrain: drawn with its own shaders, whose fog varies with the options, but pulled twins for MetalTerrain. */
	private static final Set<String> SODIUM_TWINS = Set.of("sodium:pipeline/terrain_solid", "sodium:pipeline/terrain_cutout");
	/** Sodium's u_Globals has a u_CameraOffset (0.9.3 on) after u_FogColor, which its terrain is moved by. */
	static volatile boolean cameraOffset;
	static final int CAMERA_OFFSET_AT = 144;

	/** -Dmcopt.metal.builtinMsl=false compiles Sodium's terrain from its own SPIR-V again, for A/B runs. */
	private static final boolean BUILTIN_MSL = Boolean.parseBoolean(System.getProperty("mcopt.metal.builtinMsl",
		net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("iris") ? "false" : "true"));
	/** -Dmcopt.metal.dumpMsl=DIR writes every pipeline's generated Metal source there, for reading what the GPU actually runs. */
	private static final @Nullable String DUMP_DIR = System.getProperty("mcopt.metal.dumpMsl");
	/** -Dmcopt.metal.overrideMsl=DIR uses DIR/NAME.{vs,fs}.metal instead of the generated source when present: shader experiments without a rebuild. */
	private static final @Nullable String OVERRIDE_DIR = System.getProperty("mcopt.metal.overrideMsl");
	/**
	 * -Dmcopt.metal.uncachedMsl=true gives every source a per-launch prefix so Metal's on-disk shader cache misses: what the
	 * first launch after install or a macOS update pays (about +0.7 s of boot on the M4 mini).
	 */
	private static final boolean UNCACHED = Boolean.getBoolean("mcopt.metal.uncachedMsl");
	private static final long UNCACHED_NONCE = System.nanoTime();

	static boolean builtinTerrain(String name) {
		return BUILTIN_MSL && SODIUM_TERRAIN.containsKey(name);
	}

	static Handles build(MetalEncoder encoder, String name, ByteBuffer vertexSpv, ByteBuffer fragmentSpv, int uniformCount, Describer describe,
		boolean hasDepthState, int compare, boolean writeDepth, boolean points) {
		int[] bindings = new int[uniformCount];
		for (int i = 0; i < uniformCount; i++) bindings[i] = i;
		return build(encoder, name, vertexSpv, fragmentSpv, bindings, describe, hasDepthState, compare, writeDepth, points);
	}

	/** bindings[i]: the SPIR-V binding (set 0) of the uniform that goes in slot i. */
	static Handles build(MetalEncoder encoder, String name, ByteBuffer vertexSpv, ByteBuffer fragmentSpv, int[] bindings, Describer describe,
		boolean hasDepthState, int compare, boolean writeDepth, boolean points) {
		long ctx = encoder.ctx;
		long t0 = System.nanoTime(), t1 = t0, t2 = t0;
		long vlib = 0, flib = 0, plib = 0;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long err = stack.nmalloc(1, 4096);
			Translated v = translate(vertexSpv, true, bindings, points);
			Translated f = translate(fragmentSpv, false, bindings, false);
			if (DUMP_DIR != null) dump(name, v, f);
			String defines = BUILTIN_MSL ? SODIUM_TERRAIN.get(name) : null;
			String twinDefines = null;
			if (defines != null) {
				twinDefines = terrainDefines(v.msl());
				v = new Translated(twinDefines + resource("sodium_terrain.vs.metal"), v.entry());
				f = new Translated(twinDefines + defines + resource("sodium_terrain.fs.metal"), f.entry());
			} else if (BUILTIN_MSL && SODIUM_TWINS.contains(name)) {
				twinDefines = terrainDefines(v.msl()) + "#define SODIUM_OUTPUTS\n#define GLOBALS_SLOT " + slot(v.msl(), "u_Globals& \\w+", "buffer")
					+ "\n#define TIME_SLOT " + slot(v.msl(), "u_SectionTimeInfo", "texture") + "\n#define LIGHT_SLOT " + slot(v.msl(), "u_LightTex", "texture") + "\n";
			}
			if (OVERRIDE_DIR != null) {
				v = override(name + ".vs.metal", v);
				f = override(name + ".fs.metal", f);
			}
			if (UNCACHED) {
				v = new Translated("// " + UNCACHED_NONCE + "\n" + v.msl(), v.entry());
				f = new Translated("// " + UNCACHED_NONCE + "\n" + f.msl(), f.entry());
			}
			t1 = System.nanoTime();
			vlib = library(ctx, v.msl(), err);
			if (vlib == 0) throw new IllegalStateException(name + " vertex: " + MemoryUtil.memUTF8(err) + "\n" + v.msl());
			flib = library(ctx, f.msl(), err);
			if (flib == 0) throw new IllegalStateException(name + " fragment: " + MemoryUtil.memUTF8(err) + "\n" + f.msl());
			t2 = System.nanoTime();
			long vname = MemoryUtil.memAddress(stack.UTF8(v.entry())), fname = MemoryUtil.memAddress(stack.UTF8(f.entry()));
			long withDepth = Native.pipelineNew(ctx, vlib, vname, flib, fname, describe.describe(stack, true, true), err, 4096);
			if (withDepth == 0) throw new IllegalStateException(name + ": " + MemoryUtil.memUTF8(err));
			long withoutDepth = 0;
			if (!hasDepthState) {
				withoutDepth = Native.pipelineNew(ctx, vlib, vname, flib, fname, describe.describe(stack, false, true), err, 4096);
				if (withoutDepth == 0) throw new IllegalStateException(name + ": " + MemoryUtil.memUTF8(err));
			}
			long pulled = 0;
			if (twinDefines != null && MetalTerrain.OCC && !name.contains("translucent")) {
				// Translucent stays on Sodium's own draws: its quads are drawn in sorted index-buffer order.
				String twin = "#define PULLED\n" + twinDefines + resource("sodium_terrain.vs.metal");
				plib = library(ctx, twin, err);
				if (plib == 0) throw new IllegalStateException(name + " pulled vertex: " + MemoryUtil.memUTF8(err));
				pulled = Native.pipelineNew(ctx, plib, vname, flib, fname, describe.describe(stack, true, false), err, 4096);
				if (pulled == 0) throw new IllegalStateException(name + " pulled: " + MemoryUtil.memUTF8(err));
			}
			int depthCompare = hasDepthState ? compare : 7;
			long depthState = Native.depthStateNew(ctx, depthCompare, hasDepthState && writeDepth ? 1 : 0);
			return new Handles(withDepth, withoutDepth, pulled, depthState, depthCompare, hasDepthState ? new Deferred(name, v, f, describe) : null);
		} finally {
			if (vlib != 0) Native.release(vlib);
			if (flib != 0) Native.release(flib);
			if (plib != 0) Native.release(plib);
			long t3 = System.nanoTime();
			synchronized (Pipelines.class) {
				compiled++;
				translateNs += t1 - t0;
				libraryNs += t2 - t1;
				stateNs += t3 - t2;
			}
		}
	}

	/** The defines that make sodium_terrain.*.metal match Sodium's own vertex shader, given its translation. */
	private static String terrainDefines(String msl) {
		cameraOffset = msl.contains("u_CameraOffset");
		return (cameraOffset ? "#define CAMERA_OFFSET\n" : "") + (msl.contains("abs(") ? "" : "#define SPHERICAL_FOG\n");
	}

	private static int slot(String msl, String parameter, String kind) {
		Matcher m = Pattern.compile(parameter + " \\[\\[" + kind + "\\((\\d+)\\)").matcher(msl);
		if (!m.find()) throw new IllegalStateException("Sodium's terrain shader has no " + parameter + ":\n" + msl);
		return Integer.parseInt(m.group(1));
	}

	/**
	 * The colour-only variant of a pipeline with a depth test, and an always-pass depth state to bind with it. OpenGL and Vulkan
	 * just skip the test when such a pipeline draws into a target without depth (Lunar's HUD does once world hosting starts).
	 */
	static long[] buildWithoutDepth(MetalEncoder encoder, Deferred d) {
		long ctx = encoder.ctx, vlib = 0, flib = 0;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long err = stack.nmalloc(1, 4096);
			vlib = library(ctx, d.v().msl(), err);
			if (vlib == 0) throw new IllegalStateException(d.name() + " vertex: " + MemoryUtil.memUTF8(err));
			flib = library(ctx, d.f().msl(), err);
			if (flib == 0) throw new IllegalStateException(d.name() + " fragment: " + MemoryUtil.memUTF8(err));
			long vname = MemoryUtil.memAddress(stack.UTF8(d.v().entry())), fname = MemoryUtil.memAddress(stack.UTF8(d.f().entry()));
			long pso = Native.pipelineNew(ctx, vlib, vname, flib, fname, d.describe().describe(stack, false, true), err, 4096);
			if (pso == 0) throw new IllegalStateException(d.name() + " (no depth): " + MemoryUtil.memUTF8(err));
			return new long[] {pso, Native.depthStateNew(ctx, 7, 0)};
		} finally {
			if (vlib != 0) Native.release(vlib);
			if (flib != 0) Native.release(flib);
		}
	}

	private static long library(long ctx, String msl, long err) {
		ByteBuffer src = MemoryUtil.memUTF8(msl);
		try {
			return Native.libraryNew(ctx, MemoryUtil.memAddress(src), err, 4096);
		} finally {
			MemoryUtil.memFree(src);
		}
	}

	private static String resource(String name) {
		try (InputStream in = Pipelines.class.getResourceAsStream("/mcopt/metal/msl/" + name)) {
			return new String(Objects.requireNonNull(in, name).readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static String fileName(String pipelineName) {
		return pipelineName.replaceAll("[^A-Za-z0-9._-]", "_");
	}

	private static void dump(String name, Translated v, Translated f) {
		try {
			Files.createDirectories(Path.of(DUMP_DIR));
			Files.writeString(Path.of(DUMP_DIR, fileName(name) + ".vs.metal"), v.msl());
			Files.writeString(Path.of(DUMP_DIR, fileName(name) + ".fs.metal"), f.msl());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static Translated override(String name, Translated generated) {
		Path file = Path.of(OVERRIDE_DIR, fileName(name));
		if (!Files.exists(file)) return generated;
		try {
			System.out.println("mcopt-metal: using " + file);
			return new Translated(Files.readString(file), generated.entry());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/**
	 * -Dmcopt.startup.mslCache=true: SPIRV-Cross's output for a module is a pure function of its SPIR-V, stage and uniform count
	 * (and of this mod's and SPIRV-Cross's versions), so it is kept on disk under <game dir>/mcopt-cache/msl/ and read back on the
	 * next launch instead of translated again (the translation is ~0.15-0.3 s of every startup on the main thread).
	 */
	private static final String MSL_MODE = System.getProperty("mcopt.startup.mslCache", "false");
	/** true: use the cache; verify: use it and also translate every hit, counting any difference (mslCacheMismatches). */
	private static final boolean MSL_CACHE = MSL_MODE.equals("true") || MSL_MODE.equals("verify");
	static int mslMismatches;
	private static final java.nio.file.Path MSL_DIR = MSL_CACHE ? (System.getProperty("mcopt.startup.mslCacheDir") != null
		? java.nio.file.Path.of(System.getProperty("mcopt.startup.mslCacheDir"))
		: net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("mcopt-cache").resolve("msl")) : null;
	/** What the translation depends on besides its inputs: this class's code (options, bindings) and the SPIRV-Cross build. */
	private static final String MSL_KEY_SALT = MSL_CACHE ? mslSalt() : null;

	private static String mslSalt() {
		try (java.io.InputStream in = Pipelines.class.getResourceAsStream("Pipelines.class")) {
			byte[] code = in.readAllBytes();
			return "mcopt-msl-1|" + java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(code))
				+ "|" + org.lwjgl.Version.getVersion();
		} catch (Exception e) {
			throw new IllegalStateException("mslCache salt", e);
		}
	}
	static int mslHits, mslMisses;

	private static Translated translate(ByteBuffer spv, boolean vertex, int[] bindings, boolean points) {
		if (!MSL_CACHE) return Msl.translate(spv.asIntBuffer(), vertex, bindings, points);
		String key;
		try {
			java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
			md.update(MSL_KEY_SALT.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			md.update((byte) (vertex ? 0 : 1));
			md.update(java.nio.ByteBuffer.allocate(4).putInt(bindings.length).array());
			for (int i = 0; i < bindings.length; i++) {
				if (bindings[i] != i) md.update(java.nio.ByteBuffer.allocate(8).putInt(i).putInt(bindings[i]).array());
			}
			md.update((byte) (points ? 1 : 0));
			md.update(spv.duplicate());
			key = java.util.HexFormat.of().formatHex(md.digest());
		} catch (java.security.NoSuchAlgorithmException e) {
			return Msl.translate(spv.asIntBuffer(), vertex, bindings, points);
		}
		java.nio.file.Path file = MSL_DIR.resolve(key);
		try {
			String text = java.nio.file.Files.readString(file);
			int nl = text.indexOf('\n');
			if (nl > 0) {
				mslHits++;
				Translated hit = new Translated(text.substring(nl + 1), text.substring(0, nl));
				if (MSL_MODE.equals("verify") && !hit.equals(Msl.translate(spv.asIntBuffer(), vertex, bindings, points))) mslMismatches++;
				return hit;
			}
		} catch (java.io.IOException missing) {
			// not cached yet
		}
		Translated t = Msl.translate(spv.asIntBuffer(), vertex, bindings, points);
		mslMisses++;
		try {
			java.nio.file.Files.createDirectories(MSL_DIR);
			java.nio.file.Path tmp = java.nio.file.Files.createTempFile(MSL_DIR, key, ".tmp");
			java.nio.file.Files.writeString(tmp, t.entry() + "\n" + t.msl());
			java.nio.file.Files.move(tmp, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		} catch (java.io.IOException e) {
			// a cache that can't be written is just a slower launch
		}
		return t;
	}
}
