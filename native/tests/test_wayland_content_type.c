#include "borealium_wayland.h"

#include <assert.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef enum {
    OBJ_DISPLAY = 1,
    OBJ_DISPLAY_WRAPPER,
    OBJ_SURFACE,
    OBJ_REGISTRY,
    OBJ_CT_MANAGER,
    OBJ_CONTENT_TYPE,
    OBJ_COMPOSITOR,
    OBJ_REGION
} MockObjKind;

typedef struct {
    MockObjKind kind;
    uint32_t version;
    void *queue;
    bool destroyed;
    void (**listener)(void);
    void *listener_data;
} MockProxy;

typedef struct {
    bool advertise_ct_manager;
    bool advertise_compositor;
    bool fail_roundtrip;
    int roundtrips;
    int flushes;
    int queues_created;
    int queues_destroyed;
    int ct_created;
    int ct_set_calls;
    uint32_t last_content_type;
    int ct_destroyed;
    int ct_manager_destroyed;
    int regions_created;
    int regions_destroyed;
    int opaque_set_calls;
    int32_t last_opaque_x;
    int32_t last_opaque_y;
    int32_t last_opaque_w;
    int32_t last_opaque_h;
    int commits;
    MockProxy proxies[64];
    int proxy_count;
} MockWlState;

static MockWlState g_wl;

static const struct borealium_wl_interface g_mock_registry_iface = { "wl_registry", 1, 0, NULL, 0, NULL };
static const struct borealium_wl_interface g_mock_compositor_iface = { "wl_compositor", 4, 0, NULL, 0, NULL };
static const struct borealium_wl_interface g_mock_region_iface = { "wl_region", 1, 0, NULL, 0, NULL };
static const struct borealium_wl_interface g_mock_surface_iface = { "wl_surface", 4, 0, NULL, 0, NULL };

static MockProxy *alloc_proxy(MockObjKind kind, uint32_t version, void *queue) {
    assert(g_wl.proxy_count < 64);
    MockProxy *p = &g_wl.proxies[g_wl.proxy_count++];
    memset(p, 0, sizeof(*p));
    p->kind = kind;
    p->version = version;
    p->queue = queue;
    p->destroyed = false;
    return p;
}

static void *mock_create_queue(void *display) {
    assert(display != NULL);
    g_wl.queues_created++;
    return (void *) (uintptr_t) (0x9000u + (uintptr_t) g_wl.queues_created);
}

static void mock_destroy_queue(void *queue) {
    assert(queue != NULL);
    /* Critical Wayland safety invariant: NO live proxy may still reference this queue! */
    for (int i = 0; i < g_wl.proxy_count; i++) {
        if (!g_wl.proxies[i].destroyed) {
            assert(g_wl.proxies[i].queue != queue);
        }
    }
    g_wl.queues_destroyed++;
}

static int mock_roundtrip_queue(void *display, void *queue) {
    assert(display != NULL && queue != NULL);
    g_wl.roundtrips++;
    if (g_wl.fail_roundtrip) {
        return -1;
    }
    /* Dispatch global advertisements to any live registry on this queue. */
    for (int i = 0; i < g_wl.proxy_count; i++) {
        MockProxy *p = &g_wl.proxies[i];
        if (!p->destroyed && p->kind == OBJ_REGISTRY && p->queue == queue && p->listener != NULL) {
            typedef void (*GlobalFn)(void *, void *, uint32_t, const char *, uint32_t);
            GlobalFn on_global;
            memcpy(&on_global, &p->listener[0], sizeof(on_global));
            if (g_wl.advertise_compositor) {
                on_global(p->listener_data, p, 10u, "wl_compositor", 4u);
            }
            if (g_wl.advertise_ct_manager) {
                on_global(p->listener_data, p, 42u, "wp_content_type_manager_v1", 1u);
            }
        }
    }
    return 0;
}

static int mock_flush(void *display) {
    assert(display != NULL);
    g_wl.flushes++;
    return 0;
}

static void *mock_create_wrapper(void *proxy) {
    MockProxy *src = (MockProxy *) proxy;
    assert(src != NULL && src->kind == OBJ_DISPLAY);
    return alloc_proxy(OBJ_DISPLAY_WRAPPER, src->version, src->queue);
}

static void mock_wrapper_destroy(void *proxy_wrapper) {
    MockProxy *p = (MockProxy *) proxy_wrapper;
    assert(p != NULL && p->kind == OBJ_DISPLAY_WRAPPER && !p->destroyed);
    p->destroyed = true;
}

