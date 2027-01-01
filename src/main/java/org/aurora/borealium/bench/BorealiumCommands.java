package org.aurora.borealium.bench;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.aurora.borealium.renderopt.GnetumSparseCompositeController;
import org.aurora.borealium.renderopt.HudVignetteSkip;
import org.aurora.borealium.shader2.Shader2Caps;
import org.aurora.borealium.shader2.SpirvDiskCache;
import org.aurora.borealium.telemetry.BorealiumF3Overlay;
import org.aurora.borealium.telemetry.BorealiumTelemetryGate;
import org.aurora.borealium.uma.UmaDetector;
import org.aurora.borealium.vk2.DirectSwapchain;
import org.aurora.borealium.vk2.DirectTerrainDraws;
import org.aurora.borealium.vk2.DirectUmaUploads;
import org.aurora.borealium.vk2.EphemeralMainDepth;
import org.aurora.borealium.vk2.VulkanFastPathConfig;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Registers {@code /borealium} client commands ({@code bench}, {@code bench-tracks},
 * {@code isolate}, {@code status}, {@code toggle}) using Fabric Client Command API v2.
 *
 * <p>{@code /borealium bench-tracks} supports:
 * <ul>
 *   <li>{@code /borealium bench-tracks} — paired A/B/B/A in {@code isolated} mode</li>
 *   <li>{@code /borealium bench-tracks isolated [auto-disable]}</li>
 *   <li>{@code /borealium bench-tracks ablation [auto-disable]} (alias: {@code marginal})</li>
 *   <li>{@code /borealium bench-tracks auto-disable}</li>
 *   <li>{@code /borealium bench-tracks <track> [isolated|ablation] [auto-disable]}</li>
 *   <li>{@code /borealium bench-tracks cancel}</li>
 * </ul>
 */
public final class BorealiumCommands {
    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private static final List<String> ISOLATE_SUGGESTIONS = List.of(
            "t1", "t2", "t3", "t4", "t5", "t6", "t7", "t8",
            "p2vk", "p2uma", "p2sched", "p2hiz", "p2shader",
            "all", "off", "reset"
    );

    private static final List<String> BENCH_TRACK_ARG_SUGGESTIONS = List.of(
            "isolated", "ablation", "marginal", "auto-disable", "cancel",
            "t1", "t2", "t3", "t4", "t5", "t6", "t7", "t8",
            "p2vk", "p2uma", "p2sched", "p2hiz", "p2shader"
    );

    private static final SuggestionProvider<FabricClientCommandSource> TRACK_SUGGESTIONS = (ctx, builder) -> {
        String remaining = builder.getRemainingLowerCase();
        for (String s : ISOLATE_SUGGESTIONS) {
            if (s.startsWith(remaining)) {
                builder.suggest(s);
            }
        }
        return builder.buildFuture();
    };

    private static final List<String> BENCH_TRACK_MODE_AND_OPTION_SUGGESTIONS = List.of(
            "isolated", "ablation", "marginal", "auto-disable"
    );

    private static final SuggestionProvider<FabricClientCommandSource> BENCH_TRACKS_SUGGESTIONS = (ctx, builder) -> {
        String remaining = builder.getRemainingLowerCase();
        for (String s : BENCH_TRACK_ARG_SUGGESTIONS) {
            if (s.startsWith(remaining)) {
                builder.suggest(s);
            }
        }
        return builder.buildFuture();
    };

    private static final SuggestionProvider<FabricClientCommandSource> BENCH_TRACKS_ARG2_SUGGESTIONS = (ctx, builder) -> {
        String arg1 = StringArgumentType.getString(ctx, "arg1").trim().toLowerCase(Locale.ROOT);
        String remaining = builder.getRemainingLowerCase();
        if ("isolated".equals(arg1) || "ablation".equals(arg1) || "marginal".equals(arg1)) {
            if ("auto-disable".startsWith(remaining)) {
                builder.suggest("auto-disable");
            }
        } else if (BorealiumBenchmark.Track.parse(arg1) != null) {
            for (String s : BENCH_TRACK_MODE_AND_OPTION_SUGGESTIONS) {
                if (s.startsWith(remaining)) {
                    builder.suggest(s);
                }
            }
        }
        return builder.buildFuture();
    };

