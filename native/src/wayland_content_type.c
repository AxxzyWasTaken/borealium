#define _GNU_SOURCE

#include "borealium_wayland.h"

#include <dlfcn.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>

/* Core Wayland protocol opcodes & marshal flags (verified against wayland-client-protocol.h). */
#define WL_MARSHAL_FLAG_DESTROY_BIT    (1u << 0)
#define WL_DISPLAY_OP_GET_REGISTRY     1u
#define WL_REGISTRY_OP_BIND            0u
#define WL_COMPOSITOR_OP_CREATE_REGION 1u
#define WL_REGION_OP_DESTROY           0u
#define WL_REGION_OP_ADD               1u
#define WL_SURFACE_OP_SET_OPAQUE       4u
#define WL_SURFACE_OP_COMMIT           6u

/* staging/content-type/content-type-v1.xml opcodes. */
#define WP_CT_MANAGER_OP_DESTROY                  0u
#define WP_CT_MANAGER_OP_GET_SURFACE_CONTENT_TYPE 1u
#define WP_CT_OP_DESTROY                          0u
#define WP_CT_OP_SET_CONTENT_TYPE                 1u

#define BOREALIUM_WL_MAX_TRACKED_SURFACES 32u

/* Forward declaration for self-referencing content_type_v1_types table. */
static const struct borealium_wl_interface g_wp_content_type_v1_interface;

/*
 * Generated protocol layout matching wayland-scanner 1.24.0 for content-type-v1.xml.
 * Slot [2] is patched at runtime with libwayland-client's wl_surface_interface pointer.
 */
static const struct borealium_wl_interface *g_content_type_v1_types[3] = {
    NULL,
    &g_wp_content_type_v1_interface,
    NULL
};

static const struct borealium_wl_message g_wp_content_type_manager_v1_requests[2] = {
    { "destroy", "", g_content_type_v1_types + 0 },
    { "get_surface_content_type", "no", g_content_type_v1_types + 1 }
};

static const struct borealium_wl_interface g_wp_content_type_manager_v1_interface = {
    "wp_content_type_manager_v1", 1,
    2, g_wp_content_type_manager_v1_requests,
    0, NULL
};

static const struct borealium_wl_message g_wp_content_type_v1_requests[2] = {
    { "destroy", "", g_content_type_v1_types + 0 },
    { "set_content_type", "u", g_content_type_v1_types + 0 }
};

static const struct borealium_wl_interface g_wp_content_type_v1_interface = {
    "wp_content_type_v1", 1,
    2, g_wp_content_type_v1_requests,
    0, NULL
};

typedef struct {
    BorealiumWlApi api;
    void *display;
    void *surface;
    void *content_type_obj;
    void *compositor;
} BorealiumWlSurfaceHandle;

typedef struct {
    uint32_t ct_manager_name;
    uint32_t ct_manager_version;
    uint32_t compositor_name;
    uint32_t compositor_version;
    bool has_ct_manager;
    bool has_compositor;
} RegistryProbeCtx;

typedef struct {
    void (*global)(void *data, void *registry, uint32_t name, const char *interface, uint32_t version);
    void (*global_remove)(void *data, void *registry, uint32_t name);
} BorealiumWlRegistryListener;

static pthread_mutex_t g_wl_mutex = PTHREAD_MUTEX_INITIALIZER;
static bool g_wl_dl_probed = false;
static bool g_wl_dl_ok = false;
static BorealiumWlApi g_wl_dl_api;
static void *g_tracked_surfaces[BOREALIUM_WL_MAX_TRACKED_SURFACES];

static bool load_sym(void *lib, const char *name, void *dst_fn_ptr) {
    void *sym = dlsym(lib, name);
    if (sym == NULL) {
        return false;
    }
    memcpy(dst_fn_ptr, &sym, sizeof(void *));
    return true;
}

