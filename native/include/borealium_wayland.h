#ifndef BOREALIUM_WAYLAND_H
#define BOREALIUM_WAYLAND_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Matches wp_content_type_v1::type enum from staging/content-type/content-type-v1.xml. */
#define BOREALIUM_WL_CONTENT_TYPE_NONE   0u
#define BOREALIUM_WL_CONTENT_TYPE_PHOTO  1u
#define BOREALIUM_WL_CONTENT_TYPE_VIDEO  2u
#define BOREALIUM_WL_CONTENT_TYPE_GAME   3u

/* Request flags for attach / update. */
#define BOREALIUM_WL_FLAG_SET_CONTENT_TYPE (1u << 0)
#define BOREALIUM_WL_FLAG_SET_OPAQUE       (1u << 1)
#define BOREALIUM_WL_FLAG_COMMIT           (1u << 2)

/* Non-negative status bitmask returned by attach / update. */
#define BOREALIUM_WL_STATUS_UNSUPPORTED      0
#define BOREALIUM_WL_STATUS_CONTENT_TYPE_SET (1 << 0)
#define BOREALIUM_WL_STATUS_OPAQUE_SET       (1 << 1)

/* Negative error codes returned by attach / update. */
#define BOREALIUM_WL_ERR_NULL_ARG         (-1)
#define BOREALIUM_WL_ERR_NO_WAYLAND       (-2)
#define BOREALIUM_WL_ERR_INVALID_ARG      (-3)
#define BOREALIUM_WL_ERR_ALREADY_ATTACHED (-4)
#define BOREALIUM_WL_ERR_ALLOC            (-5)
#define BOREALIUM_WL_ERR_ROUNDTRIP        (-6)

/* Self-contained Wayland C ABI definitions (matches wayland-util.h / wayland-client-core.h). */
struct borealium_wl_interface;

struct borealium_wl_message {
    const char *name;
    const char *signature;
    const struct borealium_wl_interface **types;
};

struct borealium_wl_interface {
    const char *name;
    int version;
    int method_count;
    const struct borealium_wl_message *methods;
    int event_count;
    const struct borealium_wl_message *events;
};

union borealium_wl_argument {
    int32_t i;
    uint32_t u;
    int32_t f;
    const char *s;
    void *o;
    uint32_t n;
    void *a;
    int32_t h;
};

/*
 * Runtime-resolved libwayland-client function table (populated via dlopen/dlsym, or
 * injected directly by unit tests for deterministic protocol verification).
 */
typedef struct {
    void *(*wl_display_create_queue)(void *display);
    void (*wl_event_queue_destroy)(void *queue);
    int (*wl_display_roundtrip_queue)(void *display, void *queue);
    int (*wl_display_flush)(void *display);
    void *(*wl_proxy_create_wrapper)(void *proxy);
    void (*wl_proxy_wrapper_destroy)(void *proxy_wrapper);
    void (*wl_proxy_set_queue)(void *proxy, void *queue);
    uint32_t (*wl_proxy_get_version)(void *proxy);
    int (*wl_proxy_add_listener)(void *proxy, void (**implementation)(void), void *data);
    void *(*wl_proxy_marshal_array_flags)(
            void *proxy,
            uint32_t opcode,
            const struct borealium_wl_interface *interface,
            uint32_t version,
            uint32_t flags,
            union borealium_wl_argument *args);
    void (*wl_proxy_destroy)(void *proxy);

    const struct borealium_wl_interface *wl_registry_interface;
    const struct borealium_wl_interface *wl_compositor_interface;
    const struct borealium_wl_interface *wl_region_interface;
    const struct borealium_wl_interface *wl_surface_interface;
} BorealiumWlApi;

/*
 * Attaches a persistent wp_content_type_v1 object (when supported by the compositor) and
 * optionally sets the surface's full opaque region via an isolated temporary wl_event_queue.
 *
 * The wp_content_type_v1 and wl_compositor proxies are detached from the temporary queue
 * before it is destroyed and remain alive in *out_handle until borealium_wayland_detach_surface()
 * is called (before SDL_DestroyWindow).
 *
 * Returns a non-negative bitmask of BOREALIUM_WL_STATUS_* flags, or a negative BOREALIUM_WL_ERR_*.
 */
__attribute__((visibility("default")))
int32_t borealium_wayland_attach_surface(
        void *wl_display,
        void *wl_surface,
        uint32_t content_type,
        int32_t opaque_w,
        int32_t opaque_h,
        uint32_t flags,
        void **out_handle);

/*
 * Same as borealium_wayland_attach_surface() using an explicit BorealiumWlApi table
 * (intended for deterministic unit testing without a live Wayland compositor).
 */
__attribute__((visibility("default")))
int32_t borealium_wayland_attach_surface_with_api(
        const BorealiumWlApi *api,
        void *wl_display,
        void *wl_surface,
        uint32_t content_type,
        int32_t opaque_w,
        int32_t opaque_h,
        uint32_t flags,
        void **out_handle);

/*
 * Zero-roundtrip update of content type and/or opaque region on an already attached surface.
 * Returns a non-negative bitmask of BOREALIUM_WL_STATUS_* flags, or a negative BOREALIUM_WL_ERR_*.
 */
__attribute__((visibility("default")))
int32_t borealium_wayland_update_surface(
        void *handle,
        uint32_t content_type,
        int32_t opaque_w,
        int32_t opaque_h,
        uint32_t flags);

/*
 * Cleanly destroys wp_content_type_v1 and wl_compositor proxies owned by handle, flushes
 * the display, removes the surface from the duplicate-attach guard, and frees handle.
 * Safe no-op when handle == NULL.
 */
__attribute__((visibility("default")))
void borealium_wayland_detach_surface(void *handle);

#ifdef __cplusplus
}
#endif

#endif /* BOREALIUM_WAYLAND_H */
