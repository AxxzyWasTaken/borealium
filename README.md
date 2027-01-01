<div align="center">

# Borealium

**A Minecraft performance mod built for the way Apple Silicon GPUs actually draw.**

Runs on top of [Sodium](https://github.com/CaffeineMC/sodium). Same picture, far less work per frame.

![Minecraft 26.3](https://img.shields.io/badge/Minecraft-26.3-3c8527)
![Fabric](https://img.shields.io/badge/Loader-Fabric-dbd0b4)
![Java 25+](https://img.shields.io/badge/Java-25%2B-e76f00)
![Linux ARM64 and x64](https://img.shields.io/badge/Linux-ARM64%20%7C%20x64-2f6feb)
![777 tests](https://img.shields.io/badge/tests-777%20passing-2ea043)
![LGPL-3.0-only](https://img.shields.io/badge/License-LGPL--3.0--only-8957e5)

[Download](https://github.com/AxxzyWasTaken/borealium/releases) ·
[Install](#install) ·
[Benchmarks](#benchmarks) ·
[Mod compatibility](#mod-compatibility) ·
[How it works](#how-it-works) ·
[Build](#building-from-source)

</div>

---

On an M4 Max running Linux at native Retina resolution, a scripted sprint, jump and camera-sweep route went from **1,770 to 2,260 FPS** with Borealium and a newer Mesa driver. The output is visually identical.

- **No visual trade-offs by default.** The `Balanced` preset keeps your render distance, particles and leaf quality as they are.
- **Made for modpacks.** Borealium detects mods that do the same job and turns off its own version of that feature.
- **Easy to check.** Press <kbd>F8</kbd> in game to switch it off and on, or run `/borealium bench` for a measured comparison.

> [!NOTE]
> Borealium is **alpha** software (`0.1.0-alpha+mc26.3`). It is tuned for Apple Silicon Macs running **Linux** with the Borealis Mesa Vulkan driver. The x64 library is included, but the performance figures below are only from Apple Silicon.

## Install

**You need**

| | Version |
|---|---|
| Minecraft | 26.3 |
| Java | 25 or newer |
| [Fabric Loader](https://fabricmc.net/use/) | 0.19.0 or newer |
| [Fabric API](https://github.com/FabricMC/fabric) | for 26.3 |
| [Sodium](https://github.com/CaffeineMC/sodium) | 0.9.0 or newer (built against 0.9.4) |
| Polydium | 1.5.0 or newer (audited against 1.5.3) |
| [Cloth Config](https://github.com/shedaniel/cloth-config) | optional, adds the full settings screen |

**Then**

1. Download the JAR from [Releases](https://github.com/AxxzyWasTaken/borealium/releases). One file covers both ARM64 and x64 Linux.
2. Put it in your `mods` folder next to Sodium, Polydium and Fabric API.
3. Start the game and run `/borealium status` to see what is active.

### Polydium Vulkan takeover (on by default)

No JVM flags are required. On **Polydium 1.5.3** (the audited release), Borealium's Vulkan 1.4 TBDR path takes over by default — the same Mode 2 setup used for the benchmarks below — while keeping Polydium's present thread, memory allocator, pipeline cache and occlusion culler running.

To leave Polydium's Vulkan renderer in charge instead (for debugging or compatibility), opt out with:

```text
-Dborealium.polydiumVulkanTakeover=false
```

See [what each setup gives you](#what-runs-in-each-setup).

## Benchmarks

Same world, same route, native Retina **3428×2124**, 18-chunk render distance, clear midday, `balanced` power mode.

| Scenario | Stock modpack | With Borealium + newer Mesa | Change |
|---|---:|---:|---:|
| **Moving**: 14 s sprint + jump + camera sweep, average of 3 | 1,770 FPS | **2,260 FPS** | **+27.7%** |
| **Standing still**, sustained when warm | 1,773–1,786 FPS | **2,382–2,435 FPS** | |
| **Standing still**, peak | | **3,066–3,399 FPS** | |

The moving result is the one to compare: it is repeatable and closest to real play. On average it takes a frame from about 565 µs to 442 µs.

<details>
<summary><b>Test setup, individual runs and caveats</b></summary>

<br>

| | |
|---|---|
| Machine | Apple M4 Max (J616C, T6041): 32-core G16C B1 GPU, 14-core CPU, 36 GB LPDDR5X |
| Driver | Borealis Mesa, Vulkan 1.4, development build `git-6c2ec71608` |
| Modpack | OneClient on Fabric 26.3: Polydium 1.5.3, Sodium 0.9.4, Gnetum 4.8.0, ImmediatelyFast, Greedy Meshing, EntityCulling, Lithium, C2ME and others |
| Borealium | `0.1.0-alpha+mc26.3`, universal JAR, Polydium Vulkan takeover on |

| Moving route | Run 1 | Run 2 | Run 3 | Average |
|---|---:|---:|---:|---:|
| Stock | 1,697 | 1,814 | 1,800 | **1,770** |
| Borealium | 2,192 | 2,282 | 2,305 | **2,260** |

Measured while Borealium was running:

- 100% of `CUTOUT` terrain draws used the slim shader
- 98.5–99.1% of frames rendered directly to the swapchain
- Native command submission took under 0.5% of CPU time
- 0 kernel GPU errors

**Read these with care:**

- The stock runs used an earlier Mesa build, so the gain is **Borealium and the driver update together**, not the mod alone.
- This is one machine and one scene. Your GPU, driver, resolution and mods will change the result.
- Peak standing-still numbers are short bursts. Use the sustained row for expectations.

</details>

## Mod compatibility

Borealium checks which mods are installed before its code is applied. Where another mod covers the same ground, Borealium steps aside.

| Mod | What happens |
|---|---|
| **Sodium** | Required. Both the 0.9.2 and 0.9.4 renderer signatures are supported. |
| **Polydium** 1.5.3 | Required (`>=1.5.0`). Borealium's Vulkan path is [on by default](#polydium-vulkan-takeover-on-by-default); pass `=false` to opt out. |
| **Iris** | Borealium's shader changes switch off while a shader pack is active. |
| **Greedy Meshing** | Handles the merging. Borealium's shaders understand its vertex format. |
| **Gnetum**, **Exordium** | Keep control of HUD caching. Borealium also speeds up Gnetum's final HUD draw. |
| **EntityCulling** | Keeps control of entity and block-entity culling. |
| **ImmediatelyFast**, **Blindspot** | Keep control of entity draw batching. |
| **BadOptimizations** | Keeps control of the small CPU caches both mods provide. |
| **Particle Core**, **AsyncParticles**, **OverflowParticles** | Overlapping particle features switch off. |
| **C2ME**, **Lithium**, **ModernFix**, **FerriteCore** | Work alongside. Background threads are placed to suit C2ME. |
| **Blur**, **PolyBlur** | Work normally. Direct-to-swapchain pauses while a menu is blurred. |
| **Distant Horizons**, **Voxy**, **ReplayMod**, **Flashback**, **SGVulkanite** | Direct-to-swapchain stays off, because these need the normal render target. |

Found a conflict? [Open an issue](https://github.com/AxxzyWasTaken/borealium/issues) with your mod list, the output of `/borealium status` and `latest.log`.

## Settings and controls

Settings are in **Video Settings → Borealium**, and are saved to `config/borealium.json`.

| Preset | Best for |
|---|---|
| **Balanced** (default) | Nearly everyone. All the main optimizations, with the same visuals. |
| **Max FPS** | Chasing numbers. Adds greedy quad merging, a 96 MiB staging ring, async present and **thinner distant particles**. |
| **Ultra Safe** | Troubleshooting. Turns off shader, meshing and Vulkan changes, and keeps memory staging, draw merging and thread placement. |
| **Disabled** | Passes everything through to Sodium. |

| Control | Action |
|---|---|
| <kbd>F8</kbd> or `/borealium toggle` | Turn Borealium on or off. The key can be rebound. |
| `/borealium status` | Show active features, fallback reasons and live frame times |
| `/borealium bench` | Run an off/on comparison in A/B/B/A order and save a CSV in `config/` |
| `/borealium bench-tracks` | Measure each optimization group separately |
| `/borealium isolate <track>` | Run one group on its own. `reset` restores normal operation. |
| <kbd>F3</kbd> | Shows section, draw and quad counts |

> [!TIP]
> <kbd>F8</kbd> is good for quick checks. For a true "before" measurement, remove the JAR and restart, because Polydium features replaced at startup don't come back until then.

---

## How it works

Most desktop GPUs draw triangles straight to video memory. Apple GPUs are **tile-based deferred renderers** (TBDR): they split the screen into small tiles, work out which surface is visible in each, and shade it in fast on-chip memory. Three things make that slow:

1. **Leaving the tile early.** Ending a render pass writes the whole image to RAM, and continuing later reads it back.
2. **Hiding visibility from the hardware.** A shader that can `discard` pixels stops the GPU from rejecting covered surfaces up front.
3. **Copying what is already shared.** The CPU and GPU use the same memory, so upload copies are often unnecessary.

Borealium removes as much of all three as it safely can.

### The frame, end to end

This is the full Vulkan path, active by default on Polydium 1.5.3:

```mermaid
flowchart TD
    A["Sodium: visible chunk sections"] --> B["IndirectDrawCoalescer<br/>merge adjacent draws"]
    B --> C["CutoutSectionSplitSupport<br/>choose slim or full shader per section"]
    C --> D["NativeCommandStreamEncoder<br/>pack commands off-heap"]
    D -->|"one Java FFM call"| E["vk_cmd_stream.c<br/>validate everything, then emit"]
    U["DirectUmaUploads<br/>write uniforms in shared memory"] --> G
    E --> G

    subgraph G["Coalesced render pass, kept in tile memory"]
        direction LR
        G1["Solid"] --> G2["Cutout"] --> G3["Sky"] --> G4["Translucent"] --> G5["Hand + HUD"]
    end

    G -->|"color"| H["Swapchain image"]
    G -->|"depth"| X["Discarded, never written to RAM"]
    H --> P["Present"]
```

At 3428×2124, one full-screen 32-bit surface is about 29 MB. At 2,260 FPS, each avoided full-screen read or write is worth roughly 66 GB/s before framebuffer compression. That is why the passes matter more here than raw triangle count.

### What runs in each setup

| Feature | Default (Mode 2) | Opt-out (`polydiumVulkanTakeover=false`) |
|---|:---:|:---:|
| FP16 and slim terrain shaders, SPIR-V cache | ✅ | ✅ |
| NEON mesh cleanup, upload pacing, thread placement | ✅ | ✅ |
| Pass coalescing, scoped barriers, native command stream | ✅ | Polydium's renderer |
| Direct-to-swapchain, tile-only depth, direct terrain draws, UMA upload rings | ✅ | — |
| Occlusion culling | Polydium | Polydium |

The sections below are for graphics, driver and mod developers.

<details>
<summary><b>Render passes: direct-to-swapchain and tile-only depth</b></summary>

<br>

**`RenderPassCoalescer`** leaves dynamic rendering open when a pass ends. If the next pass has the same attachments and render area and needs no color clear, it continues in the same hardware pass. A depth clear becomes `vkCmdClearAttachments`. Anything incompatible, such as a copy, compute work or a timestamp, closes the pass first.

**`DirectSwapchain`** replaces the main color attachment with the acquired swapchain image, removing the final full-screen blit. Minecraft relies on that blit to flip the image vertically, so `DirectSwapchainFlip` changes three things together:

- the viewport gets a negative height
- scissors, render areas and clear rectangles are mirrored
- `frontFace` is inverted, because the flip reverses triangle winding

**`EphemeralMainDepth`** uses `STORE_OP_DONT_CARE` on the main depth buffer when nothing will read it later. Depth then lives and dies in tile memory.

**`ScopedBarrierTracker`** replaces global `ALL_COMMANDS → ALL_COMMANDS` barriers with tracked producer-to-consumer dependencies. Copies to separate ranges need no barrier between them, and real overlaps get a narrow `COPY → COPY` one.

**`AttachmentLayoutTracker`** keeps attachments in optimal layouts instead of `GENERAL`, and folds the swapchain's first layout transition into its first pass.

**When a frame isn't eligible,** it takes the normal offscreen-and-blit route. Triggers include Iris shader packs, improved transparency, post effects, menu blur, screenshots and size mismatches. `/borealium status` shows the current reason.

</details>

<details>
<summary><b>Native command stream: many Vulkan calls, one trip out of Java</b></summary>

<br>

Each Vulkan call from Java has a fixed transition cost, and thousands per frame add up. Borealium instead writes commands to an off-heap buffer and hands them to C in one call through Java's Foreign Function & Memory API (FFM).

- **Format:** 16 opcodes, 8-byte-aligned packets, a 32 KiB default buffer and a 128-byte dispatch table of Vulkan function pointers (ABI v2).
- **Two passes in C:** `borealium_vk_cmd_stream_execute` checks every packet's alignment, bounds, opcode and function pointer **before issuing anything**. Only then does it dispatch, in order.
- **Lossless fallback:** a rejected stream has issued zero commands, so Java replays the same buffer through LWJGL and stays on that path for the session.
- **GC-aware:** batches of up to 256 commands use `Linker.Option.critical(false)` to skip the thread-state transition. Larger batches use a normal call, so a long one can't hold up a ZGC safepoint. Active Vulkan debug callbacks also force normal calls.

Less work reaches the stream in the first place:

- `IndirectDrawCoalescer` merges draws whose vertex ranges touch. Order, vertices and winding stay the same.
- `CommandBufferStateCache` drops redundant pipeline, buffer, viewport and scissor binds across passes.
- `FastPushDescriptorWriter` pushes only changed bindings, using the Vulkan 1.4 core entry point with a KHR fallback.
- `DirectTerrainDraws` emits direct indexed draws, with `VK_EXT_multi_draw` where available. On this driver, 16 or more indirect draws trigger an extra compute dispatch before geometry can start. Sodium already has the list on the CPU, so that dispatch is avoidable.

</details>

<details>
<summary><b>Terrain shaders: FP16, slim cutout and late sky</b></summary>

<br>

**16-bit where it is safe.** `TerrainFp16Optimizer` narrows block-atlas samples to `f16vec4`, so the driver can return texels in half-width registers. Positions, UVs, derivatives, fog distances, cutout alpha tests and all order-independent transparency (OIT) math stay 32-bit.

**A discard-free path for settled chunks.** Sodium fades new chunks in. Once a solid chunk has finished fading, Borealium gives it a pipeline without the fade lookup or `discard`, which restores hardware hidden-surface removal.

**Slim cutout.** Greedy-meshed quads need extra UV unpacking, derivatives and a second texture fetch. Plain grass and leaves don't. `CutoutGreedyTracker` records which sections contain greedy vertices, and `CutoutSectionSplitSupport` splits mixed regions so that one greedy section doesn't put all 256 on the expensive shader. Anything uncertain uses the full shader.

**Interior leaves.** `InnerLeafDemotion` moves leaf blocks enclosed on all six sides from `CUTOUT` to `SOLID`. The outer canopy stays Fancy.

**Sky last.** `DeferredSkyController` draws the sky at the far plane after opaque terrain, so early depth testing rejects covered sky pixels. If Polydium's equivalent is active, that one is used.

**Compilation.** `SpirvDiskCache` stores optimized SPIR-V, keyed on the source, includes, defines, compiler options and **driver version**, so stale entries are never reused. Non-terrain vanilla shaders are rewritten only if their SHA-256 matches the known 26.3 source, so resource-pack shaders are left alone.

</details>

<details>
<summary><b>Unified memory: skipping the upload copy</b></summary>

<br>

`DirectUmaUploads` sends small buffer writes (up to 128 KiB) to persistently mapped slot rings that the GPU reads directly. Slots are tracked by submission index, so data still in use by the GPU is never overwritten.

`UmaCopyCoalescer` merges chunk-staging copies that do have to happen.

`UmaHardwareGate` allows zero-copy only on an integrated GPU with a single device-local heap and a coherent, host-visible memory type. Discrete GPUs are excluded, including those with Resizable BAR.

</details>

<details>
<summary><b>CPU side: meshing, culling and thread placement</b></summary>

<br>

- **`NeonQuadOptimizer`** cleans up chunk geometry in place on the worker threads, with no per-chunk heap allocation. Translucent geometry is never changed.
- **`ChunkUploadPacer`** spreads bursts of finished chunks over several frames. Player edits and chunks within 16 blocks always upload immediately.
- **`SoftwareHiZController`** rasterizes a 256×144 occlusion buffer with NEON on the efficiency cores, at no GPU cost. It sleeps in light scenes and skips culling if the camera has turned too far since the last result. It is used when Polydium isn't handling occlusion.
- **`ClusterThreadScheduler`** keeps chunk builders and background work off the render thread's CPU cluster. The render thread itself is not pinned.
- **`LinuxCpuTopologyFix`** corrects core detection on multi-cluster chips. A 14-core M4 Max could otherwise be counted as 5 cores, leaving thread pools too small.
- **`PreparedTextCache`** reuses shaped text, and **`OffscreenHudCompositor`** redraws only when the HUD changes or its refresh interval is due.
- **`GnetumSparseCompositeController`** draws only the 32×32 tiles that contain HUD content, and falls back to the full-screen draw above 55% coverage.

</details>

<details>
<summary><b>Fail-safe design: what happens when something unexpected occurs</b></summary>

<br>

| Situation | Response |
|---|---|
| Another mod covers the same feature | `BorealiumMixinPlugin` doesn't apply the overlapping mixins |
| Polydium is a version that hasn't been audited | Borealium's Vulkan path stays off |
| Something reads the main image mid-frame | Direct-to-swapchain serves a copy, then pauses for 120 frames. Repeats double the pause, up to 3,840. |
| Something reads depth that was discarded | Depth is stored normally for the rest of the session |
| The native library can't load | Java paths are used where they exist, and native-only features stay off |
| The native command stream is rejected | The same commands are replayed through LWJGL |
| A shader doesn't match a known source | It is left unmodified |

**Polydium takeover** is deliberately narrow. Using MixinSquared, Borealium cancels 26 named Vulkan mixins. Polydium's present thread, memory allocator, pipeline cache and occlusion culler keep running. In both modes it also replaces Polydium's SPIR-V cache mixin, and its five particle-extraction mixins when Borealium's instanced particles are in use.

</details>

### Advanced flags

Most people need none of these. Add them as JVM arguments and restart.

<details>
<summary><b>Show flags</b></summary>

<br>

| Flag | Default | Effect |
|---|---|---|
| `-Dborealium.polydiumVulkanTakeover` | `true` | Use Borealium's Vulkan path with Polydium 1.5.3 (set `false` to opt out) |
| `-Dborealium.polydiumOcclusionTakeover` | `false` | Use Borealium's occlusion culling instead of Polydium's |
| `-Dborealium.directSwapchain` | on with takeover | Render straight to the swapchain image |
| `-Dborealium.ephemeralMainDepth` | on with takeover | Keep depth in tile memory |
| `-Dborealium.directTerrainDraws` | on with takeover | Direct instead of indirect terrain draws |
| `-Dborealium.directUmaUploads` | on with takeover | Zero-copy small buffer uploads |
| `-Dborealium.terrainFp16` | `true` | 16-bit terrain texture sampling |
| `-Dborealium.splitNonGreedyCutout` | `true` | Slim cutout shader |
| `-Dborealium.deferredSky` | `true` | Draw the sky after terrain |
| `-Dborealium.spirvDiskCache` | `true` | Cache compiled shaders in `.cache/borealium-spirv/` |
| `-Dborealium.gnetumSparseComposite` | `true` | Draw only occupied HUD tiles with Gnetum |
| `-Dborealium.tileLocalOit` | `true` | Improved transparency inside the tile, where supported and without Polydium |
| `-Dborealium.gpuDrivenTerrain` | `false` | Experimental compute-driven terrain culling |
| `-Dborealium.benchTelemetry` | `false` | Log detailed renderer counters |

The four "on with takeover" flags are active by default in Mode 2 and have no effect when `-Dborealium.polydiumVulkanTakeover=false` is set.

Borealium also suggests general JVM flags for your Java version in its settings. On Java 25 and ARM64:

```text
-XX:+UseZGC -XX:+UseCompactObjectHeaders -XX:ReservedCodeCacheSize=512m -XX:+UseSIMDForMemoryOps -XX:+PerfDisableSharedMem
```

`UseSIMDForMemoryOps` is ARM64-only. Leave it out on x64.

</details>

## Known limitations

- The native library is Linux-only. macOS and Windows are not supported targets.
- The render-pass work needs Minecraft's Vulkan renderer.
- Direct-to-swapchain is inactive while **Improved Transparency** is on.
- The **Vulkan Hi-Z Occlusion Culling** setting currently has no effect. Occlusion is handled by the CPU culler or by Polydium.

## Building from source

You need an x64 Linux host with JDK 25, GCC and the Vulkan headers. On Debian or Ubuntu:

```bash
sudo apt install gcc gcc-aarch64-linux-gnu libvulkan-dev
```

Sodium and Cloth Config are compile-time references, so download the 26.3 JARs and pass their paths:

```bash
git clone https://github.com/AxxzyWasTaken/borealium.git
cd borealium

./gradlew build \
  -PbundleUniversalNatives=true \
  -PsodiumRefJar=/path/to/sodium-fabric-0.9.4+mc26.3.jar \
  -PclothConfigRefJar=/path/to/cloth-config-fabric-26.3.172.jar
```

The JAR is written to `build/libs/`. Without `bundleUniversalNatives`, only the x64 library is built. Use `-PnativeTarget=aarch64-linux-gnu` for ARM64 alone.

Run the tests with `./gradlew test` and the same two JAR paths. The suite has **777 tests in 115 suites**, covering mod combinations, shader rewriting, the command-stream format and the fallback paths.

<details>
<summary><b>Where things live</b></summary>

<br>

Java packages are under `src/main/java/org/aurora/borealium/`.

| Path | Contents |
|---|---|
| `compat/` | Mod detection, mixin gating, Polydium policy |
| `vk2/` | Render passes, barriers, swapchain, command stream |
| `shader/`, `shader2/` | Terrain and core shader rewriting, SPIR-V cache |
| `renderopt/` | Cutout split, deferred sky, HUD compositing, transparency |
| `uma/`, `uma2/` | Shared-memory uploads and hardware checks |
| `mesh/`, `hiz2/`, `sched2/`, `chunkload/` | Meshing, CPU occlusion, threads, upload pacing |
| `bench/`, `telemetry/` | Benchmarks, commands, F3 overlay |
| `mixin/` | Hooks into Minecraft, Sodium and Polydium |
| `native/` | C11 library: NEON kernels, command decoder, compute shaders, Wayland hints |

</details>

## Contributing

Bug reports and measurements from other Apple Silicon machines are especially useful. For performance changes, include before-and-after numbers from the same scene and say which driver build you used. `/borealium bench` gives a good starting point.

## License and credits

Borealium is licensed under **LGPL-3.0-only**. Created by [AxxzyWasTaken](https://github.com/AxxzyWasTaken).

It builds on the work of [Sodium](https://github.com/CaffeineMC/sodium) by CaffeineMC, Polydium by Polyfrost, [Fabric](https://fabricmc.net/), and the [Borealis Mesa](https://github.com/aurora-silicon/mesa) driver developers.

Borealium is not affiliated with Mojang, Microsoft or Apple.
