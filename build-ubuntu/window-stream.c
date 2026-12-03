/* SPDX-License-Identifier: GPL-2.0-or-later */
#include <X11/Xatom.h>
#include <X11/Xlib.h>
#include <X11/Xutil.h>
#include <X11/XKBlib.h>
#include <X11/keysym.h>
#include <X11/extensions/Xcomposite.h>
#include <X11/extensions/Xdamage.h>
#include <X11/extensions/Xrender.h>
#include <X11/extensions/XTest.h>
#include <X11/extensions/sync.h>
#include <arpa/inet.h>
#include <drm.h>
#include <errno.h>
#include <poll.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>
#include <virtgpu_drm.h>
#include <xcb/dri3.h>

enum { MAX_LAYERS = 16, MIN_WIDTH = 320, MIN_HEIGHT = 240, MAX_WIDTH = 2560, MAX_HEIGHT = 1600 };

typedef struct {
    Window window;
    Damage damage;
    int x, y, width, height;
    Visual *visual;
} Layer;

typedef struct {
    Display *display;
    Window root, main;
    xcb_connection_t *xcb;
    int drm, client, damage_event, input_lock;
    Atom clients, pid, active, close_window, state, maximized_vert, maximized_horz;
    const char *launch_id;
    Layer layers[MAX_LAYERS];
    unsigned count, buttons, pressed_count;
    bool pressed[256];
    bool focused, moved, dirty, owns_input;
    unsigned width, height;
    unsigned source_width, source_height;
    Pixmap source;
    Picture picture;
    XSyncFence render_fence;
    int dma_buf;
    uint32_t handle, resource;
} Stream;

static int x_error;

static int record_x_error(Display *display, XErrorEvent *event)
{
    (void)display;
    x_error = event->error_code;
    return 0;
}

static bool gpu_ioctl(int fd, unsigned long request, void *data)
{
    int result;
    do {
        result = ioctl(fd, request, data);
    } while (result < 0 && errno == EINTR);
    return result == 0;
}

static unsigned long *property(Stream *s, Window window, Atom name, Atom type, unsigned long *count)
{
    Atom actual;
    int format;
    unsigned long remaining;
    unsigned char *value = NULL;
    *count = 0;
    if (XGetWindowProperty(s->display, window, name, 0, 4096, False, type, &actual,
                           &format, count, &remaining, &value) != Success ||
        actual != type || format != 32) {
        if (value) XFree(value);
        *count = 0;
        return NULL;
    }
    return (unsigned long *)value;
}

static bool owns_window(Stream *s, Window window)
{
    unsigned long count;
    unsigned long *pid = property(s, window, s->pid, XA_CARDINAL, &count);
    if (!pid || !count) {
        if (pid) XFree(pid);
        return false;
    }
    char file[64];
    snprintf(file, sizeof(file), "/proc/%lu/environ", *pid);
    XFree(pid);
    FILE *env = fopen(file, "re");
    if (!env) return false;
    char *entry = NULL;
    size_t size = 0;
    bool match = false;
    while (getdelim(&entry, &size, '\0', env) > 0) {
        if (!strncmp(entry, "UBUNTUVM_WINDOW_ID=", 19) && !strcmp(entry + 19, s->launch_id)) {
            match = true;
            break;
        }
    }
    free(entry);
    fclose(env);
    return match;
}

static void root_message(Stream *s, Window window, Atom type, long a, long b, long c, long d)
{
    XEvent event = { .xclient = {
        .type = ClientMessage, .display = s->display, .window = window,
        .message_type = type, .format = 32, .data.l = {a, b, c, d, 0},
    }};
    XSendEvent(s->display, s->root, False, SubstructureRedirectMask | SubstructureNotifyMask, &event);
}

static void focus_window(Stream *s)
{
    if (s->main) root_message(s, s->main, s->active, 2, CurrentTime, 0, 0);
}

