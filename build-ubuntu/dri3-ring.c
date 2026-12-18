/* Mesa's DRI3 loader prefers the most recently returned idle back buffer
 * (highest last_swap) to minimize buffer age. On virtio-gpu, Xorg sends
 * PresentIdleNotify as soon as the virtual display flips, before Android's
 * SurfaceFlinger releases the previous frame. Reusing that buffer immediately
 * creates an A -> B -> A loop that triggers extra preservation copies and
 * glClientWaitSync stalls on the host.
 *
 * Holding the PresentIdleNotify for the previous flipped pixmap until a third
 * pixmap is presented turns back-buffer selection into an A -> B -> C -> A
 * ring without adding extra GPU memory or patching Mesa/Mutter/Xorg. Only
 * org.gnome.Shell@x11.service loads this library.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define UVM_MAX_WINDOWS 16
#define UVM_XCB_GE_GENERIC 35
#define UVM_PRESENT_COMPLETE_NOTIFY 1
#define UVM_PRESENT_IDLE_NOTIFY 2
#define UVM_PRESENT_COMPLETE_KIND_PIXMAP 0
#define UVM_PRESENT_COMPLETE_MODE_FLIP 1

typedef struct {
    uint32_t sequence;
} uvm_void_cookie_t;

typedef struct {
    uint8_t response_type;
    uint8_t extension;
    uint16_t sequence;
    uint32_t length;
    uint16_t event_type;
    uint8_t kind;
    uint8_t mode;
    uint32_t event;
    uint32_t window;
    uint32_t serial;
    uint32_t pixmap;
} uvm_present_event_t;

struct ring_window {
    void *conn;
    void *se;
    uint32_t window;
    uint32_t last;
    uint32_t prev;
    bool flip;
    uvm_present_event_t *held;
};

typedef uvm_void_cookie_t (*present_pixmap_fn)(
    void *c, uint32_t window, uint32_t pixmap, uint32_t serial,
    uint32_t valid, uint32_t update, int16_t x_off, int16_t y_off,
    uint32_t target_crtc, uint32_t wait_fence, uint32_t idle_fence,
    uint32_t options, uint64_t target_msc, uint64_t divisor,
    uint64_t remainder, uint32_t notifies_len, const void *notifies);
typedef uvm_present_event_t *(*poll_special_fn)(void *c, void *se);
typedef uvm_present_event_t *(*wait_special_fn)(void *c, void *se);
typedef void (*unregister_special_fn)(void *c, void *se);

static present_pixmap_fn real_xcb_present_pixmap;
static poll_special_fn real_xcb_poll_for_special_event;
static wait_special_fn real_xcb_wait_for_special_event;
static unregister_special_fn real_xcb_unregister_for_special_event;

static pthread_once_t present_once = PTHREAD_ONCE_INIT;
static pthread_once_t xcb_once = PTHREAD_ONCE_INIT;
static pthread_mutex_t ring_lock = PTHREAD_MUTEX_INITIALIZER;
static struct ring_window windows[UVM_MAX_WINDOWS];

static void *resolve_symbol(const char *lib, const char *sym)
{
    void *ptr = dlsym(RTLD_NEXT, sym);
    if (ptr != NULL) {
        return ptr;
    }
    /* libGLX_mesa.so.0 is dlopen'd with RTLD_LOCAL, so its libxcb-present
     * dependency is not always visible through RTLD_NEXT.
     */
    void *handle = dlopen(lib, RTLD_LAZY | RTLD_LOCAL);
    return handle != NULL ? dlsym(handle, sym) : NULL;
}

static void init_present(void)
{
    void *sym = resolve_symbol("libxcb-present.so.0", "xcb_present_pixmap");
    memcpy(&real_xcb_present_pixmap, &sym, sizeof(sym));
}

static void init_xcb(void)
{
    void *poll = resolve_symbol("libxcb.so.1", "xcb_poll_for_special_event");
    void *wait = resolve_symbol("libxcb.so.1", "xcb_wait_for_special_event");
    void *unreg = resolve_symbol("libxcb.so.1", "xcb_unregister_for_special_event");
    memcpy(&real_xcb_poll_for_special_event, &poll, sizeof(poll));
    memcpy(&real_xcb_wait_for_special_event, &wait, sizeof(wait));
    memcpy(&real_xcb_unregister_for_special_event, &unreg, sizeof(unreg));
}

static struct ring_window *find_window_locked(void *conn, uint32_t window, bool create)
{
    struct ring_window *empty = NULL;
    struct ring_window *reclaim = NULL;

    for (size_t i = 0; i < UVM_MAX_WINDOWS; i++) {
        if (windows[i].conn == conn && windows[i].window == window) {
            return &windows[i];
        }
        if (windows[i].conn == NULL && empty == NULL) {
            empty = &windows[i];
        } else if (windows[i].held == NULL && reclaim == NULL) {
            reclaim = &windows[i];
        }
    }
    if (!create) {
        return NULL;
    }
    struct ring_window *slot = empty != NULL ? empty : reclaim;
    if (slot != NULL) {
        memset(slot, 0, sizeof(*slot));
        slot->conn = conn;
        slot->window = window;
    }
    return slot;
}

