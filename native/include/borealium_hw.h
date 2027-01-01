#ifndef BOREALIUM_HW_H
#define BOREALIUM_HW_H

#include "borealium_common.h"

#ifdef __cplusplus
extern "C" {
#endif

/* Populate out_info with detected host topology, Apple Silicon SoC, P/E core masks, and UMA/NEON flags. */
void borealium_hw_detect(BorealiumHwInfo *out_info);

/* Testable variant allowing custom device-tree, CPU sysfs, and cpuinfo root paths. */
void borealium_hw_detect_from_paths(const char *dt_root,
                                    const char *cpu_root,
                                    const char *cpuinfo_path,
                                    BorealiumHwInfo *out_info);

/* Returns cached singleton hardware profile (detects lazily on first call, thread-safe). */
const BorealiumHwInfo *borealium_hw_get_cached(void);

/* Pin current thread to the given 64-bit CPU bitmask. Returns 0 on success, negative errno on failure. */
int borealium_hw_pin_current_thread_mask(uint64_t cpu_mask);

/* Pin current thread to detected P-cores (safe no-op returning 0 if unavailable or p_cores == 0). */
int borealium_hw_pin_current_thread_p_cores(void);

/* Pin current thread to detected E-cores (safe no-op returning 0 if unavailable or e_cores == 0). */
int borealium_hw_pin_current_thread_e_cores(void);

/* Pin current thread to a single CPU ID (0..63). Returns 0 on success, negative errno on failure. */
int borealium_hw_pin_current_thread_core(int cpu_id);

/* Read current thread affinity bitmask (bits 0..63). Returns 0 on success, negative errno on failure. */
int borealium_hw_get_current_thread_mask(uint64_t *out_mask);

/* Helper: construct 64-bit mask from lo/hi 32-bit fields. */
static inline uint64_t borealium_hw_mask64(uint32_t lo, uint32_t hi) {
    return ((uint64_t)hi << 32) | (uint64_t)lo;
}

/* ==================== Multi-Cluster L2 Topology (Wave 2C) ==================== */

#define BOREALIUM_MAX_P_CLUSTERS 8u

/*
 * Multi-cluster L2 topology discovered dynamically from Linux sysfs
 * (cache/index2/shared_cpu_list, topology/cluster_cpus_list, cpufreq/related_cpus)
 * combined with per-CPU capacity partitioning.
 * Example (Apple M4 Max J616C, 14-core 10P+4E):
 *   P0: cpu0,5-8  (0x01E1, 5 cores, 16 MiB shared L2)
 *   E0: cpu1-4    (0x001E, 4 cores,  4 MiB shared L2)
 *   P1: cpu9-13   (0x3E00, 5 cores, 16 MiB shared L2)
 */
typedef struct {
    uint32_t abi_version;
    uint32_t total_cores;
    uint32_t p_cores;
    uint32_t e_cores;
    uint32_t p_cluster_count;
    uint64_t p_cluster_masks[BOREALIUM_MAX_P_CLUSTERS];
    uint32_t p_cluster_counts[BOREALIUM_MAX_P_CLUSTERS];
    uint64_t e_cluster_mask;
    uint32_t e_cluster_count;
    uint64_t all_online_mask;
    int32_t  render_core_id;
    uint8_t  is_heterogeneous;
    uint8_t  is_apple_silicon;
    uint8_t  has_distinct_p_clusters;
} BorealiumClusterTopology;

/* Detect multi-cluster L2 topology on the live host. */
void borealium_hw_detect_clusters(BorealiumClusterTopology *out_topo);

/* Testable variant allowing custom device-tree, CPU sysfs, and cpuinfo root paths. */
void borealium_hw_detect_clusters_from_paths(const char *dt_root,
                                             const char *cpu_root,
                                             const char *cpuinfo_path,
                                             BorealiumClusterTopology *out_topo);

/* Returns cached singleton multi-cluster topology (lazy, thread-safe). */
const BorealiumClusterTopology *borealium_hw_get_cached_clusters(void);

/* Set calling thread's Linux nice value (clamped to [-20, 19]). Returns 0 or -errno. */
int borealium_hw_set_thread_nice(int nice_val);

/* Switch calling thread to SCHED_BATCH (unprivileged throughput scheduling). Returns 0 or -errno. */
int borealium_hw_set_thread_batch(void);

/* Set calling thread's PR_SET_TIMERSLACK in nanoseconds (>= 1). Returns 0 or -errno. */
int borealium_hw_set_timerslack_ns(uint64_t ns);

#ifdef __cplusplus
}
#endif

#endif /* BOREALIUM_HW_H */