static void resize_window(Stream *s, unsigned width, unsigned height)
{
    XWindowAttributes screen;
    if (!s->main || !XGetWindowAttributes(s->display, s->root, &screen)) return;
    if (width > (unsigned)screen.width) width = screen.width;
    if (height > (unsigned)screen.height) height = screen.height;
    XWindowChanges changes = { .width = width, .height = height };
    unsigned mask = CWWidth | CWHeight;
    if (!s->moved) mask |= CWX | CWY;
    XReconfigureWMWindow(s->display, s->main, DefaultScreen(s->display), mask, &changes);
    s->moved = true;
}

static bool geometry(Stream *s, Window window, Layer *layer)
{
    XWindowAttributes attr;
    Window child;
    if (!XGetWindowAttributes(s->display, window, &attr) ||
        attr.map_state != IsViewable || attr.class == InputOnly ||
        !XTranslateCoordinates(s->display, window, s->root, 0, 0, &layer->x, &layer->y, &child)) {
        return false;
    }
    *layer = (Layer) { .window = window, .visual = attr.visual, .x = layer->x, .y = layer->y,
                      .width = attr.width, .height = attr.height };
    return true;
}

static bool transient_for_main(Stream *s, Window window)
{
    Window parent;
    for (unsigned depth = 0; depth < MAX_LAYERS &&
         XGetTransientForHint(s->display, window, &parent); depth++) {
        if (parent == s->main) return true;
        if (parent == window || parent == s->root) break;
        window = parent;
    }
    return false;
}

static bool popup_for_app(Stream *s, Window window, const Layer *base)
{
    XWindowAttributes attrs;
    if (!XGetWindowAttributes(s->display, window, &attrs) || !attrs.override_redirect ||
        attrs.map_state != IsViewable || attrs.class != InputOutput ||
        attrs.x + attrs.width <= base->x || attrs.y + attrs.height <= base->y ||
        attrs.x >= base->x + base->width || attrs.y >= base->y + base->height) return false;
    if (owns_window(s, window) || transient_for_main(s, window)) return true;
    /* Many toolkit menus have no WM properties. Compare the owning X client
     * to the primary window via the server's XID allocation mask. */
    unsigned long mask = xcb_get_setup(s->xcb)->resource_id_mask;
    return (window & ~mask) == (s->main & ~mask);
}

static void update_layers(Stream *s, Layer *next, unsigned count)
{
    for (unsigned n = 0; n < count; n++) {
        for (unsigned i = 0; i < s->count; i++) {
            Layer *old = &s->layers[i];
            if (old->window != next[n].window) continue;
            next[n].damage = old->damage;
            old->damage = None;
            if (n != i || old->x != next[n].x || old->y != next[n].y ||
                old->width != next[n].width || old->height != next[n].height) s->dirty = true;
            break;
        }
        if (!next[n].damage) {
            next[n].damage = XDamageCreate(s->display, next[n].window, XDamageReportNonEmpty);
            XSelectInput(s->display, next[n].window, StructureNotifyMask);
            s->dirty = true;
        }
    }
    for (unsigned i = 0; i < s->count; i++) {
        if (s->layers[i].damage) {
            XDamageDestroy(s->display, s->layers[i].damage);
            s->dirty = true;
        }
    }
    memcpy(s->layers, next, count * sizeof(*next));
    s->count = count;
}

static bool discover_windows(Stream *s)
{
    unsigned long size;
    unsigned long *clients = property(s, s->root, s->clients, XA_WINDOW, &size);
    if (!s->main) {
        for (unsigned long i = 0; i < size; i++) {
            Window parent;
            if (!XGetTransientForHint(s->display, clients[i], &parent) && owns_window(s, clients[i])) {
                s->main = clients[i];
                root_message(s, s->main, s->state, 0, s->maximized_vert, s->maximized_horz, 2);
                resize_window(s, s->width, s->height);
                break;
            }
        }
    }
    Layer next[MAX_LAYERS];
    unsigned count = 0;
    bool listed = false;
    if (s->main && geometry(s, s->main, &next[0])) count = 1;
    for (unsigned long i = 0; i < size; i++) {
        Window window = clients[i];
        if (window == s->main) listed = true;
        else if (count && count < MAX_LAYERS && transient_for_main(s, window) &&
                 geometry(s, window, &next[count])) count++;
    }
    if (clients) XFree(clients);
    Window root, parent, *children = NULL;
    unsigned children_count;
    if (count && XQueryTree(s->display, s->root, &root, &parent, &children, &children_count)) {
        for (unsigned i = 0; i < children_count && count < MAX_LAYERS; i++) {
            if (popup_for_app(s, children[i], next) && geometry(s, children[i], &next[count])) count++;
        }
        if (children) XFree(children);
    }
    update_layers(s, next, count);
    return !s->main || listed || count;
}