static bool resolve_system_wayland_api_locked(void) {
    if (g_wl_dl_probed) {
        return g_wl_dl_ok;
    }
    g_wl_dl_probed = true;
    g_wl_dl_ok = false;
    memset(&g_wl_dl_api, 0, sizeof(g_wl_dl_api));

#ifdef RTLD_NOLOAD
    void *lib = dlopen("libwayland-client.so.0", RTLD_LAZY | RTLD_NOLOAD);
    if (lib == NULL) {
        lib = dlopen("libwayland-client.so.0", RTLD_LAZY | RTLD_LOCAL);
    }
#else
    void *lib = dlopen("libwayland-client.so.0", RTLD_LAZY | RTLD_LOCAL);
#endif
    if (lib == NULL) {
        return false;
    }

    bool ok = true;
    ok = ok && load_sym(lib, "wl_display_create_queue", &g_wl_dl_api.wl_display_create_queue);
    ok = ok && load_sym(lib, "wl_event_queue_destroy", &g_wl_dl_api.wl_event_queue_destroy);
    ok = ok && load_sym(lib, "wl_display_roundtrip_queue", &g_wl_dl_api.wl_display_roundtrip_queue);
    ok = ok && load_sym(lib, "wl_display_flush", &g_wl_dl_api.wl_display_flush);
    ok = ok && load_sym(lib, "wl_proxy_create_wrapper", &g_wl_dl_api.wl_proxy_create_wrapper);
    ok = ok && load_sym(lib, "wl_proxy_wrapper_destroy", &g_wl_dl_api.wl_proxy_wrapper_destroy);
    ok = ok && load_sym(lib, "wl_proxy_set_queue", &g_wl_dl_api.wl_proxy_set_queue);
    ok = ok && load_sym(lib, "wl_proxy_get_version", &g_wl_dl_api.wl_proxy_get_version);
    ok = ok && load_sym(lib, "wl_proxy_add_listener", &g_wl_dl_api.wl_proxy_add_listener);
    ok = ok && load_sym(lib, "wl_proxy_marshal_array_flags", &g_wl_dl_api.wl_proxy_marshal_array_flags);
    ok = ok && load_sym(lib, "wl_proxy_destroy", &g_wl_dl_api.wl_proxy_destroy);

    g_wl_dl_api.wl_registry_interface =
            (const struct borealium_wl_interface *) dlsym(lib, "wl_registry_interface");
    g_wl_dl_api.wl_compositor_interface =
            (const struct borealium_wl_interface *) dlsym(lib, "wl_compositor_interface");
    g_wl_dl_api.wl_region_interface =
            (const struct borealium_wl_interface *) dlsym(lib, "wl_region_interface");
    g_wl_dl_api.wl_surface_interface =
            (const struct borealium_wl_interface *) dlsym(lib, "wl_surface_interface");

    if (!ok
            || g_wl_dl_api.wl_registry_interface == NULL
            || g_wl_dl_api.wl_compositor_interface == NULL
            || g_wl_dl_api.wl_region_interface == NULL
            || g_wl_dl_api.wl_surface_interface == NULL) {
        memset(&g_wl_dl_api, 0, sizeof(g_wl_dl_api));
        return false;
    }

    g_wl_dl_ok = true;
    return true;
}

static bool validate_api(const BorealiumWlApi *api) {
    return api != NULL
            && api->wl_display_create_queue != NULL
            && api->wl_event_queue_destroy != NULL
            && api->wl_display_roundtrip_queue != NULL
            && api->wl_display_flush != NULL
            && api->wl_proxy_create_wrapper != NULL
            && api->wl_proxy_wrapper_destroy != NULL
            && api->wl_proxy_set_queue != NULL
            && api->wl_proxy_get_version != NULL
            && api->wl_proxy_add_listener != NULL
            && api->wl_proxy_marshal_array_flags != NULL
            && api->wl_proxy_destroy != NULL
            && api->wl_registry_interface != NULL
            && api->wl_compositor_interface != NULL
            && api->wl_region_interface != NULL
            && api->wl_surface_interface != NULL;
}

static bool surface_try_reserve_locked(void *wl_surface) {
    size_t free_slot = BOREALIUM_WL_MAX_TRACKED_SURFACES;
    for (size_t i = 0; i < BOREALIUM_WL_MAX_TRACKED_SURFACES; i++) {
        if (g_tracked_surfaces[i] == wl_surface) {
            return false;
        }
        if (g_tracked_surfaces[i] == NULL && free_slot == BOREALIUM_WL_MAX_TRACKED_SURFACES) {
            free_slot = i;
        }
    }
    if (free_slot == BOREALIUM_WL_MAX_TRACKED_SURFACES) {
        return false;
    }
    g_tracked_surfaces[free_slot] = wl_surface;
    return true;
}

