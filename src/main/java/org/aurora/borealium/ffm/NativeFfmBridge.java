package org.aurora.borealium.ffm;

import org.aurora.borealium.api.BorealiumNative;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Optional;

/**
 * Java 25 Panama FFM native bridge binding Borealium's hot C/NEON entry points with
 * {@link Linker.Option#critical(boolean) Linker.Option.critical(false)} for bounded,
 * non-blocking, zero-allocation off-heap kernels (&lt; 50 us) and normal FFM downcalls for
 * potentially longer passes (greedy-mesh, Wayland protocol roundtrips) to protect ZGC
 * time-to-safepoint (TTSP).
 *
 * <p>Falls back cleanly to JNI when native libraries or restricted FFM access are unavailable.</p>
 */
public final class NativeFfmBridge {
    /* BorealiumCullJob byte offsets (128-byte aligned off-heap struct matching neon_cull.c) */
    public static final long CULL_JOB_SIZE          = 128L;
    public static final long CULL_OFF_MIN_X         = 0L;
    public static final long CULL_OFF_MIN_Y         = 8L;
    public static final long CULL_OFF_MIN_Z         = 16L;
    public static final long CULL_OFF_MAX_X         = 24L;
    public static final long CULL_OFF_MAX_Y         = 32L;
    public static final long CULL_OFF_MAX_Z         = 40L;
    public static final long CULL_OFF_FRUSTUM       = 48L;
    public static final long CULL_OFF_HIZ           = 56L;
    public static final long CULL_OFF_OUT_INDICES   = 64L;
    public static final long CULL_OFF_SCRATCH       = 72L;
    public static final long CULL_OFF_STATS         = 80L;
    public static final long CULL_OFF_SCRATCH_BYTES = 88L;
    public static final long CULL_OFF_COUNT         = 96L;
    public static final long CULL_OFF_CAM_X         = 100L;
    public static final long CULL_OFF_CAM_Y         = 104L;
    public static final long CULL_OFF_CAM_Z         = 108L;
    public static final long CULL_OFF_FOG_DIST      = 112L;
    public static final long CULL_OFF_FLAGS         = 116L;
    public static final long CULL_OFF_CIRCULAR_RD   = 120L;

    /* BorealiumMeshJob byte offsets (256-byte aligned off-heap struct matching neon_quad_opt.c) */
    public static final long MESH_JOB_SIZE          = 256L;
    public static final long MESH_OFF_VERTEX_PTR    = 0L;
    public static final long MESH_OFF_VERTEX_BYTES  = 8L;
    public static final long MESH_OFF_SCRATCH_PTR   = 16L;
    public static final long MESH_OFF_SCRATCH_BYTES = 24L;
    public static final long MESH_OFF_SEG_LEN       = 32L;
    public static final long MESH_OFF_FLAGS         = 36L;
    public static final long MESH_OFF_SEGMENTS      = 40L;  /* 14 * 4 = 56 B [40..95] */
    public static final long MESH_OFF_OUT_BOUNDS    = 96L;  /* 6 * 4 = 24 B  [96..119] */
    public static final long MESH_OFF_OUT_STATS     = 120L; /* 4 * 4 = 16 B  [120..135] */

    private static final boolean FFM_AVAILABLE;
    private static final boolean MEMORY_SEGMENT_REINTERPRET_OK;

    private static final MethodHandle MH_CULL_AND_SORT_JOB;
    private static final MethodHandle MH_RADIX_SORT_F2B;
    private static final MethodHandle MH_OPTIMIZE_MESH_CRITICAL;
    private static final MethodHandle MH_OPTIMIZE_MESH_NORMAL;
    private static final MethodHandle MH_UMA_STREAM_COPY_NT128;
    private static final MethodHandle MH_UMA_ZERO;
    private static final MethodHandle MH_VK_CMD_STREAM_CRITICAL;
    private static final MethodHandle MH_VK_CMD_STREAM_NORMAL;
    private static final MethodHandle MH_WAYLAND_ATTACH;
    private static final MethodHandle MH_WAYLAND_UPDATE;
    private static final MethodHandle MH_WAYLAND_DETACH;