static void release_source(Stream *s)
{
    if (s->handle) {
        struct drm_gem_close close_handle = { .handle = s->handle };
        gpu_ioctl(s->drm, DRM_IOCTL_GEM_CLOSE, &close_handle);
    }
    if (s->dma_buf >= 0) close(s->dma_buf);
    if (s->picture) XRenderFreePicture(s->display, s->picture);
    if (s->source) XFreePixmap(s->display, s->source);
    s->dma_buf = -1;
    s->handle = s->resource = s->source = s->picture = 0;
}

static bool allocate_source(Stream *s, unsigned width, unsigned height)
{
    release_source(s);
    s->source = XCreatePixmap(s->display, s->root, width, height, 24);
    s->picture = XRenderCreatePicture(s->display, s->source,
                                     XRenderFindStandardFormat(s->display, PictStandardRGB24), 0, NULL);
    XSync(s->display, False);
    xcb_dri3_buffers_from_pixmap_reply_t *buffers = xcb_dri3_buffers_from_pixmap_reply(
        s->xcb, xcb_dri3_buffers_from_pixmap(s->xcb, s->source), NULL);
    if (!buffers) return false;
    int *fds = xcb_dri3_buffers_from_pixmap_reply_fds(s->xcb, buffers);
    bool valid = buffers->nfd == 1 && buffers->depth == 24 && buffers->bpp == 32 &&
        buffers->width == width && buffers->height == height &&
        *xcb_dri3_buffers_from_pixmap_offsets(buffers) == 0;
    if (valid) s->dma_buf = fds[0];
    else for (unsigned i = 0; i < buffers->nfd; i++) close(fds[i]);
    free(buffers);
    if (!valid) return false;
    struct drm_prime_handle prime = { .fd = s->dma_buf };
    if (!gpu_ioctl(s->drm, DRM_IOCTL_PRIME_FD_TO_HANDLE, &prime)) return false;
    s->handle = prime.handle;
    struct drm_virtgpu_resource_info info = { .bo_handle = prime.handle };
    if (!gpu_ioctl(s->drm, DRM_IOCTL_VIRTGPU_RESOURCE_INFO, &info)) return false;
    s->resource = info.res_handle;
    return s->resource != 0;
}

static bool composite_layers(Stream *s)
{
    for (unsigned i = 0; i < s->count; i++) {
        const Layer *layer = &s->layers[i];
        XRenderPictFormat *format = XRenderFindVisualFormat(s->display, layer->visual);
        if (!format) return false;
        Pixmap pixmap = XCompositeNameWindowPixmap(s->display, layer->window);
        Picture picture = XRenderCreatePicture(s->display, pixmap, format, 0, NULL);
        XRenderComposite(s->display, i ? PictOpOver : PictOpSrc, picture, None, s->picture,
                         0, 0, 0, 0, layer->x - s->layers[0].x, layer->y - s->layers[0].y,
                         layer->width, layer->height);
        XRenderFreePicture(s->display, picture);
        XFreePixmap(s->display, pixmap);
        XDamageSubtract(s->display, layer->damage, None, None);
    }
    /* Glamor flushes its pending GL commands when this fence is triggered.
     * VIRTGPU_WAIT can then wait for the submitted work on the exported BO. */
    XSyncResetFence(s->display, s->render_fence);
    XSyncTriggerFence(s->display, s->render_fence);
    XSync(s->display, False);
    return !x_error;
}

static bool send_bytes(int socket, const void *data, size_t size)
{
    const unsigned char *next = data;
    while (size) {
        ssize_t sent = send(socket, next, size, MSG_NOSIGNAL);
        if (sent < 0 && errno == EINTR) continue;
        if (sent <= 0) return false;
        next += sent;
        size -= sent;
    }
    return true;
}