static void surface_release_locked(void *wl_surface) {
    for (size_t i = 0; i < BOREALIUM_WL_MAX_TRACKED_SURFACES; i++) {
        if (g_tracked_surfaces[i] == wl_surface) {
            g_tracked_surfaces[i] = NULL;
            return;
        }
    }
}

static void registry_handle_global(
        void *data,
        void *registry,
        uint32_t name,
        const char *interface,
        uint32_t version) {
    (void) registry;
    RegistryProbeCtx *ctx = (RegistryProbeCtx *) data;
    if (ctx == NULL || interface == NULL) {
        return;
    }
    if (!ctx->has_ct_manager && strcmp(interface, "wp_content_type_manager_v1") == 0) {
        ctx->ct_manager_name = name;
        ctx->ct_manager_version = version >= 1u ? 1u : version;
        ctx->has_ct_manager = true;
    } else if (!ctx->has_compositor && strcmp(interface, "wl_compositor") == 0) {
        ctx->compositor_name = name;
        ctx->compositor_version = version >= 1u ? 1u : version;
        ctx->has_compositor = true;
    }
}

static void registry_handle_global_remove(void *data, void *registry, uint32_t name) {
    (void) data;
    (void) registry;
    (void) name;
}

static const BorealiumWlRegistryListener g_registry_listener = {
    registry_handle_global,
    registry_handle_global_remove
};

static bool apply_opaque_region(
        const BorealiumWlApi *api,
        void *compositor,
        void *wl_surface,
        int32_t opaque_w,
        int32_t opaque_h) {
    if (compositor == NULL || wl_surface == NULL || opaque_w <= 0 || opaque_h <= 0) {
        return false;
    }

    union borealium_wl_argument create_args[1];
    create_args[0].n = 0u;
    void *region = api->wl_proxy_marshal_array_flags(
            compositor,
            WL_COMPOSITOR_OP_CREATE_REGION,
            api->wl_region_interface,
            api->wl_proxy_get_version(compositor),
            0u,
            create_args);
    if (region == NULL) {
        return false;
    }

    union borealium_wl_argument add_args[4];
    add_args[0].i = 0;
    add_args[1].i = 0;
    add_args[2].i = opaque_w;
    add_args[3].i = opaque_h;
    api->wl_proxy_marshal_array_flags(
            region,
            WL_REGION_OP_ADD,
            NULL,
            api->wl_proxy_get_version(region),
            0u,
            add_args);

    union borealium_wl_argument set_args[1];
    set_args[0].o = region;
    api->wl_proxy_marshal_array_flags(
            wl_surface,
            WL_SURFACE_OP_SET_OPAQUE,
            NULL,
            api->wl_proxy_get_version(wl_surface),
            0u,
            set_args);

    api->wl_proxy_marshal_array_flags(
            region,
            WL_REGION_OP_DESTROY,
            NULL,
            api->wl_proxy_get_version(region),
            WL_MARSHAL_FLAG_DESTROY_BIT,
            NULL);
    return true;
}

