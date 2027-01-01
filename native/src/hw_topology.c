#define _GNU_SOURCE
#include "borealium_hw.h"

#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#if defined(__linux__)
#include <sys/prctl.h>
#include <sys/resource.h>
#endif

#if defined(__linux__) && defined(__aarch64__)
#include <sys/auxv.h>
#ifndef HWCAP_ASIMD
#define HWCAP_ASIMD (1UL << 1)
#endif
#endif

#define MAX_PROBED_CPUS 256
#define DT_BUF_SIZE     1024
#define PATH_BUF_SIZE   512

typedef struct {
    const char *compat;
    const char *soc_name;
} AppleSocEntry;

static const AppleSocEntry APPLE_SOC_TABLE[] = {
    /* M1 family */
    { "apple,t8103", "Apple M1" },
    { "apple,t6000", "Apple M1 Pro" },
    { "apple,t6001", "Apple M1 Max" },
    { "apple,t6002", "Apple M1 Ultra" },
    /* M2 family */
    { "apple,t8112", "Apple M2" },
    { "apple,t6020", "Apple M2 Pro" },
    { "apple,t6021", "Apple M2 Max" },
    { "apple,t6022", "Apple M2 Ultra" },
    /* M3 family */
    { "apple,t8122", "Apple M3" },
    { "apple,t6030", "Apple M3 Pro" },
    { "apple,t6031", "Apple M3 Max" },
    { "apple,t6034", "Apple M3 Ultra" },
    /* M4 family */
    { "apple,t8132", "Apple M4" },
    { "apple,t6040", "Apple M4 Pro" },
    { "apple,t6041", "Apple M4 Max" },
    { "apple,t6042", "Apple M4 Ultra" },
    /* M5 family */
    { "apple,t8142", "Apple M5" },
    { "apple,t6050", "Apple M5 Pro" },
    { "apple,t6051", "Apple M5 Max" },
    { "apple,t6052", "Apple M5 Ultra" },
};

static const char *const ARM64_UMA_COMPAT_PREFIXES[] = {
    "apple,",
    "qcom,",
    "rockchip,",
    "amlogic,",
    "mediatek,",
    "brcm,",
    "nvidia,tegra",
    "allwinner,",
    "samsung,exynos",
    "asahi",
    "aurora",
};

static int read_file_raw(const char *path, char *buf, size_t buf_size, size_t *out_len) {
    if (path == NULL || buf == NULL || buf_size < 2) {
        return -EINVAL;
    }
    FILE *fp = fopen(path, "rb");
    if (fp == NULL) {
        return -errno;
    }
    size_t n = fread(buf, 1, buf_size - 1, fp);
    int err = ferror(fp) ? -EIO : 0;
    fclose(fp);
    if (err != 0) {
        return err;
    }
    buf[n] = '\0';
    if (out_len != NULL) {
        *out_len = n;
    }
    return 0;
}

static int read_uint64_file(const char *path, uint64_t *out_val) {
    char buf[64];
    size_t len = 0;
    int rc = read_file_raw(path, buf, sizeof(buf), &len);
    if (rc != 0 || len == 0) {
        return rc != 0 ? rc : -ENODATA;
    }
    char *p = buf;
    while (*p != '\0' && isspace((unsigned char)*p)) {
        p++;
    }
    if (*p == '\0' || *p == '-') {
        return -EINVAL;
    }
    errno = 0;
    char *end = NULL;
    unsigned long long val = strtoull(p, &end, 10);
    if (errno == ERANGE || end == p) {
        return -EINVAL;
    }
    *out_val = (uint64_t)val;
    return 0;
}

static void copy_trimmed_string(char *dst, size_t dst_size, const char *src) {
    if (dst == NULL || dst_size == 0) {
        return;
    }
    if (src == NULL) {
        dst[0] = '\0';
        return;
    }
    while (*src != '\0' && isspace((unsigned char)*src)) {
        src++;
    }
    size_t len = strlen(src);
    while (len > 0 && isspace((unsigned char)src[len - 1])) {
        len--;
    }
    if (len >= dst_size) {
        len = dst_size - 1;
    }
    memcpy(dst, src, len);
    dst[len] = '\0';
}

static int read_cpuinfo_model_name(const char *cpuinfo_path, char *out_buf, size_t out_size) {
    if (cpuinfo_path == NULL || out_buf == NULL || out_size == 0) {
        return -EINVAL;
    }
    FILE *fp = fopen(cpuinfo_path, "r");
    if (fp == NULL) {
        return -errno;
    }
    char line[256];
    int found = 0;
    while (fgets(line, (int)sizeof(line), fp) != NULL) {
        if (strncmp(line, "model name", 10) == 0 || strncmp(line, "Model", 5) == 0) {
            char *colon = strchr(line, ':');
            if (colon != NULL) {
                copy_trimmed_string(out_buf, out_size, colon + 1);
                if (out_buf[0] != '\0') {
                    found = 1;
                    break;
                }
            }
        }
    }
    fclose(fp);
    return found ? 0 : -ENOENT;
}