static bool frame(Stream *s, bool first, bool *sent)
{
    const Layer *base = &s->layers[0];
    unsigned width = base->width, height = base->height;
    if (width > MAX_WIDTH || height > MAX_HEIGHT) return false;
    if (!s->resource || width != s->source_width || height != s->source_height) {
        if (!allocate_source(s, width, height)) return false;
        s->source_width = width;
        s->source_height = height;
    }
    x_error = 0;
    if (!composite_layers(s)) return true; /* A window changed during this frame. */
    struct drm_virtgpu_3d_wait wait = { .handle = s->handle };
    if (!gpu_ioctl(s->drm, DRM_IOCTL_VIRTGPU_WAIT, &wait)) return false;
    if (first) {
        unsigned char success = 0;
        uint32_t stream = htonl(strtoul(s->launch_id, NULL, 16));
        if (!send_bytes(s->client, &success, 1) || !send_bytes(s->client, &stream, sizeof(stream))) {
            return false;
        }
    }
    uint32_t packet[] = { htonl(s->resource), htonl((width << 16) | height) };
    *sent = send_bytes(s->client, packet, sizeof(packet));
    return *sent;
}

/* All helpers use the same Xorg seat. Keep a pressed key or button owned by
 * its stream until Xorg has processed the release. */
static bool lock_input(Stream *s)
{
    if (!s->owns_input) s->owns_input = flock(s->input_lock, LOCK_EX | LOCK_NB) == 0;
    return s->owns_input;
}

static void unlock_idle_input(Stream *s)
{
    if (!s->owns_input || s->pressed_count || s->buttons) return;
    XSync(s->display, False);
    flock(s->input_lock, LOCK_UN);
    s->owns_input = false;
}

static void release_input(Stream *s)
{
    if (!s->owns_input) return;
    for (unsigned key = 0; key < sizeof(s->pressed) / sizeof(s->pressed[0]); key++) {
        if (s->pressed[key]) XTestFakeKeyEvent(s->display, key, False, CurrentTime);
    }
    for (unsigned button = 0; button < 7; button++) {
        if (s->buttons & (1u << button)) XTestFakeButtonEvent(s->display, button + 1, False, CurrentTime);
    }
    memset(s->pressed, 0, sizeof(s->pressed));
    s->pressed_count = 0;
    s->buttons = 0;
    unlock_idle_input(s);
}

static bool app_has_keyboard(Stream *s)
{
    Window focus;
    int revert;
    XGetInputFocus(s->display, &focus, &revert);
    for (unsigned depth = 0; focus > PointerRoot && focus != s->root && depth < MAX_LAYERS; depth++) {
        for (unsigned i = 0; i < s->count; i++) {
            if (focus == s->layers[i].window) return true;
        }
        Window root, parent, *children = NULL;
        unsigned count;
        if (!XQueryTree(s->display, focus, &root, &parent, &children, &count)) break;
        if (children) XFree(children);
        focus = parent;
    }
    return false;
}

static bool app_at_pointer(Stream *s, int x, int y)
{
    Window target = s->root;
    for (unsigned depth = 0; target && depth < MAX_LAYERS; depth++) {
        for (unsigned i = 0; i < s->count; i++) {
            if (target == s->layers[i].window) return true;
        }
        int local_x, local_y;
        Window child;
        if (!XTranslateCoordinates(s->display, s->root, target, x, y,
                                   &local_x, &local_y, &child)) break;
        target = child;
    }
    return false;
}