    static {
        boolean reinterpretOk = false;
        try {
            MemorySegment.ofAddress(0L).reinterpret(0L);
            reinterpretOk = true;
        } catch (Throwable ignored) {
            reinterpretOk = false;
        }
        MEMORY_SEGMENT_REINTERPRET_OK = reinterpretOk;

        MethodHandle mhCull = null;
        MethodHandle mhRadix = null;
        MethodHandle mhMeshCrit = null;
        MethodHandle mhMeshNorm = null;
        MethodHandle mhUmaNt128 = null;
        MethodHandle mhUmaZero = null;
        MethodHandle mhCmdStreamCrit = null;
        MethodHandle mhCmdStreamNorm = null;
        MethodHandle mhWaylandAttach = null;
        MethodHandle mhWaylandUpdate = null;
        MethodHandle mhWaylandDetach = null;

        if (BorealiumNative.ensureLoaded()) {
            try {
                Linker linker = Linker.nativeLinker();
                SymbolLookup lookup = SymbolLookup.loaderLookup();
                Linker.Option criticalOffHeap = Linker.Option.critical(false);

                Optional<MemorySegment> cullSym = lookup.find("borealium_cull_and_sort_job");
                if (cullSym.isPresent()) {
                    mhCull = linker.downcallHandle(
                            cullSym.get(),
                            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
                            criticalOffHeap
                    );
                }

                Optional<MemorySegment> radixSym = lookup.find("borealium_radix_sort_front_to_back");
                if (radixSym.isPresent()) {
                    mhRadix = linker.downcallHandle(
                            radixSym.get(),
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_LONG
                            ),
                            criticalOffHeap
                    );
                }

                Optional<MemorySegment> meshSym = lookup.find("borealium_optimize_section_mesh_job");
                if (meshSym.isPresent()) {
                    FunctionDescriptor meshDesc = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS);
                    mhMeshCrit = linker.downcallHandle(meshSym.get(), meshDesc, criticalOffHeap);
                    mhMeshNorm = linker.downcallHandle(meshSym.get(), meshDesc);
                }

                Optional<MemorySegment> umaSym = lookup.find("borealium_uma_stream_copy_nt128");
                if (umaSym.isPresent()) {
                    mhUmaNt128 = linker.downcallHandle(
                            umaSym.get(),
                            FunctionDescriptor.ofVoid(
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_LONG
                            ),
                            criticalOffHeap
                    );
                }
            } catch (Throwable ignored) {
                mhCull = null;
                mhRadix = null;
                mhMeshCrit = null;
                mhMeshNorm = null;
                mhUmaNt128 = null;
            }