    private static final SuggestionProvider<FabricClientCommandSource> BENCH_TRACKS_ARG3_SUGGESTIONS = (ctx, builder) -> {
        String arg1 = StringArgumentType.getString(ctx, "arg1").trim().toLowerCase(Locale.ROOT);
        String arg2 = StringArgumentType.getString(ctx, "arg2").trim().toLowerCase(Locale.ROOT);
        String remaining = builder.getRemainingLowerCase();
        if (BorealiumBenchmark.Track.parse(arg1) != null
                && ("isolated".equals(arg2) || "ablation".equals(arg2) || "marginal".equals(arg2))
                && "auto-disable".startsWith(remaining)) {
            builder.suggest("auto-disable");
        }
        return builder.buildFuture();
    };

    record ParsedBenchTracksArgs(
            boolean cancel,
            BorealiumBenchmark.Track track,
            BorealiumBenchmark.TrackBenchMode mode,
            boolean autoDisable,
            String errorMessage
    ) {
        boolean isError() {
            return errorMessage != null;
        }
    }

    static ParsedBenchTracksArgs parseBenchTracksArgs(String arg1, String arg2, String arg3) {
        if (arg1 == null) {
            return new ParsedBenchTracksArgs(false, null, BorealiumBenchmark.TrackBenchMode.ISOLATED, false, null);
        }
        String a1 = arg1.trim().toLowerCase(Locale.ROOT);
        if ("cancel".equals(a1)) {
            if (arg2 != null) {
                return new ParsedBenchTracksArgs(false, null, null, false,
                        "[Borealium Bench-Tracks] Unexpected option '" + arg2 + "' after 'cancel'.");
            }
            return new ParsedBenchTracksArgs(true, null, null, false, null);
        }
        if ("auto-disable".equals(a1)) {
            if (arg2 != null) {
                return new ParsedBenchTracksArgs(false, null, null, false,
                        "[Borealium Bench-Tracks] Unexpected option '" + arg2 + "' after 'auto-disable'.");
            }
            return new ParsedBenchTracksArgs(false, null, BorealiumBenchmark.TrackBenchMode.ISOLATED, true, null);
        }
        BorealiumBenchmark.TrackBenchMode topMode = parseModeToken(a1);
        if (topMode != null) {
            if (arg2 == null) {
                return new ParsedBenchTracksArgs(false, null, topMode, false, null);
            }
            String a2 = arg2.trim().toLowerCase(Locale.ROOT);
            if ("auto-disable".equals(a2) && arg3 == null) {
                return new ParsedBenchTracksArgs(false, null, topMode, true, null);
            }
            String bad = "auto-disable".equals(a2) ? arg3 : arg2;
            return new ParsedBenchTracksArgs(false, null, null, false,
                    "[Borealium Bench-Tracks] Unexpected option '" + bad + "'. Expected 'auto-disable'.");
        }

        BorealiumBenchmark.Track track = BorealiumBenchmark.Track.parse(a1);
        if (track == null) {
            return new ParsedBenchTracksArgs(false, null, null, false,
                    "[Borealium Bench-Tracks] Unknown track or option '" + arg1
                            + "'. Valid: isolated, ablation, marginal, auto-disable, cancel, t1..t8, p2vk, p2uma, p2sched, p2hiz, p2shader");
        }
        if (arg2 == null) {
            return new ParsedBenchTracksArgs(false, track, BorealiumBenchmark.TrackBenchMode.ISOLATED, false, null);
        }
        String a2 = arg2.trim().toLowerCase(Locale.ROOT);
        if ("auto-disable".equals(a2)) {
            if (arg3 != null) {
                return new ParsedBenchTracksArgs(false, null, null, false,
                        "[Borealium Bench-Tracks] Unexpected option '" + arg3 + "' after 'auto-disable'.");
            }
            return new ParsedBenchTracksArgs(false, track, BorealiumBenchmark.TrackBenchMode.ISOLATED, true, null);
        }
        BorealiumBenchmark.TrackBenchMode trackMode = parseModeToken(a2);
        if (trackMode == null) {
            return new ParsedBenchTracksArgs(false, null, null, false,
                    "[Borealium Bench-Tracks] Unknown option '" + arg2
                            + "'. Valid after track: isolated, ablation, marginal, auto-disable");
        }
        if (arg3 == null) {
            return new ParsedBenchTracksArgs(false, track, trackMode, false, null);
        }
        String a3 = arg3.trim().toLowerCase(Locale.ROOT);
        if ("auto-disable".equals(a3)) {
            return new ParsedBenchTracksArgs(false, track, trackMode, true, null);
        }
        return new ParsedBenchTracksArgs(false, null, null, false,
                "[Borealium Bench-Tracks] Unknown option '" + arg3 + "'. Expected 'auto-disable'.");
    }