static void key_event(Stream *s, KeySym sym, bool down)
{
    KeyCode code = XKeysymToKeycode(s->display, sym);
    if (!code) return;
    if (!down && s->pressed[code]) {
        XTestFakeKeyEvent(s->display, code, False, CurrentTime);
        s->pressed[code] = false;
        s->pressed_count--;
    } else if (down && s->focused && lock_input(s)) {
        if (app_has_keyboard(s)) {
            KeyCode shift = XKeysymToKeycode(s->display, XK_Shift_L);
            bool needs_shift = XkbKeycodeToKeysym(s->display, code, 0, 0) != sym &&
                               XkbKeycodeToKeysym(s->display, code, 0, 1) == sym &&
                               !s->pressed[shift] && !s->pressed[XKeysymToKeycode(s->display, XK_Shift_R)];
            if (needs_shift) XTestFakeKeyEvent(s->display, shift, True, CurrentTime);
            XTestFakeKeyEvent(s->display, code, True, CurrentTime);
            if (needs_shift) XTestFakeKeyEvent(s->display, shift, False, CurrentTime);
            s->pressed_count += !s->pressed[code];
            s->pressed[code] = true;
        }
    }
    unlock_idle_input(s);
    XFlush(s->display);
}

static unsigned read16(const unsigned char *p)
{
    return (p[0] << 8) | p[1];
}

static bool input(Stream *s, bool *pending)
{
    unsigned char type, data[23];
    if (recv(s->client, &type, 1, 0) != 1) return false;
    switch (type) {
    case 1:
        if (!*pending) return false;
        *pending = false;
        return true;
    case 2:
        if (recv(s->client, data, 1, MSG_WAITALL) != 1) return false;
        s->focused = data[0] != 0;
        if (s->focused) focus_window(s);
        else release_input(s);
        break;
    case 3:
        s->dirty = true;
        return true;
    case 4: {
        uint32_t sym;
        if (recv(s->client, data, 7, MSG_WAITALL) != 7) return false;
        memcpy(&sym, data + 3, sizeof(sym));
        key_event(s, ntohl(sym), data[0] != 0);
        return true;
    }
    case 5: {
        if (recv(s->client, data, 5, MSG_WAITALL) != 5) return false;
        if (!s->focused || !s->count || !lock_input(s)) return true;
        const Layer *base = s->layers;
        unsigned x = read16(data + 1), y = read16(data + 3);
        if (x >= (unsigned)base->width) x = base->width - 1;
        if (y >= (unsigned)base->height) y = base->height - 1;
        int root_x = base->x + (int)x, root_y = base->y + (int)y;
        if (!s->buttons && !app_at_pointer(s, root_x, root_y)) {
            unlock_idle_input(s);
            return true;
        }
        XTestFakeMotionEvent(s->display, DefaultScreen(s->display), root_x, root_y, CurrentTime);
        unsigned buttons = data[0] & 0x7f;
        for (unsigned button = 0; button < 7; button++) {
            unsigned bit = 1u << button;
            if ((buttons ^ s->buttons) & bit) {
                XTestFakeButtonEvent(s->display, button + 1, (buttons & bit) != 0, CurrentTime);
            }
        }
        s->buttons = buttons;
        unlock_idle_input(s);
        break;
    }
    case 7: {
        unsigned long count;
        unsigned long *active = property(s, s->root, s->active, XA_WINDOW, &count);
        Window window = s->main;
        for (unsigned i = 0; i < s->count && count; i++) {
            if (s->layers[i].window == *active) window = *active;
        }
        if (active) XFree(active);
        if (window) root_message(s, window, s->close_window, CurrentTime, 2, 0, 0);
        break;
    }
    case 251:
        if (recv(s->client, data, sizeof(data), MSG_WAITALL) != sizeof(data) || data[5] != 1) return false;
        s->width = read16(data + 1);
        s->height = read16(data + 3);
        if (s->width >= MIN_WIDTH && s->width <= MAX_WIDTH &&
            s->height >= MIN_HEIGHT && s->height <= MAX_HEIGHT) resize_window(s, s->width, s->height);
        break;
    default:
        return false;
    }
    XFlush(s->display);
    return true;
}