int32_t borealium_wayland_attach_surface_with_api(
        const BorealiumWlApi *api,
        void *wl_display,
        void *wl_surface,
        uint32_t content_type,
        int32_t opaque_w,
        int32_t opaque_h,
        uint32_t flags,
        void **out_handle) {
    if (out_handle != NULL) {
        *out_handle = NULL;
    }
    if (wl_display == NULL || wl_surface == NULL || out_handle == NULL) {
        return BOREALIUM_WL_ERR_NULL_ARG;
    }
    if (!validate_api(api)) {
        return BOREALIUM_WL_ERR_NO_WAYLAND;
    }
    if ((flags & BOREALIUM_WL_FLAG_SET_CONTENT_TYPE) != 0u
            && content_type > BOREALIUM_WL_CONTENT_TYPE_GAME) {
        return BOREALIUM_WL_ERR_INVALID_ARG;
    }

    pthread_mutex_lock(&g_wl_mutex);
    if (!surface_try_reserve_locked(wl_surface)) {
        pthread_mutex_unlock(&g_wl_mutex);
        return BOREALIUM_WL_ERR_ALREADY_ATTACHED;
    }
    /* Patch the protocol type table with this API's wl_surface_interface before marshalling. */
    g_content_type_v1_types[2] = api->wl_surface_interface;
    pthread_mutex_unlock(&g_wl_mutex);

    void *queue = api->wl_display_create_queue(wl_display);
    if (queue == NULL) {
        pthread_mutex_lock(&g_wl_mutex);
        surface_release_locked(wl_surface);
        pthread_mutex_unlock(&g_wl_mutex);
        return BOREALIUM_WL_ERR_ALLOC;
    }

    void *display_wrapper = api->wl_proxy_create_wrapper(wl_display);
    if (display_wrapper == NULL) {
        api->wl_event_queue_destroy(queue);
        pthread_mutex_lock(&g_wl_mutex);
        surface_release_locked(wl_surface);
        pthread_mutex_unlock(&g_wl_mutex);
        return BOREALIUM_WL_ERR_ALLOC;
    }
    api->wl_proxy_set_queue(display_wrapper, queue);

    union borealium_wl_argument get_reg_args[1];
    get_reg_args[0].n = 0u;
    void *registry = api->wl_proxy_marshal_array_flags(
            display_wrapper,
            WL_DISPLAY_OP_GET_REGISTRY,
            api->wl_registry_interface,
            api->wl_proxy_get_version(display_wrapper),
            0u,
            get_reg_args);
    if (registry == NULL) {
        api->wl_proxy_wrapper_destroy(display_wrapper);
        api->wl_event_queue_destroy(queue);
        pthread_mutex_lock(&g_wl_mutex);
        surface_release_locked(wl_surface);
        pthread_mutex_unlock(&g_wl_mutex);
        return BOREALIUM_WL_ERR_ALLOC;
    }

    RegistryProbeCtx probe;
    memset(&probe, 0, sizeof(probe));
    api->wl_proxy_add_listener(registry, (void (**)(void)) &g_registry_listener, &probe);

    int rt = api->wl_display_roundtrip_queue(wl_display, queue);
    if (rt < 0) {
        api->wl_proxy_destroy(registry);
        api->wl_proxy_wrapper_destroy(display_wrapper);
        api->wl_event_queue_destroy(queue);
        pthread_mutex_lock(&g_wl_mutex);
        surface_release_locked(wl_surface);
        pthread_mutex_unlock(&g_wl_mutex);
        return BOREALIUM_WL_ERR_ROUNDTRIP;
    }

    void *ct_obj = NULL;
    void *compositor = NULL;
    int32_t status = BOREALIUM_WL_STATUS_UNSUPPORTED;

    if ((flags & BOREALIUM_WL_FLAG_SET_CONTENT_TYPE) != 0u
            && probe.has_ct_manager && probe.ct_manager_version >= 1u) {
        union borealium_wl_argument bind_args[4];
        bind_args[0].u = probe.ct_manager_name;
        bind_args[1].s = g_wp_content_type_manager_v1_interface.name;
        bind_args[2].u = probe.ct_manager_version;
        bind_args[3].n = 0u;
        void *ct_manager = api->wl_proxy_marshal_array_flags(
                registry,
                WL_REGISTRY_OP_BIND,
                &g_wp_content_type_manager_v1_interface,
                probe.ct_manager_version,
                0u,
                bind_args);
        if (ct_manager != NULL) {
            union borealium_wl_argument get_ct_args[2];
            get_ct_args[0].n = 0u;
            get_ct_args[1].o = wl_surface;
            ct_obj = api->wl_proxy_marshal_array_flags(
                    ct_manager,
                    WP_CT_MANAGER_OP_GET_SURFACE_CONTENT_TYPE,
                    &g_wp_content_type_v1_interface,
                    api->wl_proxy_get_version(ct_manager),
                    0u,
                    get_ct_args);
            if (ct_obj != NULL) {
                /* Detach from temporary queue before the queue is destroyed. */
                api->wl_proxy_set_queue(ct_obj, NULL);

                union borealium_wl_argument set_ct_args[1];
                set_ct_args[0].u = content_type;
                api->wl_proxy_marshal_array_flags(
                        ct_obj,
                        WP_CT_OP_SET_CONTENT_TYPE,
                        NULL,
                        api->wl_proxy_get_version(ct_obj),
                        0u,
                        set_ct_args);
                status |= BOREALIUM_WL_STATUS_CONTENT_TYPE_SET;
            }
            /* Destroy manager immediately; protocol keeps wp_content_type_v1 alive. */
            api->wl_proxy_marshal_array_flags(
                    ct_manager,
                    WP_CT_MANAGER_OP_DESTROY,
                    NULL,
                    api->wl_proxy_get_version(ct_manager),
                    WL_MARSHAL_FLAG_DESTROY_BIT,
                    NULL);
        }
    }

    if ((flags & BOREALIUM_WL_FLAG_SET_OPAQUE) != 0u
            && probe.has_compositor && probe.compositor_version >= 1u) {
        union borealium_wl_argument bind_args[4];
        bind_args[0].u = probe.compositor_name;
        bind_args[1].s = api->wl_compositor_interface->name;
        bind_args[2].u = probe.compositor_version;
        bind_args[3].n = 0u;
        compositor = api->wl_proxy_marshal_array_flags(
                registry,
                WL_REGISTRY_OP_BIND,
                api->wl_compositor_interface,
                probe.compositor_version,
                0u,
                bind_args);
        if (compositor != NULL) {
            /* Detach compositor from temporary queue before creating regions or destroying queue. */
            api->wl_proxy_set_queue(compositor, NULL);
            if (apply_opaque_region(api, compositor, wl_surface, opaque_w, opaque_h)) {
                status |= BOREALIUM_WL_STATUS_OPAQUE_SET;
            }
        }
    }

    /* Cleanly tear down registry, wrapper, and temporary queue (zero live proxies remain on it). */
    api->wl_proxy_destroy(registry);
    api->wl_proxy_wrapper_destroy(display_wrapper);
    api->wl_event_queue_destroy(queue);

    if (ct_obj == NULL && compositor == NULL) {
        pthread_mutex_lock(&g_wl_mutex);
        surface_release_locked(wl_surface);
        pthread_mutex_unlock(&g_wl_mutex);
        return BOREALIUM_WL_STATUS_UNSUPPORTED;
    }

    BorealiumWlSurfaceHandle *handle = (BorealiumWlSurfaceHandle *) calloc(1u, sizeof(BorealiumWlSurfaceHandle));
    if (handle == NULL) {
        if (ct_obj != NULL) {
            api->wl_proxy_marshal_array_flags(
                    ct_obj, WP_CT_OP_DESTROY, NULL, api->wl_proxy_get_version(ct_obj),
                    WL_MARSHAL_FLAG_DESTROY_BIT, NULL);
        }
        if (compositor != NULL) {
            api->wl_proxy_destroy(compositor);
        }
        api->wl_display_flush(wl_display);
        pthread_mutex_lock(&g_wl_mutex);
        surface_release_locked(wl_surface);
        pthread_mutex_unlock(&g_wl_mutex);
        return BOREALIUM_WL_ERR_ALLOC;
    }

    handle->api = *api;
    handle->display = wl_display;
    handle->surface = wl_surface;
    handle->content_type_obj = ct_obj;
    handle->compositor = compositor;

    if ((flags & BOREALIUM_WL_FLAG_COMMIT) != 0u && status != BOREALIUM_WL_STATUS_UNSUPPORTED) {
        api->wl_proxy_marshal_array_flags(
                wl_surface,
                WL_SURFACE_OP_COMMIT,
                NULL,
                api->wl_proxy_get_version(wl_surface),
                0u,
                NULL);
    }
    api->wl_display_flush(wl_display);

    *out_handle = handle;
    return status;
}

