package org.aurora.borealium.cpuopt;

import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandler;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRendering;
import net.fabricmc.fabric.impl.client.rendering.fluid.FluidRenderingImpl;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

/**
 * Thread-local allocation cache eliminating per-fluid-block {@link ScopedValue.Carrier} and
 * capturing {@link Runnable} allocations in Fabric API's {@code FluidRenderingImpl}.
 *
 * <ul>
 *   <li>For {@code FluidRenderingImpl.render}/{@code renderDefault}: replaces the private
 *       {@code CURRENT_DEFAULT_RENDERER} {@code ScopedValue} binding with a stack-saved per-thread
 *       slot offering identical dynamic scoping (including arbitrary nesting, exception unwinding,
 *       and clean unbinding during fall-through calls) with zero heap allocations.</li>
 *   <li>For {@code FluidRenderingImpl.renderVanillaDefault}: reuses a single immutable
 *       {@link ScopedValue.Carrier} for the public {@code IS_RENDERING_VANILLA_DEFAULT} key
 *       alongside a per-thread reusable {@link Runnable} (with save/restore and reference cleanup
 *       in {@code finally}), so third-party listeners checking
 *       {@code IS_RENDERING_VANILLA_DEFAULT.isBound()} observe exact vanilla behavior with zero
 *       {@code Carrier} or lambda allocations.</li>
 * </ul>
 */
public final class FluidRenderScopedCache {
    private static final ScopedValue.Carrier VANILLA_DEFAULT_CARRIER =
            ScopedValue.where(FluidRenderingImpl.IS_RENDERING_VANILLA_DEFAULT, null);

    private static final ThreadLocal<Slot> SLOTS = ThreadLocal.withInitial(Slot::new);

    private FluidRenderScopedCache() {}

    public static Slot currentSlot() {
        return SLOTS.get();
    }

    /**
     * Executes {@code handler.renderFluid(...)} with {@code defaultRenderer} dynamically bound
     * on the current thread, restoring any outer binding on normal return or exception.
     */
    public static void renderWithDefault(
            FluidRenderer renderer,
            FluidRenderHandler handler,
            BlockAndTintGetter view,
            BlockPos pos,
            FluidRenderer.Output output,
            BlockState blockState,
            FluidState fluidState,
            FluidRendering.DefaultRenderer defaultRenderer) {
        Slot slot = SLOTS.get();
        FluidRendering.DefaultRenderer prev = slot.currentDefaultRenderer;
        boolean prevBound = slot.hasDefaultRenderer;
        slot.currentDefaultRenderer = defaultRenderer;
        slot.hasDefaultRenderer = true;
        try {
            handler.renderFluid(renderer, pos, view, output, blockState, fluidState);
        } finally {
            slot.currentDefaultRenderer = prev;
            slot.hasDefaultRenderer = prevBound;
        }
    }

    /**
     * Suspends any active thread-local {@code DefaultRenderer} binding prior to delegating a
     * fall-through {@code FluidRenderingImpl.render} call to Fabric's original implementation
     * (e.g., when Borealium is disabled mid-call or {@code defaultRenderer == null}), returning
     * the suspended binding (or {@code null} if none was active) to pass to
     * {@link #restoreActiveDefault(FluidRendering.DefaultRenderer)} in a {@code finally} block.
     */
    public static FluidRendering.DefaultRenderer suspendActiveDefault() {
        Slot slot = SLOTS.get();
        if (!slot.hasDefaultRenderer) {
            return null;
        }
        FluidRendering.DefaultRenderer prev = slot.currentDefaultRenderer;
        slot.currentDefaultRenderer = null;
        slot.hasDefaultRenderer = false;
        return prev;
    }

    /**
     * Restores a binding previously suspended by {@link #suspendActiveDefault()}.
     */
    public static void restoreActiveDefault(FluidRendering.DefaultRenderer suspended) {
        if (suspended == null) {
            return;
        }
        Slot slot = SLOTS.get();
        slot.currentDefaultRenderer = suspended;
        slot.hasDefaultRenderer = true;
    }

    /**
     * Invokes the thread-local active {@link FluidRendering.DefaultRenderer} if bound by
     * {@link #renderWithDefault}. Returns {@code true} if handled, {@code false} if unbound
     * (caller should fall through to vanilla {@code FluidRenderingImpl.renderDefault}).
     */
    public static boolean tryRenderActiveDefault(
            FluidRenderer renderer,
            FluidRenderHandler handler,
            BlockAndTintGetter view,
            BlockPos pos,
            FluidRenderer.Output output,
            BlockState blockState,
            FluidState fluidState) {
        Slot slot = SLOTS.get();
        if (!slot.hasDefaultRenderer) {
            return false;
        }
        FluidRendering.DefaultRenderer active = slot.currentDefaultRenderer;
        if (active == null) {
            return false;
        }
        active.render(renderer, handler, view, pos, output, blockState, fluidState);
        return true;
    }

    /**
     * Executes {@code renderer.tesselate(...)} under the cached {@code IS_RENDERING_VANILLA_DEFAULT}
     * {@link ScopedValue.Carrier} using a reusable per-thread {@link Runnable} with full nested
     * save/restore and reference clearing.
     */
    public static void renderVanillaDefaultCached(
            FluidRenderer renderer,
            BlockAndTintGetter view,
            BlockPos pos,
            FluidRenderer.Output output,
            BlockState blockState,
            FluidState fluidState) {
        VanillaDefaultRunner runner = SLOTS.get().vanillaRunner;
        FluidRenderer prevRenderer = runner.renderer;
        BlockAndTintGetter prevView = runner.view;
        BlockPos prevPos = runner.pos;
        FluidRenderer.Output prevOutput = runner.output;
        BlockState prevBlockState = runner.blockState;
        FluidState prevFluidState = runner.fluidState;

        runner.renderer = renderer;
        runner.view = view;
        runner.pos = pos;
        runner.output = output;
        runner.blockState = blockState;
        runner.fluidState = fluidState;
        try {
            VANILLA_DEFAULT_CARRIER.run(runner);
        } finally {
            runner.renderer = prevRenderer;
            runner.view = prevView;
            runner.pos = prevPos;
            runner.output = prevOutput;
            runner.blockState = prevBlockState;
            runner.fluidState = prevFluidState;
        }
    }

    public static final class Slot {
        FluidRendering.DefaultRenderer currentDefaultRenderer;
        boolean hasDefaultRenderer;
        final VanillaDefaultRunner vanillaRunner = new VanillaDefaultRunner();

        public boolean isBound() {
            return hasDefaultRenderer;
        }

        public FluidRendering.DefaultRenderer activeDefaultRenderer() {
            return currentDefaultRenderer;
        }
    }

    static final class VanillaDefaultRunner implements Runnable {
        FluidRenderer renderer;
        BlockAndTintGetter view;
        BlockPos pos;
        FluidRenderer.Output output;
        BlockState blockState;
        FluidState fluidState;

        @Override
        public void run() {
            this.renderer.tesselate(this.view, this.pos, this.output, this.blockState, this.fluidState);
        }
    }
}