    private static BorealiumBenchmark.TrackBenchMode parseModeToken(String token) {
        return switch (token) {
            case "isolated" -> BorealiumBenchmark.TrackBenchMode.ISOLATED;
            case "ablation", "marginal" -> BorealiumBenchmark.TrackBenchMode.ABLATION;
            default -> null;
        };
    }

    private static final BorealiumBenchmark.FeedbackSink CLIENT_CHAT_SINK = new BorealiumBenchmark.FeedbackSink() {
        @Override
        public void sendInfo(String message) {
            postToPlayerChat(message, ChatFormatting.AQUA);
        }

        @Override
        public void sendError(String message) {
            postToPlayerChat(message, ChatFormatting.RED);
        }
    };

    private BorealiumCommands() {}

    public static void register() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(buildRootCommand())
        );
    }

    static LiteralArgumentBuilder<FabricClientCommandSource> buildRootCommand() {
        return ClientCommands.literal("borealium")
                .then(ClientCommands.literal("bench")
                        .executes(ctx -> runBench(ctx.getSource()))
                        .then(ClientCommands.literal("cancel")
                                .executes(ctx -> cancelBench(ctx.getSource()))))
                .then(ClientCommands.literal("bench-tracks")
                        .executes(ctx -> runBenchTracks(
                                ctx.getSource(),
                                BorealiumBenchmark.TrackBenchMode.ISOLATED,
                                false,
                                null
                        ))
                        .then(ClientCommands.argument("arg1", StringArgumentType.word())
                                .suggests(BENCH_TRACKS_SUGGESTIONS)
                                .executes(ctx -> dispatchBenchTracks(
                                        ctx.getSource(),
                                        StringArgumentType.getString(ctx, "arg1"),
                                        null,
                                        null
                                ))
                                .then(ClientCommands.argument("arg2", StringArgumentType.word())
                                        .suggests(BENCH_TRACKS_ARG2_SUGGESTIONS)
                                        .executes(ctx -> dispatchBenchTracks(
                                                ctx.getSource(),
                                                StringArgumentType.getString(ctx, "arg1"),
                                                StringArgumentType.getString(ctx, "arg2"),
                                                null
                                        ))
                                        .then(ClientCommands.argument("arg3", StringArgumentType.word())
                                                .suggests(BENCH_TRACKS_ARG3_SUGGESTIONS)
                                                .executes(ctx -> dispatchBenchTracks(
                                                        ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "arg1"),
                                                        StringArgumentType.getString(ctx, "arg2"),
                                                        StringArgumentType.getString(ctx, "arg3")
                                                ))))))
                .then(ClientCommands.literal("isolate")
                        .then(ClientCommands.argument("track", StringArgumentType.word())
                                .suggests(TRACK_SUGGESTIONS)
                                .executes(ctx -> runIsolate(
                                        ctx.getSource(),
                                        StringArgumentType.getString(ctx, "track")))))
                .then(ClientCommands.literal("status")
                        .executes(ctx -> runStatus(ctx.getSource())))
                .then(ClientCommands.literal("toggle")
                        .executes(ctx -> runToggle(ctx.getSource())));
    }

    private static int runBench(FabricClientCommandSource source) {
        Path configDir = FabricLoader.getInstance().getConfigDir();
        boolean started = BorealiumBenchmark.INSTANCE.startBenchmark(configDir, CLIENT_CHAT_SINK);
        return started ? Command.SINGLE_SUCCESS : 0;
    }

    private static int runBenchTracks(
            FabricClientCommandSource source,
            BorealiumBenchmark.TrackBenchMode mode,
            boolean autoDisable,
            BorealiumBenchmark.Track singleTrack
    ) {
        Path configDir = FabricLoader.getInstance().getConfigDir();
        boolean started = (singleTrack != null)
                ? BorealiumBenchmark.INSTANCE.startTrackBenchmark(configDir, CLIENT_CHAT_SINK, singleTrack, mode, autoDisable)
                : BorealiumBenchmark.INSTANCE.startTrackBenchmark(configDir, CLIENT_CHAT_SINK, mode, autoDisable);
        return started ? Command.SINGLE_SUCCESS : 0;
    }

    private static int dispatchBenchTracks(
            FabricClientCommandSource source,
            String arg1,
            String arg2,
            String arg3
    ) {
        ParsedBenchTracksArgs parsed = parseBenchTracksArgs(arg1, arg2, arg3);
        if (parsed.isError()) {
            source.sendFeedback(Component.literal(parsed.errorMessage()).withStyle(ChatFormatting.RED));
            return 0;
        }
        if (parsed.cancel()) {
            return cancelBench(source);
        }
        return runBenchTracks(source, parsed.mode(), parsed.autoDisable(), parsed.track());
    }

    private static int runIsolate(FabricClientCommandSource source, String trackArg) {
        BorealiumBenchmark.FeedbackSink directSink = new BorealiumBenchmark.FeedbackSink() {
            @Override
            public void sendInfo(String message) {
                source.sendFeedback(Component.literal(message).withStyle(ChatFormatting.GREEN));
            }

            @Override
            public void sendError(String message) {
                source.sendFeedback(Component.literal(message).withStyle(ChatFormatting.RED));
            }
        };
        boolean ok = BorealiumBenchmark.INSTANCE.isolateTrack(trackArg, directSink);
        if (ok) {
            BorealiumF3Overlay.INSTANCE.invalidate();
        }
        return ok ? Command.SINGLE_SUCCESS : 0;
    }

    private static int cancelBench(FabricClientCommandSource source) {
        boolean cancelled = BorealiumBenchmark.INSTANCE.cancelBenchmark(CLIENT_CHAT_SINK);
        if (cancelled) {
            BorealiumF3Overlay.INSTANCE.invalidate();
        }
        return cancelled ? Command.SINGLE_SUCCESS : 0;
    }

    private static int runStatus(FabricClientCommandSource source) {
        BorealiumTelemetryGate.armStatusGraceWindow();
        UmaDetector.refreshActiveGpuName();
        BorealiumConfigView cfg = BorealiumServices.config();
        BorealiumMetrics m = BorealiumMetrics.INSTANCE;
        BorealiumBenchmark.FrametimeStats live = BorealiumBenchmark.INSTANCE.snapshotLiveStats();

        List<String> telemetry = new ArrayList<>(3);
        BorealiumF3Overlay.INSTANCE.appendLines(telemetry, System.nanoTime(), m, cfg);

        if (telemetry.isEmpty()) {
            source.sendFeedback(Component.literal(String.format(
                    Locale.ROOT,
                    "[Borealium] %s | Native: %s | Iris: %s",
                    cfg.enabled() ? "ON" : "OFF",
                    m.nativeLoaded() ? "OK" : "fallback",
                    m.irisShaderPackActive() ? "ON" : "off"
            )).withStyle(ChatFormatting.AQUA));
        } else {
            for (String line : telemetry) {
                source.sendFeedback(Component.literal(line).withStyle(ChatFormatting.AQUA));
            }
        }

        BorealiumBenchmark.Track isolated = BorealiumBenchmark.INSTANCE.activeIsolatedTrack();
        if (isolated != null) {
            source.sendFeedback(Component.literal(String.format(
                    Locale.ROOT,
                    "[Borealium] Active isolation: %s (%s)",
                    isolated.name(), isolated.description()
            )).withStyle(ChatFormatting.GOLD));
        }

        source.sendFeedback(Component.literal(String.format(
                Locale.ROOT,
                "[Borealium] GPU: %s | Telemetry: %s | Track CPU (us/frame): T5 cull %.1f | T6 hiz %.1f | T7 draw %.1f | T8 ent %.1f | Staging coalesced: %d",
                m.activeGpuName(),
                BorealiumTelemetryGate.isRecordingEnabled() ? "ACTIVE" : "gated-off",
                m.lastCullTimeNs.get() / 1_000.0,
                m.lastHiZTimeNs.get() / 1_000.0,
                m.lastDrawPrepTimeNs.get() / 1_000.0,
                m.lastEntityOptTimeNs.get() / 1_000.0,
                m.stagingCopiesCoalesced.get()
        )).withStyle(ChatFormatting.GRAY));

        int fbits = BorealiumServices.featureBits;
        boolean p2vkOn = (fbits & BorealiumServices.BIT_P2_VULKAN) != 0 && VulkanFastPathConfig.enabled;
        boolean p2umaOn = (fbits & BorealiumServices.BIT_P2_UMA) != 0;
        boolean p2schedOn = (fbits & BorealiumServices.BIT_P2_SCHED) != 0;
        boolean p2hizOn = (fbits & BorealiumServices.BIT_P2_HIZ) != 0 && SoftwareHiZController.isEnabled();
        boolean p2shaderOn = (fbits & BorealiumServices.BIT_P2_SHADER) != 0;
        SpirvDiskCache spvCache = SpirvDiskCache.defaultInstance();
        long spvHits = spvCache.hits();
        source.sendFeedback(Component.literal(String.format(
                Locale.ROOT,
                "[Borealium] Phase 2: vk2=%s%s | %s | %s | %s | %s | %s | %s | uma2=%s | sched2=%s | hiz2=%s (%s) | shader2=%s (fp16=%s, spv=%d/%d)",
                p2vkOn ? "ON" : "off",
                VulkanFastPathConfig.runtimeBarrierFallback ? "[fallback]" : "",
                DirectSwapchain.statusText(),
                EphemeralMainDepth.statusText(),
                DirectTerrainDraws.statusText(),
                DirectUmaUploads.statusText(),
                HudVignetteSkip.statusText(),
                GnetumSparseCompositeController.statusText(),
                p2umaOn ? "ON" : "off",
                p2schedOn ? "ON" : "off",
                p2hizOn ? "ON" : "off",
                SoftwareHiZController.getFsmState().name(),
                p2shaderOn ? "ON" : "off",
                Shader2Caps.isExplicitFloat16Active() ? "ON" : "off",
                spvHits,
                spvHits + spvCache.misses()
        )).withStyle(ChatFormatting.GRAY));

        if (live.sampleCount() > 0) {
            source.sendFeedback(Component.literal(String.format(
                    Locale.ROOT,
                    "[Borealium] Live (%d frames): %.1f avg FPS | 1%% low %.1f | 0.1%% low %.1f | p50 %.2f ms | p99 %.2f ms",
                    live.sampleCount(), live.meanFps(), live.onePercentLowFps(),
                    live.pointOnePercentLowFps(), live.p50Ms(), live.p99Ms()
            )).withStyle(ChatFormatting.GREEN));
        }

        BorealiumBenchmark.BenchmarkResult last = BorealiumBenchmark.INSTANCE.lastResult();
        if (last != null) {
            source.sendFeedback(Component.literal(String.format(
                    Locale.ROOT,
                    "[Borealium] Last A/B/B/A: %+.1f%% avg FPS, %+.1f%% 1%% low, %+.2f ms p99",
                    last.avgFpsDeltaPct(), last.onePercentLowDeltaPct(), last.p99DeltaMs()
            )).withStyle(ChatFormatting.YELLOW));
        }

        BorealiumBenchmark.TrackBenchResult lastTracks = BorealiumBenchmark.INSTANCE.lastTrackBenchResult();
        if (lastTracks != null) {
            long wins = lastTracks.tracks().stream()
                    .filter(e -> e.verdict() == BorealiumBenchmark.TrackVerdict.WIN).count();
            long losses = lastTracks.tracks().stream()
                    .filter(e -> e.verdict() == BorealiumBenchmark.TrackVerdict.LOSS).count();
            long noisy = lastTracks.tracks().stream()
                    .filter(e -> e.verdict() == BorealiumBenchmark.TrackVerdict.NOISY).count();
            source.sendFeedback(Component.literal(String.format(
                    Locale.ROOT,
                    "[Borealium] Last Bench-Tracks (%s): %d WIN, %d LOSS, %d NOISY (auto-disabled: %d)",
                    lastTracks.mode().cliName(), wins, losses, noisy, lastTracks.autoDisabledTracks().size()
            )).withStyle(ChatFormatting.YELLOW));
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int runToggle(FabricClientCommandSource source) {
        boolean nowEnabled = BorealiumBenchmark.INSTANCE.toggleEnabled();
        BorealiumF3Overlay.INSTANCE.invalidate();
        source.sendFeedback(Component.literal(
                "[Borealium] Optimizations toggled " + (nowEnabled ? "ON" : "OFF")
        ).withStyle(nowEnabled ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
        return Command.SINGLE_SUCCESS;
    }

    private static void postToPlayerChat(String message, ChatFormatting color) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.sendSystemMessage(Component.literal(message).withStyle(color));
            }
        });
    }
}