static void detect_soc_and_platform(const char *dt_root,
                                    const char *cpuinfo_path,
                                    uint8_t is_arm64,
                                    uint8_t *out_is_apple,
                                    uint8_t *out_is_uma,
                                    char *out_soc_name,
                                    size_t out_soc_size) {
    *out_is_apple = 0;
    *out_is_uma = 0;
    out_soc_name[0] = '\0';

    char compat_path[PATH_BUF_SIZE];
    char model_path[PATH_BUF_SIZE];
    char compat_buf[DT_BUF_SIZE];
    char model_buf[256];
    size_t compat_len = 0;
    size_t model_len = 0;
    int has_compat = 0;
    int has_model = 0;

    if (dt_root != NULL && dt_root[0] != '\0') {
        snprintf(compat_path, sizeof(compat_path), "%s/compatible", dt_root);
        snprintf(model_path, sizeof(model_path), "%s/model", dt_root);
        has_compat = (read_file_raw(compat_path, compat_buf, sizeof(compat_buf), &compat_len) == 0 && compat_len > 0);
        has_model = (read_file_raw(model_path, model_buf, sizeof(model_buf), &model_len) == 0 && model_len > 0);
    }

    const char *matched_soc = NULL;
    const char *matched_soc_id = NULL;
    const char *first_apple_token = NULL;
    uint8_t uma_from_dt = 0;

    if (has_compat) {
        size_t pos = 0;
        while (pos < compat_len) {
            const char *tok = compat_buf + pos;
            size_t tok_len = strnlen(tok, compat_len - pos);
            if (tok_len > 0) {
                if (strncmp(tok, "apple,", 6) == 0) {
                    *out_is_apple = 1;
                    if (first_apple_token == NULL) {
                        first_apple_token = tok + 6;
                    }
                    for (size_t i = 0; i < sizeof(APPLE_SOC_TABLE) / sizeof(APPLE_SOC_TABLE[0]); i++) {
                        if (strcmp(tok, APPLE_SOC_TABLE[i].compat) == 0) {
                            matched_soc = APPLE_SOC_TABLE[i].soc_name;
                            matched_soc_id = tok + 6;
                            break;
                        }
                    }
                }
                for (size_t i = 0; i < sizeof(ARM64_UMA_COMPAT_PREFIXES) / sizeof(ARM64_UMA_COMPAT_PREFIXES[0]); i++) {
                    size_t pfx_len = strlen(ARM64_UMA_COMPAT_PREFIXES[i]);
                    if (strncmp(tok, ARM64_UMA_COMPAT_PREFIXES[i], pfx_len) == 0) {
                        uma_from_dt = 1;
                        break;
                    }
                }
            }
            pos += tok_len + 1;
        }
    }

    if (!(*out_is_apple) && has_model) {
        if (strncmp(model_buf, "Apple", 5) == 0) {
            *out_is_apple = 1;
        }
    }

    if (*out_is_apple) {
        *out_is_uma = 1;
        if (matched_soc != NULL && matched_soc_id != NULL) {
            snprintf(out_soc_name, out_soc_size, "%s (%s)", matched_soc, matched_soc_id);
        } else if (has_model && model_buf[0] != '\0') {
            copy_trimmed_string(out_soc_name, out_soc_size, model_buf);
        } else if (first_apple_token != NULL && first_apple_token[0] != '\0') {
            snprintf(out_soc_name, out_soc_size, "Apple Silicon (%s)", first_apple_token);
        } else {
            copy_trimmed_string(out_soc_name, out_soc_size, "Apple Silicon");
        }
        return;
    }

    if (is_arm64 && uma_from_dt) {
        *out_is_uma = 1;
    }

    if (has_model && model_buf[0] != '\0') {
        copy_trimmed_string(out_soc_name, out_soc_size, model_buf);
    } else if (cpuinfo_path != NULL && read_cpuinfo_model_name(cpuinfo_path, out_soc_name, out_soc_size) == 0) {
        /* populated from /proc/cpuinfo */
    } else if (is_arm64) {
        copy_trimmed_string(out_soc_name, out_soc_size, "Generic ARM64");
    } else {
        copy_trimmed_string(out_soc_name, out_soc_size, "Generic x86_64");
    }
}

static int cmp_int_asc(const void *a, const void *b) {
    int ia = *(const int *)a;
    int ib = *(const int *)b;
    return (ia > ib) - (ia < ib);
}

static int add_cpu_unique(int *cpus, int count, int max_count, int cpu_id) {
    if (cpu_id < 0 || cpu_id >= MAX_PROBED_CPUS || count >= max_count) {
        return count;
    }
    for (int i = 0; i < count; i++) {
        if (cpus[i] == cpu_id) {
            return count;
        }
    }
    cpus[count++] = cpu_id;
    return count;
}

