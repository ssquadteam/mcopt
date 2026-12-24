package mcopt.metal.mixin.chunk;

import net.caffeinemc.mods.sodium.client.world.biome.LevelBiomeSlice;
import org.spongepowered.asm.mixin.Mixin;

/** C1 has nothing to skip on 26.4: Sodium 0.9.4's LevelBiomeSlice no longer computes per-cell uniform flags. */
@Mixin(value = LevelBiomeSlice.class, remap = false)
abstract class LevelBiomeSliceMixin {
}