int32_t borealium_wayland_attach_surface(
        void *wl_display,
        void *wl_surface,
        uint32_t content_type,
        int32_t opaque_w,
        int32_t opaque_h,
        uint32_t flags,
        void **out_handle) {
    if (out_handle != NULL) {
        *out_handle = NULL;
    }
    if (wl_display == NULL || wl_surface == NULL || out_handle == NULL) {
        return BOREALIUM_WL_ERR_NULL_ARG;
    }

    BorealiumWlApi api_copy;
    pthread_mutex_lock(&g_wl_mutex);
    bool resolved = resolve_system_wayland_api_locked();
    if (resolved) {
        api_copy = g_wl_dl_api;
    }
    pthread_mutex_unlock(&g_wl_mutex);

    if (!resolved) {
        return BOREALIUM_WL_ERR_NO_WAYLAND;
    }
    return borealium_wayland_attach_surface_with_api(
            &api_copy, wl_display, wl_surface, content_type, opaque_w, opaque_h, flags, out_handle);
}

int32_t borealium_wayland_update_surface(
        void *handle_ptr,
        uint32_t content_type,
        int32_t opaque_w,
        int32_t opaque_h,
        uint32_t flags) {
    BorealiumWlSurfaceHandle *handle = (BorealiumWlSurfaceHandle *) handle_ptr;
    if (handle == NULL) {
        return BOREALIUM_WL_ERR_NULL_ARG;
    }
    if ((flags & BOREALIUM_WL_FLAG_SET_CONTENT_TYPE) != 0u
            && content_type > BOREALIUM_WL_CONTENT_TYPE_GAME) {
        return BOREALIUM_WL_ERR_INVALID_ARG;
    }

    const BorealiumWlApi *api = &handle->api;
    int32_t status = BOREALIUM_WL_STATUS_UNSUPPORTED;

    if ((flags & BOREALIUM_WL_FLAG_SET_CONTENT_TYPE) != 0u && handle->content_type_obj != NULL) {
        union borealium_wl_argument set_ct_args[1];
        set_ct_args[0].u = content_type;
        api->wl_proxy_marshal_array_flags(
                handle->content_type_obj,
                WP_CT_OP_SET_CONTENT_TYPE,
                NULL,
                api->wl_proxy_get_version(handle->content_type_obj),
                0u,
                set_ct_args);
        status |= BOREALIUM_WL_STATUS_CONTENT_TYPE_SET;
    }

    if ((flags & BOREALIUM_WL_FLAG_SET_OPAQUE) != 0u && handle->compositor != NULL) {
        if (apply_opaque_region(api, handle->compositor, handle->surface, opaque_w, opaque_h)) {
            status |= BOREALIUM_WL_STATUS_OPAQUE_SET;
        }
    }

    if ((flags & BOREALIUM_WL_FLAG_COMMIT) != 0u && status != BOREALIUM_WL_STATUS_UNSUPPORTED) {
        api->wl_proxy_marshal_array_flags(
                handle->surface,
                WL_SURFACE_OP_COMMIT,
                NULL,
                api->wl_proxy_get_version(handle->surface),
                0u,
                NULL);
    }

    if (status != BOREALIUM_WL_STATUS_UNSUPPORTED) {
        api->wl_display_flush(handle->display);
    }
    return status;
}

void borealium_wayland_detach_surface(void *handle_ptr) {
    BorealiumWlSurfaceHandle *handle = (BorealiumWlSurfaceHandle *) handle_ptr;
    if (handle == NULL) {
        return;
    }

    const BorealiumWlApi *api = &handle->api;
    if (handle->content_type_obj != NULL) {
        api->wl_proxy_marshal_array_flags(
                handle->content_type_obj,
                WP_CT_OP_DESTROY,
                NULL,
                api->wl_proxy_get_version(handle->content_type_obj),
                WL_MARSHAL_FLAG_DESTROY_BIT,
                NULL);
        handle->content_type_obj = NULL;
    }
    if (handle->compositor != NULL) {
        api->wl_proxy_destroy(handle->compositor);
        handle->compositor = NULL;
    }
    if (handle->display != NULL) {
        api->wl_display_flush(handle->display);
    }

    pthread_mutex_lock(&g_wl_mutex);
    surface_release_locked(handle->surface);
    pthread_mutex_unlock(&g_wl_mutex);

    free(handle);
}