static void mock_set_queue(void *proxy, void *queue) {
    MockProxy *p = (MockProxy *) proxy;
    assert(p != NULL && !p->destroyed);
    p->queue = queue;
}

static uint32_t mock_get_version(void *proxy) {
    MockProxy *p = (MockProxy *) proxy;
    assert(p != NULL && !p->destroyed);
    return p->version;
}

static int mock_add_listener(void *proxy, void (**impl)(void), void *data) {
    MockProxy *p = (MockProxy *) proxy;
    assert(p != NULL && !p->destroyed && impl != NULL);
    p->listener = impl;
    p->listener_data = data;
    return 0;
}

static void mock_proxy_destroy(void *proxy) {
    MockProxy *p = (MockProxy *) proxy;
    assert(p != NULL && !p->destroyed);
    p->destroyed = true;
}

static void *mock_marshal_array_flags(
        void *proxy_ptr,
        uint32_t opcode,
        const struct borealium_wl_interface *iface,
        uint32_t version,
        uint32_t flags,
        union borealium_wl_argument *args) {
    MockProxy *p = (MockProxy *) proxy_ptr;
    assert(p != NULL && !p->destroyed);

    if (p->kind == OBJ_DISPLAY_WRAPPER && opcode == 1u) {
        assert(iface == &g_mock_registry_iface);
        return alloc_proxy(OBJ_REGISTRY, 1u, p->queue);
    }
    if (p->kind == OBJ_REGISTRY && opcode == 0u) {
        assert(args != NULL && iface != NULL);
        if (strcmp(iface->name, "wp_content_type_manager_v1") == 0) {
            assert(args[0].u == 42u && version == 1u);
            /* Verify runtime patching of wl_surface_interface in request types! */
            assert(iface->method_count == 2);
            assert(iface->methods[1].types[1] == &g_mock_surface_iface);
            return alloc_proxy(OBJ_CT_MANAGER, version, p->queue);
        }
        if (strcmp(iface->name, "wl_compositor") == 0) {
            assert(args[0].u == 10u && version == 1u);
            return alloc_proxy(OBJ_COMPOSITOR, version, p->queue);
        }
        assert(!"Unexpected wl_registry_bind interface");
    }
    if (p->kind == OBJ_CT_MANAGER) {
        if (opcode == 1u) {
            assert(args != NULL && args[1].o != NULL);
            g_wl.ct_created++;
            return alloc_proxy(OBJ_CONTENT_TYPE, 1u, p->queue);
        }
        if (opcode == 0u) {
            assert((flags & 1u) != 0u);
            p->destroyed = true;
            g_wl.ct_manager_destroyed++;
            return NULL;
        }
    }
    if (p->kind == OBJ_CONTENT_TYPE) {
        if (opcode == 1u) {
            assert(args != NULL);
            g_wl.ct_set_calls++;
            g_wl.last_content_type = args[0].u;
            return NULL;
        }
        if (opcode == 0u) {
            assert((flags & 1u) != 0u);
            p->destroyed = true;
            g_wl.ct_destroyed++;
            return NULL;
        }
    }
    if (p->kind == OBJ_COMPOSITOR && opcode == 1u) {
        assert(iface == &g_mock_region_iface);
        g_wl.regions_created++;
        return alloc_proxy(OBJ_REGION, 1u, p->queue);
    }
    if (p->kind == OBJ_REGION) {
        if (opcode == 1u) {
            assert(args != NULL);
            g_wl.last_opaque_x = args[0].i;
            g_wl.last_opaque_y = args[1].i;
            g_wl.last_opaque_w = args[2].i;
            g_wl.last_opaque_h = args[3].i;
            return NULL;
        }
        if (opcode == 0u) {
            assert((flags & 1u) != 0u);
            p->destroyed = true;
            g_wl.regions_destroyed++;
            return NULL;
        }
    }
    if (p->kind == OBJ_SURFACE) {
        if (opcode == 4u) {
            assert(args != NULL);
            g_wl.opaque_set_calls++;
            return NULL;
        }
        if (opcode == 6u) {
            g_wl.commits++;
            return NULL;
        }
    }

    assert(!"Unhandled Wayland marshal call");
    return NULL;
}

