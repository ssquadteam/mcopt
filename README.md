# mcopt

A Minecraft performance mod for Apple Silicon Macs. **Very much alpha:** expect bugs, and back up your worlds.

## Requirements

- An Apple Silicon Mac on macOS 26 or later
- Java 25
- Minecraft 26.4.1, 26.3 or 26.2 with Fabric Loader 0.19.5 or later
- Sodium, a separate download:
  - 26.4.1: [sodium-fabric-0.9.4+mc26.4.jar](https://cdn.modrinth.com/data/AANobbMI/versions/Q5eO2uNw/sodium-fabric-0.9.4%2Bmc26.4.jar)
  - 26.3: [sodium-fabric-0.9.2+mc26.3.jar](https://cdn.modrinth.com/data/AANobbMI/versions/bAZQdGpg/sodium-fabric-0.9.2%2Bmc26.3.jar),
    [sodium-fabric-0.9.3+mc26.3.jar](https://cdn.modrinth.com/data/AANobbMI/versions/tFcTKXDx/sodium-fabric-0.9.3%2Bmc26.3.jar) or
    [sodium-fabric-0.9.4+mc26.3.jar](https://cdn.modrinth.com/data/AANobbMI/versions/WpLMZKBh/sodium-fabric-0.9.4%2Bmc26.3.jar)
  - 26.2: [sodium-fabric-0.9.2+mc26.2.jar](https://modrinth.com/mod/sodium/version/mc26.2-0.9.2-fabric)

## Install

Drop the mcopt jar for your Minecraft version (`mcopt-metal-VERSION+mc26.4.1.jar`, `+mc26.3.jar` or `+mc26.2.jar`) and the Sodium jar into
`~/Library/Application Support/minecraft/mods`. Done.

To see your fps all the time, press F3 + F6, find fps in the list and set it to Always.

## Settings

- The perf profile is on by default and picks its settings for your Mac.
- `profile=none` in `config/mcopt.properties` turns it off. The first launch writes that file.
- Video Settings has a Metal Renderer page (under mcopt Metal in Sodium's menu) with Render Scale (MetalFX upscaling) and
  Frame Generation (MetalFX frame interpolation). Both switch live and are saved to `config/mcopt.properties`.

## Numbers

fps spinning / flying, same test world, 1920x1080, render distance 16, VSync off, two runs each:

| Mac | previous build | 0.2.0-alpha.1 |
|---|---|---|
| Mac mini M4 (10-core GPU, 16 GB) | 1094-1103 / 977-989 | 1072-1119 / 994-1002 |
| MacBook Neo (A18 Pro, 5-core GPU, 8 GB) | 379-449 / 324-339 | 460-471 / 415-432 |

## Known issues

- Each version needs its own Sodium: 0.9.4 on 26.4.1, 0.9.2 to 0.9.4 on 26.3, 0.9.2 on 26.2. With another version, Fabric stops at launch and says which one to install.
- Mods that call OpenGL directly can't draw on the Metal backend. `-Dmcopt.metal=false` switches mcopt's renderer off.
- Distant Horizons only works on OpenGL. mcopt detects it and stays on OpenGL, so it runs without the Metal renderer's
  speedup; mcopt's other optimizations stay on. (0.2.0-alpha.1 crashed with it instead: add `mcopt.metal=false` to
  `config/mcopt.properties` there.)
- With fewer than 10 GPU cores, or 8 GB of memory or less, the profile leaves out the bigger chunk cache.
- With Lithium, C2ME or ScalableLux installed, some of mcopt's chunk patches step aside on purpose.
- Shader packs (Iris) are supported on 26.4.1 and 26.3. On 26.3 use Sodium 0.9.3 with them; 0.9.4 with Iris is untested there.
- Lunar Client: supported. Lunar's renderer patches assume OpenGL or Vulkan; mcopt detects Lunar and handles those paths on
  Metal (`-Dmcopt.lunar=false` turns that off). A scaled Lunar framebuffer blit is skipped on Metal rather than drawn.

## Building

`./gradlew build` makes one jar per Minecraft version in `versions/*/build/libs`. Code shared by every version lives in
`metal/src/main`; each `versions/<mc>` holds only what differs (the backend's API entry points, the window, a few mixins)
and its `gradle.properties` (Minecraft, Sodium, dependency ranges, mixin configs). Shared code is written against 26.3's
class names; `versions/26.2/remap.properties` maps them to 26.2's before compiling. `tools/release` packages every version.

## Plans

- More exact server-tick and chunk optimizations, held for later alphas
- Faster startup
- Wider hardware testing

## Licence and credits

[Apache License 2.0](LICENSE). Keep the [NOTICE](NOTICE) file with any copy, and credit mcopt. Files adapted from
[Sodium](https://github.com/CaffeineMC/sodium) keep the [PolyForm Shield License 1.0.0](LICENSES/PolyForm-Shield-1.0.0.md).
Each of those files says so in its header, and NOTICE lists them. mcopt runs on top of Sodium, by JellySquid and its
contributors.

### Credits

- [mcopt](https://github.com/noahdunnagan/mcopt) by Noah Dunnagan, the original mod this fork is built on.
- [Slipstream](https://github.com/rhysdh540/Slipstream) by rhysdh540, for the idea of marking the presentation layer's
  contents opaque, so macOS shows frames without blending them and the zero-copy present needs no alpha write.
