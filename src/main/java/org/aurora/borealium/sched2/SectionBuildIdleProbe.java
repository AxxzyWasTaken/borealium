package org.aurora.borealium.sched2;

/**
 * Duck interface implemented by Sodium's {@code RenderSectionManager} via Mixin so
 * {@code BorealiumBenchmark} can observe true terrain-remesh quiescence across render-list
 * invalidation, async cull tasks, deferred/important rebuild queues, busy worker threads,
 * and pending upload results without reflection or direct mixin references.
 */
public interface SectionBuildIdleProbe {
    /**
     * @return {@code true} only when no graph/render-list update, async cull task, deferred or
     *     important section rebuild task, queued/in-flight chunk builder job, or un-uploaded build
     *     result remains pending.
     */
    boolean borealium$isMeshRebuildIdle();
}