uvm_void_cookie_t xcb_present_pixmap(
    void *c, uint32_t window, uint32_t pixmap, uint32_t serial,
    uint32_t valid, uint32_t update, int16_t x_off, int16_t y_off,
    uint32_t target_crtc, uint32_t wait_fence, uint32_t idle_fence,
    uint32_t options, uint64_t target_msc, uint64_t divisor,
    uint64_t remainder, uint32_t notifies_len, const void *notifies)
{
    pthread_once(&present_once, init_present);
    pthread_mutex_lock(&ring_lock);
    struct ring_window *slot = find_window_locked(c, window, true);
    if (slot != NULL) {
        slot->prev = slot->last;
        slot->last = pixmap;
    }
    pthread_mutex_unlock(&ring_lock);

    if (real_xcb_present_pixmap == NULL) {
        return (uvm_void_cookie_t){ 0 };
    }
    return real_xcb_present_pixmap(
        c, window, pixmap, serial, valid, update, x_off, y_off, target_crtc,
        wait_fence, idle_fence, options, target_msc, divisor, remainder,
        notifies_len, notifies);
}

uvm_present_event_t *xcb_poll_for_special_event(void *c, void *se)
{
    pthread_once(&xcb_once, init_xcb);

    pthread_mutex_lock(&ring_lock);
    for (size_t i = 0; i < UVM_MAX_WINDOWS; i++) {
        struct ring_window *slot = &windows[i];
        if (slot->conn == c && slot->se == se && slot->held != NULL &&
            (!slot->flip || (slot->held->pixmap != slot->prev &&
                             slot->held->pixmap != slot->last))) {
            uvm_present_event_t *e = slot->held;
            slot->held = NULL;
            pthread_mutex_unlock(&ring_lock);
            return e;
        }
    }
    pthread_mutex_unlock(&ring_lock);

    if (real_xcb_poll_for_special_event == NULL) {
        return NULL;
    }
    for (;;) {
        uvm_present_event_t *e = real_xcb_poll_for_special_event(c, se);
        if (e == NULL || (e->response_type & 0x7f) != UVM_XCB_GE_GENERIC) {
            return e;
        }

        pthread_mutex_lock(&ring_lock);
        struct ring_window *slot = find_window_locked(c, e->window, false);
        if (slot == NULL) {
            pthread_mutex_unlock(&ring_lock);
            return e;
        }
        slot->se = se;
        if (e->event_type == UVM_PRESENT_COMPLETE_NOTIFY &&
            e->kind == UVM_PRESENT_COMPLETE_KIND_PIXMAP) {
            slot->flip = (e->mode == UVM_PRESENT_COMPLETE_MODE_FLIP);
            pthread_mutex_unlock(&ring_lock);
            return e;
        }
        if (e->event_type == UVM_PRESENT_IDLE_NOTIFY && slot->flip &&
            slot->held == NULL &&
            (e->pixmap == slot->prev || e->pixmap == slot->last)) {
            slot->held = e;
            pthread_mutex_unlock(&ring_lock);
            continue;
        }
        pthread_mutex_unlock(&ring_lock);
        return e;
    }
}

uvm_present_event_t *xcb_wait_for_special_event(void *c, void *se)
{
    pthread_once(&xcb_once, init_xcb);

    pthread_mutex_lock(&ring_lock);
    for (size_t i = 0; i < UVM_MAX_WINDOWS; i++) {
        struct ring_window *slot = &windows[i];
        if (slot->conn == c && slot->se == se && slot->held != NULL) {
            uvm_present_event_t *e = slot->held;
            slot->held = NULL;
            pthread_mutex_unlock(&ring_lock);
            return e;
        }
    }
    pthread_mutex_unlock(&ring_lock);

    if (real_xcb_wait_for_special_event == NULL) {
        return NULL;
    }
    uvm_present_event_t *e = real_xcb_wait_for_special_event(c, se);
    if (e != NULL && (e->response_type & 0x7f) == UVM_XCB_GE_GENERIC &&
        e->event_type == UVM_PRESENT_COMPLETE_NOTIFY &&
        e->kind == UVM_PRESENT_COMPLETE_KIND_PIXMAP) {
        pthread_mutex_lock(&ring_lock);
        struct ring_window *slot = find_window_locked(c, e->window, false);
        if (slot != NULL) {
            slot->se = se;
            slot->flip = (e->mode == UVM_PRESENT_COMPLETE_MODE_FLIP);
        }
        pthread_mutex_unlock(&ring_lock);
    }
    return e;
}

void xcb_unregister_for_special_event(void *c, void *se)
{
    pthread_once(&xcb_once, init_xcb);

    pthread_mutex_lock(&ring_lock);
    for (size_t i = 0; i < UVM_MAX_WINDOWS; i++) {
        if (windows[i].conn == c && windows[i].se == se) {
            free(windows[i].held);
            memset(&windows[i], 0, sizeof(windows[i]));
        }
    }
    pthread_mutex_unlock(&ring_lock);

    if (real_xcb_unregister_for_special_event != NULL) {
        real_xcb_unregister_for_special_event(c, se);
    }
}
