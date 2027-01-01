package org.aurora.borealium.vk2;

import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceList;

/**
 * Lightweight thread-local pool of {@link ReferenceArrayList} instances used for
 * {@code VulkanRenderPass.uniforms}, eliminating per-render-pass heap array allocation
 * across dozens of passes per frame.
 */
public final class RenderPassUniformListPool {
    private static final int MAX_POOLED = 16;
    private static final int MAX_RETAINED_CAPACITY = 128;

    private static final ThreadLocal<RenderPassUniformListPool> LOCAL =
            ThreadLocal.withInitial(RenderPassUniformListPool::new);

    @SuppressWarnings("unchecked")
    private final ReferenceArrayList<Object>[] pool = new ReferenceArrayList[MAX_POOLED];
    private int count = 0;

    private RenderPassUniformListPool() {
    }

    public static ReferenceArrayList<Object> borrow() {
        RenderPassUniformListPool p = LOCAL.get();
        if (p.count > 0) {
            int idx = --p.count;
            ReferenceArrayList<Object> list = p.pool[idx];
            p.pool[idx] = null;
            if (list != null) {
                list.clear();
                return list;
            }
        }
        return new ReferenceArrayList<>(8);
    }

    public static void recycle(ReferenceList<Object> list) {
        if (!(list instanceof ReferenceArrayList<Object> ral)) {
            return;
        }
        int sz = ral.size();
        ral.clear();
        if (sz > MAX_RETAINED_CAPACITY) {
            return;
        }
        RenderPassUniformListPool p = LOCAL.get();
        if (p.count < MAX_POOLED) {
            p.pool[p.count++] = ral;
        }
    }

    public static void clearLocal() {
        RenderPassUniformListPool p = LOCAL.get();
        for (int i = 0; i < p.count; i++) {
            p.pool[i] = null;
        }
        p.count = 0;
    }
}