static int parse_cpu_list_string(const char *str, int *out_cpus, int max_cpus) {
    int count = 0;
    const char *p = str;
    while (*p != '\0') {
        while (*p != '\0' && (isspace((unsigned char)*p) || *p == ',')) {
            p++;
        }
        if (*p == '\0') {
            break;
        }
        if (!isdigit((unsigned char)*p)) {
            while (*p != '\0' && *p != ',') {
                p++;
            }
            continue;
        }
        char *end = NULL;
        long start = strtol(p, &end, 10);
        if (end == p) {
            break;
        }
        p = end;
        long finish = start;
        if (*p == '-') {
            p++;
            if (isdigit((unsigned char)*p)) {
                finish = strtol(p, &end, 10);
                p = end;
            }
        }
        if (start >= 0 && finish >= start) {
            if (finish >= MAX_PROBED_CPUS) {
                finish = MAX_PROBED_CPUS - 1;
            }
            for (long c = start; c <= finish && count < max_cpus; c++) {
                count = add_cpu_unique(out_cpus, count, max_cpus, (int)c);
            }
        }
    }
    if (count > 1) {
        qsort(out_cpus, (size_t)count, sizeof(int), cmp_int_asc);
    }
    return count;
}

static int discover_online_cpus(const char *cpu_root, int *out_cpus, int max_cpus) {
    int count = 0;

    if (cpu_root != NULL && cpu_root[0] != '\0') {
        char online_path[PATH_BUF_SIZE];
        char online_buf[256];
        size_t online_len = 0;
        snprintf(online_path, sizeof(online_path), "%s/online", cpu_root);
        if (read_file_raw(online_path, online_buf, sizeof(online_buf), &online_len) == 0 && online_len > 0) {
            count = parse_cpu_list_string(online_buf, out_cpus, max_cpus);
            if (count > 0) {
                return count;
            }
        }

        DIR *dir = opendir(cpu_root);
        if (dir != NULL) {
            struct dirent *ent;
            while ((ent = readdir(dir)) != NULL && count < max_cpus) {
                if (strncmp(ent->d_name, "cpu", 3) != 0 || !isdigit((unsigned char)ent->d_name[3])) {
                    continue;
                }
                char *end = NULL;
                long id = strtol(ent->d_name + 3, &end, 10);
                if (end == NULL || *end != '\0' || id < 0 || id >= MAX_PROBED_CPUS) {
                    continue;
                }
                /* If per-CPU online file exists and is 0, skip offline core. */
                char cpu_online_path[PATH_BUF_SIZE];
                uint64_t online_val = 1;
                snprintf(cpu_online_path, sizeof(cpu_online_path), "%s/cpu%ld/online", cpu_root, id);
                if (read_uint64_file(cpu_online_path, &online_val) == 0 && online_val == 0) {
                    continue;
                }
                count = add_cpu_unique(out_cpus, count, max_cpus, (int)id);
            }
            closedir(dir);
            if (count > 0) {
                qsort(out_cpus, (size_t)count, sizeof(int), cmp_int_asc);
                return count;
            }
        }
    }

    long nprocs = sysconf(_SC_NPROCESSORS_ONLN);
    if (nprocs < 1) {
        nprocs = 1;
    }
    if (nprocs > max_cpus) {
        nprocs = max_cpus;
    }
    for (int i = 0; i < (int)nprocs; i++) {
        out_cpus[i] = i;
    }
    return (int)nprocs;
}

static void probe_cpu_capacities(const char *cpu_root,
                                 const int *cpus,
                                 int cpu_count,
                                 uint64_t *out_caps) {
    for (int i = 0; i < cpu_count; i++) {
        out_caps[i] = 1024ULL;
    }
    if (cpu_root == NULL || cpu_root[0] == '\0' || cpu_count <= 0) {
        return;
    }

    char path[PATH_BUF_SIZE];
    uint64_t tmp_caps[MAX_PROBED_CPUS];

    /* Primary source: /sys/devices/system/cpu/cpuN/cpu_capacity */
    int cap_ok = 0;
    for (int i = 0; i < cpu_count; i++) {
        uint64_t val = 0;
        snprintf(path, sizeof(path), "%s/cpu%d/cpu_capacity", cpu_root, cpus[i]);
        if (read_uint64_file(path, &val) == 0 && val > 0) {
            tmp_caps[i] = val;
            cap_ok++;
        } else {
            tmp_caps[i] = 0;
        }
    }
    if (cap_ok == cpu_count) {
        memcpy(out_caps, tmp_caps, (size_t)cpu_count * sizeof(uint64_t));
        return;
    }

    /* Fallback source: /sys/devices/system/cpu/cpuN/cpufreq/cpuinfo_max_freq */
    int freq_ok = 0;
    for (int i = 0; i < cpu_count; i++) {
        uint64_t val = 0;
        snprintf(path, sizeof(path), "%s/cpu%d/cpufreq/cpuinfo_max_freq", cpu_root, cpus[i]);
        if (read_uint64_file(path, &val) == 0 && val > 0) {
            tmp_caps[i] = val;
            freq_ok++;
        } else {
            tmp_caps[i] = 0;
        }
    }
    if (freq_ok == cpu_count) {
        memcpy(out_caps, tmp_caps, (size_t)cpu_count * sizeof(uint64_t));
    }
}