            // Resolve borealium_uma_zero independently so older native binaries stay compatible.
            try {
                Linker linker = Linker.nativeLinker();
                SymbolLookup lookup = SymbolLookup.loaderLookup();
                Linker.Option criticalOffHeap = Linker.Option.critical(false);
                Optional<MemorySegment> umaZeroSym = lookup.find("borealium_uma_zero");
                if (umaZeroSym.isPresent()) {
                    mhUmaZero = linker.downcallHandle(
                            umaZeroSym.get(),
                            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG),
                            criticalOffHeap
                    );
                }
            } catch (Throwable ignored) {
                mhUmaZero = null;
            }

            // Resolve the Vulkan command-stream symbol independently so a missing or mismatched
            // symbol in an older native .so never disables unrelated NEON/UMA kernels.
            try {
                Linker linker = Linker.nativeLinker();
                SymbolLookup lookup = SymbolLookup.loaderLookup();
                Linker.Option criticalOffHeap = Linker.Option.critical(false);
                Optional<MemorySegment> cmdStreamSym = lookup.find("borealium_vk_cmd_stream_execute");
                if (cmdStreamSym.isPresent()) {
                    FunctionDescriptor cmdDesc = FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT
                    );
                    mhCmdStreamCrit = linker.downcallHandle(cmdStreamSym.get(), cmdDesc, criticalOffHeap);
                    mhCmdStreamNorm = linker.downcallHandle(cmdStreamSym.get(), cmdDesc);
                }
            } catch (Throwable ignored) {
                mhCmdStreamCrit = null;
                mhCmdStreamNorm = null;
            }

            // Resolve Wayland direct-scanout / wp_content_type_v1 symbols independently (normal FFM
            // downcalls because attach performs a blocking wl_display_roundtrip_queue).
            try {
                Linker linker = Linker.nativeLinker();
                SymbolLookup lookup = SymbolLookup.loaderLookup();
                Optional<MemorySegment> attachSym = lookup.find("borealium_wayland_attach_surface");
                Optional<MemorySegment> updateSym = lookup.find("borealium_wayland_update_surface");
                Optional<MemorySegment> detachSym = lookup.find("borealium_wayland_detach_surface");
                if (attachSym.isPresent() && updateSym.isPresent() && detachSym.isPresent()) {
                    mhWaylandAttach = linker.downcallHandle(
                            attachSym.get(),
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS
                            )
                    );
                    mhWaylandUpdate = linker.downcallHandle(
                            updateSym.get(),
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT
                            )
                    );
                    mhWaylandDetach = linker.downcallHandle(
                            detachSym.get(),
                            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
                    );
                }
            } catch (Throwable ignored) {
                mhWaylandAttach = null;
                mhWaylandUpdate = null;
                mhWaylandDetach = null;
            }
        }

        MH_CULL_AND_SORT_JOB = mhCull;
        MH_RADIX_SORT_F2B = mhRadix;
        MH_OPTIMIZE_MESH_CRITICAL = mhMeshCrit;
        MH_OPTIMIZE_MESH_NORMAL = mhMeshNorm;
        MH_UMA_STREAM_COPY_NT128 = mhUmaNt128;
        MH_UMA_ZERO = mhUmaZero;
        MH_VK_CMD_STREAM_CRITICAL = mhCmdStreamCrit;
        MH_VK_CMD_STREAM_NORMAL = mhCmdStreamNorm;
        MH_WAYLAND_ATTACH = mhWaylandAttach;
        MH_WAYLAND_UPDATE = mhWaylandUpdate;
        MH_WAYLAND_DETACH = mhWaylandDetach;
        FFM_AVAILABLE = (mhCull != null && mhRadix != null && mhMeshCrit != null && mhMeshNorm != null
                && mhUmaNt128 != null && mhCmdStreamCrit != null && mhCmdStreamNorm != null);
    }

    private NativeFfmBridge() {}

    public static boolean isAvailable() {
        return FFM_AVAILABLE;
    }

    public static boolean isCullAvailable() {
        return MH_CULL_AND_SORT_JOB != null;
    }

    public static boolean isRadixSortAvailable() {
        return MH_RADIX_SORT_F2B != null;
    }

    public static boolean isMeshAvailable() {
        return MH_OPTIMIZE_MESH_CRITICAL != null && MH_OPTIMIZE_MESH_NORMAL != null;
    }

    public static boolean isUmaNt128Available() {
        return MH_UMA_STREAM_COPY_NT128 != null;
    }

    public static boolean isUmaZeroAvailable() {
        return MH_UMA_ZERO != null;
    }

    public static boolean isVkCmdStreamAvailable() {
        return MH_VK_CMD_STREAM_CRITICAL != null && MH_VK_CMD_STREAM_NORMAL != null;
    }

    public static boolean isWaylandContentTypeAvailable() {
        return MH_WAYLAND_ATTACH != null && MH_WAYLAND_UPDATE != null && MH_WAYLAND_DETACH != null;
    }

    public static boolean isMemorySegmentCopySupported() {
        return MEMORY_SEGMENT_REINTERPRET_OK;
    }

    public static int cullAndSortJob(MemorySegment jobSeg) {
        try {
            return (int) MH_CULL_AND_SORT_JOB.invokeExact(jobSeg);
        } catch (Throwable t) {
            throw new RuntimeException("FFM borealium_cull_and_sort_job failed", t);
        }
    }

    public static int radixSortFrontToBack(
            int count,
            MemorySegment distSqSeg,
            MemorySegment outIndicesSeg,
            MemorySegment scratchSeg,
            long scratchBytes
    ) {
        try {
            return (int) MH_RADIX_SORT_F2B.invokeExact(count, distSqSeg, outIndicesSeg, scratchSeg, scratchBytes);
        } catch (Throwable t) {
            throw new RuntimeException("FFM borealium_radix_sort_front_to_back failed", t);
        }
    }

    public static int optimizeMeshJob(MemorySegment jobSeg, boolean useCritical) {
        try {
            if (useCritical) {
                return (int) MH_OPTIMIZE_MESH_CRITICAL.invokeExact(jobSeg);
            }
            return (int) MH_OPTIMIZE_MESH_NORMAL.invokeExact(jobSeg);
        } catch (Throwable t) {
            throw new RuntimeException("FFM borealium_optimize_section_mesh_job failed", t);
        }
    }

    public static void umaStreamCopyNt128(MemorySegment dstSeg, MemorySegment srcSeg, long len) {
        try {
            MH_UMA_STREAM_COPY_NT128.invokeExact(dstSeg, srcSeg, len);
        } catch (Throwable t) {
            throw new RuntimeException("FFM borealium_uma_stream_copy_nt128 failed", t);
        }
    }

    public static void umaZero(MemorySegment dstSeg, long len) {
        try {
            MH_UMA_ZERO.invokeExact(dstSeg, len);
        } catch (Throwable t) {
            throw new RuntimeException("FFM borealium_uma_zero failed", t);
        }
    }

    /**
     * Production hot path: executes a bounded off-heap Vulkan command stream through a
     * {@code Linker.Option.critical(false)} Panama FFM downcall with zero JNI overhead.
     *
     * <p>Callers must only pass real native Vulkan C function pointers in {@code dispatchTable}
     * (never Java upcall stubs, which are disallowed under {@code critical(false)}).</p>
     */
    public static int executeVkCmdStream(
            MemorySegment cmdBuf,
            MemorySegment dispatchTable,
            MemorySegment stream,
            int byteLen
    ) {
        try {
            return (int) MH_VK_CMD_STREAM_CRITICAL.invokeExact(cmdBuf, dispatchTable, stream, byteLen);
        } catch (Throwable t) {
            throw new RuntimeException("FFM borealium_vk_cmd_stream_execute (critical) failed", t);
        }
    }

    /**
     * Non-critical Panama FFM downcall into {@code borealium_vk_cmd_stream_execute}.
     * Permits Java {@code Linker.upcallStub} mock dispatch tables during unit testing.
     */
    public static int executeVkCmdStreamNonCritical(
            MemorySegment cmdBuf,
            MemorySegment dispatchTable,
            MemorySegment stream,
            int byteLen
    ) {
        try {
            return (int) MH_VK_CMD_STREAM_NORMAL.invokeExact(cmdBuf, dispatchTable, stream, byteLen);
        } catch (Throwable t) {
            throw new RuntimeException("FFM borealium_vk_cmd_stream_execute (normal) failed", t);
        }
    }

    public static int waylandAttachSurface(
            MemorySegment wlDisplay,
            MemorySegment wlSurface,
            int contentType,
            int opaqueW,
            int opaqueH,
            int flags,
            MemorySegment outHandlePtr
    ) {
        try {
            return (int) MH_WAYLAND_ATTACH.invokeExact(
                    wlDisplay, wlSurface, contentType, opaqueW, opaqueH, flags, outHandlePtr);
        } catch (Throwable t) {
            throw new RuntimeException("FFM borealium_wayland_attach_surface failed", t);
        }
    }

    public static int waylandUpdateSurface(
            MemorySegment handle,
            int contentType,
            int opaqueW,
            int opaqueH,
            int flags
    ) {
        try {
            return (int) MH_WAYLAND_UPDATE.invokeExact(handle, contentType, opaqueW, opaqueH, flags);
        } catch (Throwable t) {
            throw new RuntimeException("FFM borealium_wayland_update_surface failed", t);
        }
    }

    public static void waylandDetachSurface(MemorySegment handle) {
        try {
            MH_WAYLAND_DETACH.invokeExact(handle);
        } catch (Throwable t) {
            throw new RuntimeException("FFM borealium_wayland_detach_surface failed", t);
        }
    }
}