static bool open_display(Stream *s)
{
    s->display = XOpenDisplay(NULL);
    if (!s->display) return false;
    s->root = DefaultRootWindow(s->display);
    XSetErrorHandler(record_x_error);
    int event, error, major, minor;
    if (!XCompositeQueryExtension(s->display, &event, &error) ||
        !XDamageQueryExtension(s->display, &s->damage_event, &error) ||
        !XTestQueryExtension(s->display, &event, &error, &major, &minor)) return false;
    s->xcb = xcb_connect(NULL, NULL);
    if (xcb_connection_has_error(s->xcb)) return false;
    xcb_dri3_query_version_reply_t *version = xcb_dri3_query_version_reply(
        s->xcb, xcb_dri3_query_version(s->xcb, 1, 2), NULL);
    bool supported = version && (version->major_version > 1 || version->minor_version >= 2);
    free(version);
    if (!supported) return false;
    xcb_dri3_open_reply_t *drm = xcb_dri3_open_reply(s->xcb, xcb_dri3_open(s->xcb, s->root, 0), NULL);
    if (drm && drm->nfd == 1) s->drm = *xcb_dri3_open_reply_fds(s->xcb, drm);
    free(drm);
    if (s->drm < 0) return false;
    s->clients = XInternAtom(s->display, "_NET_CLIENT_LIST_STACKING", False);
    s->pid = XInternAtom(s->display, "_NET_WM_PID", False);
    s->active = XInternAtom(s->display, "_NET_ACTIVE_WINDOW", False);
    s->close_window = XInternAtom(s->display, "_NET_CLOSE_WINDOW", False);
    s->state = XInternAtom(s->display, "_NET_WM_STATE", False);
    s->maximized_vert = XInternAtom(s->display, "_NET_WM_STATE_MAXIMIZED_VERT", False);
    s->maximized_horz = XInternAtom(s->display, "_NET_WM_STATE_MAXIMIZED_HORZ", False);
    s->render_fence = XSyncCreateFence(s->display, s->root, False);
    XSelectInput(s->display, s->root, SubstructureNotifyMask);
    return true;
}

static int64_t milliseconds(void)
{
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000;
}

static bool run(Stream *s)
{
    bool ready = false, pending = false, rescan = true;
    int64_t startup_deadline = milliseconds() + 12000, scan_at = 0;
    struct pollfd descriptors[] = {
        { .fd = s->client, .events = POLLIN },
        { .fd = ConnectionNumber(s->display), .events = POLLIN },
    };
    for (;;) {
        int64_t now = milliseconds();
        if (!ready && now > startup_deadline) {
            fprintf(stderr, "UbuntuVM window stream: %s\n",
                    s->main ? "timed out before capturing an X11 frame" :
                              "could not find a window from the launched application");
            return false;
        }
        while (XPending(s->display)) {
            XEvent event;
            XNextEvent(s->display, &event);
            if (event.type == s->damage_event + XDamageNotify) s->dirty = true;
            else rescan = true;
        }
        if (rescan || now >= scan_at) {
            if (!discover_windows(s)) return ready;
            rescan = false;
            scan_at = now + 250;
        }
        if (s->dirty && s->count && !pending) {
            bool sent = false;
            if (!frame(s, !ready, &sent)) return false;
            if (sent) {
                s->dirty = false;
                ready = pending = true;
            }
        }
        int result = poll(descriptors, 2, 50);
        if (result < 0 && errno != EINTR) return false;
        if (result <= 0) continue;
        if (descriptors[0].revents & (POLLERR | POLLHUP) ||
            descriptors[1].revents & (POLLERR | POLLHUP)) return ready;
        if (descriptors[0].revents & POLLIN && !input(s, &pending)) return ready;
    }
}

int main(int argc, char **argv)
{
    if (argc != 6) return 2;
    Stream stream = { .client = atoi(argv[1]), .launch_id = argv[2],
                      .width = atoi(argv[3]), .height = atoi(argv[4]),
                      .drm = -1, .dma_buf = -1, .input_lock = atoi(argv[5]) };
    struct timeval timeout = { .tv_sec = 5 };
    setsockopt(stream.client, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    setsockopt(stream.client, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
    bool ok = open_display(&stream) && run(&stream);
    if (stream.display) {
        release_input(&stream);
        release_source(&stream);
        XCloseDisplay(stream.display);
    }
    if (stream.xcb) xcb_disconnect(stream.xcb);
    if (stream.drm >= 0) close(stream.drm);
    if (!ok) fprintf(stderr, "UbuntuVM window stream: capture failed (X11 error %d, %s)\n",
                     x_error, strerror(errno));
    return ok ? 0 : 1;
}