static BorealiumWlApi make_mock_api(void) {
    BorealiumWlApi api;
    memset(&api, 0, sizeof(api));
    api.wl_display_create_queue = mock_create_queue;
    api.wl_event_queue_destroy = mock_destroy_queue;
    api.wl_display_roundtrip_queue = mock_roundtrip_queue;
    api.wl_display_flush = mock_flush;
    api.wl_proxy_create_wrapper = mock_create_wrapper;
    api.wl_proxy_wrapper_destroy = mock_wrapper_destroy;
    api.wl_proxy_set_queue = mock_set_queue;
    api.wl_proxy_get_version = mock_get_version;
    api.wl_proxy_add_listener = mock_add_listener;
    api.wl_proxy_marshal_array_flags = mock_marshal_array_flags;
    api.wl_proxy_destroy = mock_proxy_destroy;
    api.wl_registry_interface = &g_mock_registry_iface;
    api.wl_compositor_interface = &g_mock_compositor_iface;
    api.wl_region_interface = &g_mock_region_iface;
    api.wl_surface_interface = &g_mock_surface_iface;
    return api;
}

static void reset_wl(bool adv_ct, bool adv_comp, bool fail_rt) {
    memset(&g_wl, 0, sizeof(g_wl));
    g_wl.advertise_ct_manager = adv_ct;
    g_wl.advertise_compositor = adv_comp;
    g_wl.fail_roundtrip = fail_rt;
}

static void test_hyprland_full_lifecycle(void) {
    reset_wl(true, true, false);
    BorealiumWlApi api = make_mock_api();
    MockProxy *display = alloc_proxy(OBJ_DISPLAY, 0u, NULL);
    MockProxy *surface = alloc_proxy(OBJ_SURFACE, 4u, NULL);
    void *handle = NULL;

    int32_t rc = borealium_wayland_attach_surface_with_api(
            &api, display, surface,
            BOREALIUM_WL_CONTENT_TYPE_GAME,
            3456, 2234,
            BOREALIUM_WL_FLAG_SET_CONTENT_TYPE | BOREALIUM_WL_FLAG_SET_OPAQUE,
            &handle);
    assert(rc == (BOREALIUM_WL_STATUS_CONTENT_TYPE_SET | BOREALIUM_WL_STATUS_OPAQUE_SET));
    assert(handle != NULL);
    assert(g_wl.roundtrips == 1);
    assert(g_wl.flushes == 1);
    assert(g_wl.queues_created == 1 && g_wl.queues_destroyed == 1);
    assert(g_wl.ct_created == 1 && g_wl.ct_set_calls == 1 && g_wl.last_content_type == BOREALIUM_WL_CONTENT_TYPE_GAME);
    assert(g_wl.ct_manager_destroyed == 1);
    assert(g_wl.ct_destroyed == 0); /* MUST stay alive while window is open! */
    assert(g_wl.regions_created == 1 && g_wl.regions_destroyed == 1);
    assert(g_wl.opaque_set_calls == 1 && g_wl.last_opaque_w == 3456 && g_wl.last_opaque_h == 2234);
    assert(g_wl.commits == 0);

    /* Duplicate attach on the same wl_surface MUST be rejected before touching Wayland! */
    void *dup_handle = (void *) (uintptr_t) 0x1;
    int32_t dup_rc = borealium_wayland_attach_surface_with_api(
            &api, display, surface,
            BOREALIUM_WL_CONTENT_TYPE_GAME,
            3456, 2234,
            BOREALIUM_WL_FLAG_SET_CONTENT_TYPE,
            &dup_handle);
    assert(dup_rc == BOREALIUM_WL_ERR_ALREADY_ATTACHED);
    assert(dup_handle == NULL);
    assert(g_wl.roundtrips == 1 && g_wl.ct_created == 1);

    /* Zero-roundtrip resize / fullscreen update */
    int32_t upd_rc = borealium_wayland_update_surface(
            handle, BOREALIUM_WL_CONTENT_TYPE_GAME, 1920, 1080, BOREALIUM_WL_FLAG_SET_OPAQUE);
    assert(upd_rc == BOREALIUM_WL_STATUS_OPAQUE_SET);
    assert(g_wl.roundtrips == 1); /* ZERO extra roundtrips! */
    assert(g_wl.flushes == 2);
    assert(g_wl.opaque_set_calls == 2 && g_wl.last_opaque_w == 1920 && g_wl.last_opaque_h == 1080);
    assert(g_wl.regions_created == 2 && g_wl.regions_destroyed == 2);

    /* Clean detach before SDL_DestroyWindow */
    borealium_wayland_detach_surface(handle);
    assert(g_wl.ct_destroyed == 1);
    assert(g_wl.flushes == 3);

    /* Verify every created proxy (except external display & surface) is cleanly destroyed */
    for (int i = 2; i < g_wl.proxy_count; i++) {
        assert(g_wl.proxies[i].destroyed);
    }

    /* Surface guard released: re-attach succeeds cleanly */
    void *reattach = NULL;
    int32_t rc2 = borealium_wayland_attach_surface_with_api(
            &api, display, surface,
            BOREALIUM_WL_CONTENT_TYPE_GAME,
            1728, 1117,
            BOREALIUM_WL_FLAG_SET_CONTENT_TYPE | BOREALIUM_WL_FLAG_SET_OPAQUE | BOREALIUM_WL_FLAG_COMMIT,
            &reattach);
    assert(rc2 == (BOREALIUM_WL_STATUS_CONTENT_TYPE_SET | BOREALIUM_WL_STATUS_OPAQUE_SET));
    assert(reattach != NULL && g_wl.commits == 1);
    borealium_wayland_detach_surface(reattach);
}