void borealium_hw_detect_from_paths(const char *dt_root,
                                    const char *cpu_root,
                                    const char *cpuinfo_path,
                                    BorealiumHwInfo *out_info) {
    if (out_info == NULL) {
        return;
    }
    memset(out_info, 0, sizeof(*out_info));
    out_info->abi_version = BOREALIUM_ABI_VERSION;

#if defined(__aarch64__) || defined(_M_ARM64)
    out_info->is_arm64 = 1;
#if defined(__linux__)
    unsigned long hwcap = getauxval(AT_HWCAP);
    out_info->has_neon = (hwcap == 0 || (hwcap & HWCAP_ASIMD) != 0) ? 1 : 0;
#else
    out_info->has_neon = 1;
#endif
#else
    out_info->is_arm64 = 0;
    out_info->has_neon = 0;
#endif

    detect_soc_and_platform(dt_root,
                            cpuinfo_path,
                            out_info->is_arm64,
                            &out_info->is_apple_silicon,
                            &out_info->is_uma,
                            out_info->soc_name,
                            sizeof(out_info->soc_name));

    int cpus[MAX_PROBED_CPUS];
    uint64_t caps[MAX_PROBED_CPUS];
    int cpu_count = discover_online_cpus(cpu_root, cpus, MAX_PROBED_CPUS);
    probe_cpu_capacities(cpu_root, cpus, cpu_count, caps);

    uint64_t min_cap = UINT64_MAX;
    uint64_t max_cap = 0;
    for (int i = 0; i < cpu_count; i++) {
        if (caps[i] < min_cap) min_cap = caps[i];
        if (caps[i] > max_cap) max_cap = caps[i];
    }

    /* Partition into max-capacity P-core tier vs lower-capacity E-core tier (90% threshold). */
    int heterogeneous = (max_cap > 0 && (min_cap * 10ULL < max_cap * 9ULL)) ? 1 : 0;
    uint32_t p_cores = 0;
    uint32_t e_cores = 0;
    uint64_t p_mask = 0;
    uint64_t e_mask = 0;

    for (int i = 0; i < cpu_count; i++) {
        int id = cpus[i];
        int is_p = (!heterogeneous || (caps[i] * 10ULL >= max_cap * 9ULL)) ? 1 : 0;
        if (is_p) {
            p_cores++;
            if (id >= 0 && id < 64) {
                p_mask |= (1ULL << (unsigned)id);
            }
        } else {
            e_cores++;
            if (id >= 0 && id < 64) {
                e_mask |= (1ULL << (unsigned)id);
            }
        }
    }

    out_info->total_cores = (uint32_t)cpu_count;
    out_info->p_cores = p_cores;
    out_info->e_cores = e_cores;
    out_info->p_core_mask_lo = (uint32_t)(p_mask & 0xFFFFFFFFULL);
    out_info->p_core_mask_hi = (uint32_t)(p_mask >> 32);
    out_info->e_core_mask_lo = (uint32_t)(e_mask & 0xFFFFFFFFULL);
    out_info->e_core_mask_hi = (uint32_t)(e_mask >> 32);
}

void borealium_hw_detect(BorealiumHwInfo *out_info) {
    borealium_hw_detect_from_paths("/proc/device-tree",
                                   "/sys/devices/system/cpu",
                                   "/proc/cpuinfo",
                                   out_info);
}

static pthread_once_t g_hw_once = PTHREAD_ONCE_INIT;
static BorealiumHwInfo g_hw_cached;

static void init_cached_hw(void) {
    borealium_hw_detect(&g_hw_cached);
}

const BorealiumHwInfo *borealium_hw_get_cached(void) {
    pthread_once(&g_hw_once, init_cached_hw);
    return &g_hw_cached;
}

int borealium_hw_pin_current_thread_mask(uint64_t cpu_mask) {
#if defined(__linux__)
    if (cpu_mask == 0ULL) {
        return 0;
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    int any = 0;
    for (int cpu = 0; cpu < 64 && cpu < CPU_SETSIZE; cpu++) {
        if ((cpu_mask >> (unsigned)cpu) & 1ULL) {
            CPU_SET(cpu, &set);
            any = 1;
        }
    }
    if (!any) {
        return 0;
    }
    int rc = pthread_setaffinity_np(pthread_self(), sizeof(set), &set);
    return rc == 0 ? 0 : -rc;
#else
    (void)cpu_mask;
    return 0;
#endif
}

int borealium_hw_pin_current_thread_p_cores(void) {
    const BorealiumHwInfo *info = borealium_hw_get_cached();
    if (info->p_cores == 0) {
        return 0;
    }
    uint64_t mask = borealium_hw_mask64(info->p_core_mask_lo, info->p_core_mask_hi);
    if (mask == 0ULL) {
        return 0;
    }
    return borealium_hw_pin_current_thread_mask(mask);
}

int borealium_hw_pin_current_thread_e_cores(void) {
    const BorealiumHwInfo *info = borealium_hw_get_cached();
    if (info->e_cores == 0) {
        return 0;
    }
    uint64_t mask = borealium_hw_mask64(info->e_core_mask_lo, info->e_core_mask_hi);
    if (mask == 0ULL) {
        return 0;
    }
    return borealium_hw_pin_current_thread_mask(mask);
}

int borealium_hw_pin_current_thread_core(int cpu_id) {
    if (cpu_id < 0 || cpu_id >= 64) {
        return -EINVAL;
    }
    return borealium_hw_pin_current_thread_mask(1ULL << (unsigned)cpu_id);
}

int borealium_hw_get_current_thread_mask(uint64_t *out_mask) {
    if (out_mask == NULL) {
        return -EINVAL;
    }
#if defined(__linux__)
    cpu_set_t set;
    CPU_ZERO(&set);
    int rc = pthread_getaffinity_np(pthread_self(), sizeof(set), &set);
    if (rc != 0) {
        return -rc;
    }
    uint64_t mask = 0ULL;
    for (int cpu = 0; cpu < 64 && cpu < CPU_SETSIZE; cpu++) {
        if (CPU_ISSET(cpu, &set)) {
            mask |= (1ULL << (unsigned)cpu);
        }
    }
    *out_mask = mask;
    return 0;
#else
    *out_mask = 0ULL;
    return 0;
#endif
}

/* =========================== JNI Bridge =========================== */

static jint pack_hw_info_to_jni(JNIEnv *env,
                                const BorealiumHwInfo *info,
                                jlongArray outFields,
                                jobjectArray outSocName) {
    if (outFields == NULL || outSocName == NULL) {
        return -EINVAL;
    }
    if ((*env)->GetArrayLength(env, outFields) < 7 || (*env)->GetArrayLength(env, outSocName) < 1) {
        return -EINVAL;
    }

    uint64_t p_mask = borealium_hw_mask64(info->p_core_mask_lo, info->p_core_mask_hi);
    uint64_t e_mask = borealium_hw_mask64(info->e_core_mask_lo, info->e_core_mask_hi);
    uint64_t flags = 0ULL;
    if (info->is_arm64)         flags |= (1ULL << 0);
    if (info->is_apple_silicon) flags |= (1ULL << 1);
    if (info->has_neon)         flags |= (1ULL << 2);
    if (info->is_uma)           flags |= (1ULL << 3);

    jlong fields[7];
    fields[0] = (jlong)info->abi_version;
    fields[1] = (jlong)info->total_cores;
    fields[2] = (jlong)info->p_cores;
    fields[3] = (jlong)info->e_cores;
    fields[4] = (jlong)p_mask;
    fields[5] = (jlong)e_mask;
    fields[6] = (jlong)flags;

    (*env)->SetLongArrayRegion(env, outFields, 0, 7, fields);
    jstring soc = (*env)->NewStringUTF(env, info->soc_name);
    if (soc != NULL) {
        (*env)->SetObjectArrayElement(env, outSocName, 0, soc);
        (*env)->DeleteLocalRef(env, soc);
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hw_AppleHwNative_nativeDetectHardware(JNIEnv *env,
                                                                jclass cls,
                                                                jlongArray outFields,
                                                                jobjectArray outSocName) {
    (void)cls;
    const BorealiumHwInfo *info = borealium_hw_get_cached();
    return pack_hw_info_to_jni(env, info, outFields, outSocName);
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hw_AppleHwNative_nativeDetectHardwareFromPaths(JNIEnv *env,
                                                                         jclass cls,
                                                                         jstring dtRoot,
                                                                         jstring cpuRoot,
                                                                         jstring cpuinfoPath,
                                                                         jlongArray outFields,
                                                                         jobjectArray outSocName) {
    (void)cls;
    const char *dt_c = dtRoot != NULL ? (*env)->GetStringUTFChars(env, dtRoot, NULL) : NULL;
    const char *cpu_c = cpuRoot != NULL ? (*env)->GetStringUTFChars(env, cpuRoot, NULL) : NULL;
    const char *info_c = cpuinfoPath != NULL ? (*env)->GetStringUTFChars(env, cpuinfoPath, NULL) : NULL;

    BorealiumHwInfo info;
    borealium_hw_detect_from_paths(dt_c, cpu_c, info_c, &info);

    if (dt_c != NULL)   (*env)->ReleaseStringUTFChars(env, dtRoot, dt_c);
    if (cpu_c != NULL)  (*env)->ReleaseStringUTFChars(env, cpuRoot, cpu_c);
    if (info_c != NULL) (*env)->ReleaseStringUTFChars(env, cpuinfoPath, info_c);

    return pack_hw_info_to_jni(env, &info, outFields, outSocName);
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hw_AppleHwNative_nativePinCurrentThreadToPCores(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jint)borealium_hw_pin_current_thread_p_cores();
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hw_AppleHwNative_nativePinCurrentThreadToECores(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jint)borealium_hw_pin_current_thread_e_cores();
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hw_AppleHwNative_nativePinCurrentThreadToCore(JNIEnv *env, jclass cls, jint cpuId) {
    (void)env;
    (void)cls;
    return (jint)borealium_hw_pin_current_thread_core((int)cpuId);
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_hw_AppleHwNative_nativePinCurrentThreadMask(JNIEnv *env, jclass cls, jlong cpuMask) {
    (void)env;
    (void)cls;
    return (jint)borealium_hw_pin_current_thread_mask((uint64_t)cpuMask);
}

JNIEXPORT jlong JNICALL
Java_org_aurora_borealium_hw_AppleHwNative_nativeGetCurrentThreadAffinityMask(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    uint64_t mask = 0ULL;
    if (borealium_hw_get_current_thread_mask(&mask) != 0) {
        return 0L;
    }
    return (jlong)mask;
}

/* ==================== Multi-Cluster L2 Topology & Scheduling (Wave 2C) ==================== */

static uint32_t popcount64(uint64_t x) {
#if defined(__GNUC__) || defined(__clang__)
    return (uint32_t)__builtin_popcountll(x);
#else
    uint32_t c = 0;
    while (x != 0ULL) {
        x &= (x - 1ULL);
        c++;
    }
    return c;
#endif
}

static int32_t lowest_set_bit64(uint64_t x) {
    if (x == 0ULL) {
        return -1;
    }
#if defined(__GNUC__) || defined(__clang__)
    return (int32_t)__builtin_ctzll(x);
#else
    int32_t idx = 0;
    while ((x & 1ULL) == 0ULL) {
        x >>= 1;
        idx++;
    }
    return idx;
#endif
}

static uint64_t read_cpu_cluster_mask(const char *cpu_root, int cpu_id) {
    if (cpu_root == NULL || cpu_root[0] == '\0' || cpu_id < 0 || cpu_id >= 64) {
        return 0ULL;
    }
    static const char *const REL_PATHS[] = {
        "%s/cpu%d/cache/index2/shared_cpu_list",
        "%s/cpu%d/topology/cluster_cpus_list",
        "%s/cpu%d/cpufreq/related_cpus",
    };

    char path[PATH_BUF_SIZE];
    char buf[256];
    int list_cpus[MAX_PROBED_CPUS];

    for (size_t i = 0; i < sizeof(REL_PATHS) / sizeof(REL_PATHS[0]); i++) {
        size_t len = 0;
        snprintf(path, sizeof(path), REL_PATHS[i], cpu_root, cpu_id);
        if (read_file_raw(path, buf, sizeof(buf), &len) == 0 && len > 0) {
            int n = parse_cpu_list_string(buf, list_cpus, MAX_PROBED_CPUS);
            if (n > 0) {
                uint64_t mask = 0ULL;
                for (int k = 0; k < n; k++) {
                    if (list_cpus[k] >= 0 && list_cpus[k] < 64) {
                        mask |= (1ULL << (unsigned)list_cpus[k]);
                    }
                }
                if (mask != 0ULL) {
                    return mask;
                }
            }
        }
    }
    return 0ULL;
}

static void sort_cluster_masks(uint64_t *masks, uint32_t count) {
    for (uint32_t i = 1; i < count; i++) {
        uint64_t key = masks[i];
        int32_t key_low = lowest_set_bit64(key);
        uint32_t j = i;
        while (j > 0 && lowest_set_bit64(masks[j - 1]) > key_low) {
            masks[j] = masks[j - 1];
            j--;
        }
        masks[j] = key;
    }
}

void borealium_hw_detect_clusters_from_paths(const char *dt_root,
                                             const char *cpu_root,
                                             const char *cpuinfo_path,
                                             BorealiumClusterTopology *out_topo) {
    if (out_topo == NULL) {
        return;
    }
    memset(out_topo, 0, sizeof(*out_topo));
    out_topo->abi_version = BOREALIUM_ABI_VERSION;
    out_topo->render_core_id = -1;

    BorealiumHwInfo base;
    borealium_hw_detect_from_paths(dt_root, cpu_root, cpuinfo_path, &base);

    uint64_t p_mask = borealium_hw_mask64(base.p_core_mask_lo, base.p_core_mask_hi);
    uint64_t e_mask = borealium_hw_mask64(base.e_core_mask_lo, base.e_core_mask_hi);

    out_topo->total_cores = base.total_cores;
    out_topo->p_cores = base.p_cores;
    out_topo->e_cores = base.e_cores;
    out_topo->e_cluster_mask = e_mask;
    out_topo->e_cluster_count = base.e_cores;
    out_topo->all_online_mask = p_mask | e_mask;
    out_topo->is_heterogeneous = (base.p_cores > 0 && base.e_cores > 0) ? 1 : 0;
    out_topo->is_apple_silicon = base.is_apple_silicon;

    if (p_mask == 0ULL) {
        return;
    }

    uint64_t discovered[BOREALIUM_MAX_P_CLUSTERS];
    uint32_t cluster_count = 0;
    uint64_t remaining_p = p_mask;
    int overflowed = 0;

    for (int cpu = 0; cpu < 64 && remaining_p != 0ULL; cpu++) {
        uint64_t bit = (1ULL << (unsigned)cpu);
        if ((remaining_p & bit) == 0ULL) {
            continue;
        }
        uint64_t raw_cluster = read_cpu_cluster_mask(cpu_root, cpu);
        uint64_t p_cluster = (raw_cluster & p_mask) | bit;
        /* Avoid overlap with previously assigned clusters in case of weird sysfs data */
        p_cluster &= remaining_p;
        if (p_cluster == 0ULL) {
            p_cluster = bit;
        }

        if (cluster_count < BOREALIUM_MAX_P_CLUSTERS) {
            discovered[cluster_count++] = p_cluster;
            remaining_p &= ~p_cluster;
        } else {
            overflowed = 1;
            break;
        }
    }

    /*
     * Safe fallback for symmetric non-Apple x86/ARM CPUs:
     * Desktop x86 CPUs (e.g. Ryzen 9 9900X) have private per-core L2 caches shared only
     * across 2 SMT siblings, yielding >4 tiny 2-thread clusters. Collapse symmetric CPUs
     * with tiny private-L2 groups or overflow back into a single flat cluster so the
     * scheduler never applies artificial cluster pinning on symmetric hosts.
     */
    int collapse_symmetric = 0;
    if (!out_topo->is_heterogeneous && !out_topo->is_apple_silicon) {
        if (overflowed || cluster_count == 0) {
            collapse_symmetric = 1;
        } else if (cluster_count >= 2) {
            uint32_t max_group = 0;
            for (uint32_t i = 0; i < cluster_count; i++) {
                uint32_t c = popcount64(discovered[i]);
                if (c > max_group) {
                    max_group = c;
                }
            }
            if (max_group <= 2 || cluster_count > 4) {
                collapse_symmetric = 1;
            }
        }
    } else if (overflowed) {
        /* Merge any remaining P-cores into the last cluster */
        discovered[BOREALIUM_MAX_P_CLUSTERS - 1] |= remaining_p;
        remaining_p = 0ULL;
    }

    if (collapse_symmetric || cluster_count == 0) {
        out_topo->p_cluster_count = 1;
        out_topo->p_cluster_masks[0] = p_mask;
        out_topo->p_cluster_counts[0] = popcount64(p_mask);
        out_topo->has_distinct_p_clusters = 0;
    } else {
        sort_cluster_masks(discovered, cluster_count);
        out_topo->p_cluster_count = cluster_count;
        for (uint32_t i = 0; i < cluster_count; i++) {
            out_topo->p_cluster_masks[i] = discovered[i];
            out_topo->p_cluster_counts[i] = popcount64(discovered[i]);
        }
        out_topo->has_distinct_p_clusters = (cluster_count >= 2) ? 1 : 0;
    }

    /* Prefer a non-cpu0 P0 core to avoid Linux IRQ0 / softirq / DRM contention on boot cpu0. */
    uint64_t p0_mask = out_topo->p_cluster_masks[0];
    uint64_t p0_no_cpu0 = p0_mask & ~1ULL;
    out_topo->render_core_id = lowest_set_bit64(p0_no_cpu0 != 0ULL ? p0_no_cpu0 : p0_mask);
}

void borealium_hw_detect_clusters(BorealiumClusterTopology *out_topo) {
    borealium_hw_detect_clusters_from_paths("/proc/device-tree",
                                            "/sys/devices/system/cpu",
                                            "/proc/cpuinfo",
                                            out_topo);
}

static pthread_once_t g_clusters_once = PTHREAD_ONCE_INIT;
static BorealiumClusterTopology g_clusters_cached;

static void init_cached_clusters(void) {
    borealium_hw_detect_clusters(&g_clusters_cached);
}

const BorealiumClusterTopology *borealium_hw_get_cached_clusters(void) {
    pthread_once(&g_clusters_once, init_cached_clusters);
    return &g_clusters_cached;
}

int borealium_hw_set_thread_nice(int nice_val) {
#if defined(__linux__)
    if (nice_val < -20) nice_val = -20;
    if (nice_val > 19)  nice_val = 19;
    errno = 0;
    if (setpriority(PRIO_PROCESS, 0, nice_val) != 0) {
        return -errno;
    }
    return 0;
#else
    (void)nice_val;
    return 0;
#endif
}

int borealium_hw_set_thread_batch(void) {
#if defined(__linux__) && defined(SCHED_BATCH)
    struct sched_param sp;
    memset(&sp, 0, sizeof(sp));
    if (sched_setscheduler(0, SCHED_BATCH, &sp) != 0) {
        return -errno;
    }
    return 0;
#else
    return 0;
#endif
}

int borealium_hw_set_timerslack_ns(uint64_t ns) {
#if defined(__linux__) && defined(PR_SET_TIMERSLACK)
    if (ns < 1ULL) {
        ns = 1ULL;
    }
    if (prctl(PR_SET_TIMERSLACK, (unsigned long)ns, 0, 0, 0) != 0) {
        return -errno;
    }
    return 0;
#else
    (void)ns;
    return 0;
#endif
}

/* ==================== Wave 2C Cluster JNI Bridge ==================== */

static jint pack_cluster_topo_to_jni(JNIEnv *env,
                                     const BorealiumClusterTopology *topo,
                                     jlongArray outHeader,
                                     jlongArray outPClusterMasks) {
    if (outHeader == NULL || outPClusterMasks == NULL) {
        return -EINVAL;
    }
    if ((*env)->GetArrayLength(env, outHeader) < 10
            || (*env)->GetArrayLength(env, outPClusterMasks) < (jsize)BOREALIUM_MAX_P_CLUSTERS) {
        return -EINVAL;
    }

    uint64_t flags = 0ULL;
    if (topo->is_heterogeneous)        flags |= (1ULL << 0);
    if (topo->is_apple_silicon)        flags |= (1ULL << 1);
    if (topo->has_distinct_p_clusters) flags |= (1ULL << 2);

    jlong header[10];
    header[0] = (jlong)topo->abi_version;
    header[1] = (jlong)topo->total_cores;
    header[2] = (jlong)topo->p_cores;
    header[3] = (jlong)topo->e_cores;
    header[4] = (jlong)topo->p_cluster_count;
    header[5] = (jlong)topo->e_cluster_mask;
    header[6] = (jlong)topo->e_cluster_count;
    header[7] = (jlong)topo->all_online_mask;
    header[8] = (jlong)topo->render_core_id;
    header[9] = (jlong)flags;

    jlong masks[BOREALIUM_MAX_P_CLUSTERS];
    for (uint32_t i = 0; i < BOREALIUM_MAX_P_CLUSTERS; i++) {
        masks[i] = (jlong)topo->p_cluster_masks[i];
    }

    (*env)->SetLongArrayRegion(env, outHeader, 0, 10, header);
    (*env)->SetLongArrayRegion(env, outPClusterMasks, 0, (jsize)BOREALIUM_MAX_P_CLUSTERS, masks);
    return 0;
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_sched2_ClusterTopologyNative_nativeDetectClusters(JNIEnv *env,
                                                                            jclass cls,
                                                                            jlongArray outHeader,
                                                                            jlongArray outPClusterMasks) {
    (void)cls;
    const BorealiumClusterTopology *topo = borealium_hw_get_cached_clusters();
    return pack_cluster_topo_to_jni(env, topo, outHeader, outPClusterMasks);
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_sched2_ClusterTopologyNative_nativeDetectClustersFromPaths(JNIEnv *env,
                                                                                     jclass cls,
                                                                                     jstring dtRoot,
                                                                                     jstring cpuRoot,
                                                                                     jstring cpuinfoPath,
                                                                                     jlongArray outHeader,
                                                                                     jlongArray outPClusterMasks) {
    (void)cls;
    const char *dt_c = dtRoot != NULL ? (*env)->GetStringUTFChars(env, dtRoot, NULL) : NULL;
    const char *cpu_c = cpuRoot != NULL ? (*env)->GetStringUTFChars(env, cpuRoot, NULL) : NULL;
    const char *info_c = cpuinfoPath != NULL ? (*env)->GetStringUTFChars(env, cpuinfoPath, NULL) : NULL;

    BorealiumClusterTopology topo;
    borealium_hw_detect_clusters_from_paths(dt_c, cpu_c, info_c, &topo);

    if (dt_c != NULL)   (*env)->ReleaseStringUTFChars(env, dtRoot, dt_c);
    if (cpu_c != NULL)  (*env)->ReleaseStringUTFChars(env, cpuRoot, cpu_c);
    if (info_c != NULL) (*env)->ReleaseStringUTFChars(env, cpuinfoPath, info_c);

    return pack_cluster_topo_to_jni(env, &topo, outHeader, outPClusterMasks);
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_sched2_ClusterTopologyNative_nativeSetThreadNice(JNIEnv *env, jclass cls, jint niceVal) {
    (void)env;
    (void)cls;
    return (jint)borealium_hw_set_thread_nice((int)niceVal);
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_sched2_ClusterTopologyNative_nativeSetThreadBatch(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jint)borealium_hw_set_thread_batch();
}

JNIEXPORT jint JNICALL
Java_org_aurora_borealium_sched2_ClusterTopologyNative_nativeSetTimerSlackNs(JNIEnv *env, jclass cls, jlong ns) {
    (void)env;
    (void)cls;
    return (jint)borealium_hw_set_timerslack_ns((uint64_t)(ns > 0 ? ns : 1));
}