static void test_missing_protocol_and_error_fallbacks(void) {
    BorealiumWlApi api = make_mock_api();

    /* 1. Compositor lacks wp_content_type_manager_v1 (only wl_compositor present) */
    reset_wl(false, true, false);
    MockProxy *display = alloc_proxy(OBJ_DISPLAY, 0u, NULL);
    MockProxy *surface = alloc_proxy(OBJ_SURFACE, 4u, NULL);
    void *handle = NULL;
    int32_t rc = borealium_wayland_attach_surface_with_api(
            &api, display, surface,
            BOREALIUM_WL_CONTENT_TYPE_GAME, 1280, 720,
            BOREALIUM_WL_FLAG_SET_CONTENT_TYPE | BOREALIUM_WL_FLAG_SET_OPAQUE,
            &handle);
    assert(rc == BOREALIUM_WL_STATUS_OPAQUE_SET);
    assert(handle != NULL && g_wl.ct_created == 0 && g_wl.opaque_set_calls == 1);
    borealium_wayland_detach_surface(handle);

    /* 2. Compositor lacks BOTH globals -> graceful UNSUPPORTED and surface guard released */
    reset_wl(false, false, false);
    display = alloc_proxy(OBJ_DISPLAY, 0u, NULL);
    surface = alloc_proxy(OBJ_SURFACE, 4u, NULL);
    handle = NULL;
    rc = borealium_wayland_attach_surface_with_api(
            &api, display, surface,
            BOREALIUM_WL_CONTENT_TYPE_GAME, 1280, 720,
            BOREALIUM_WL_FLAG_SET_CONTENT_TYPE | BOREALIUM_WL_FLAG_SET_OPAQUE,
            &handle);
    assert(rc == BOREALIUM_WL_STATUS_UNSUPPORTED);
    assert(handle == NULL);

    /* 3. Roundtrip failure -> ERR_ROUNDTRIP, queue destroyed, surface guard released */
    reset_wl(true, true, true);
    display = alloc_proxy(OBJ_DISPLAY, 0u, NULL);
    surface = alloc_proxy(OBJ_SURFACE, 4u, NULL);
    rc = borealium_wayland_attach_surface_with_api(
            &api, display, surface,
            BOREALIUM_WL_CONTENT_TYPE_GAME, 1280, 720,
            BOREALIUM_WL_FLAG_SET_CONTENT_TYPE, &handle);
    assert(rc == BOREALIUM_WL_ERR_ROUNDTRIP);
    assert(handle == NULL && g_wl.queues_destroyed == 1);

    /* 4. Null / invalid args */
    assert(borealium_wayland_attach_surface_with_api(&api, NULL, surface, 3u, 100, 100, 1u, &handle) == BOREALIUM_WL_ERR_NULL_ARG);
    assert(borealium_wayland_attach_surface_with_api(&api, display, NULL, 3u, 100, 100, 1u, &handle) == BOREALIUM_WL_ERR_NULL_ARG);
    assert(borealium_wayland_attach_surface_with_api(&api, display, surface, 3u, 100, 100, 1u, NULL) == BOREALIUM_WL_ERR_NULL_ARG);
    assert(borealium_wayland_attach_surface_with_api(NULL, display, surface, 3u, 100, 100, 1u, &handle) == BOREALIUM_WL_ERR_NO_WAYLAND);
    assert(borealium_wayland_attach_surface_with_api(&api, display, surface, 99u, 100, 100, 1u, &handle) == BOREALIUM_WL_ERR_INVALID_ARG);
    assert(borealium_wayland_update_surface(NULL, 3u, 100, 100, 1u) == BOREALIUM_WL_ERR_NULL_ARG);
    borealium_wayland_detach_surface(NULL);
}

int main(void) {
    test_hyprland_full_lifecycle();
    test_missing_protocol_and_error_fallbacks();
    printf("test_wayland_content_type: ALL PASSED\n");
    return 0;
}
