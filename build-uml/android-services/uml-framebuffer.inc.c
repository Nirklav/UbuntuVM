/* SPDX-License-Identifier: GPL-2.0-or-later */

#include "qemu/memfd.h"
#include "uml-display-protocol.h"
#include <stdatomic.h>

#define UML_FB_MAX_PIXELS (3840 * 2160)
#define UML_FB_CURSOR_EDGE 64
#define UML_FB_CURSOR_BYTES (UML_FB_CURSOR_EDGE * UML_FB_CURSOR_EDGE * 4)
#define UML_FB_BYTES (UML_FB_CURSOR_BYTES + UML_FB_MAX_PIXELS * 4)
#define UML_FB_READBACK_RETRIES 5
#define UML_FB_READBACK_RETRY_MS 100

/* The private seqpacket socket sends a UFB1 or UFB2 handshake with the memory fd,
 * followed by big-endian frame headers. Shared memory holds the native ARGB
 * cursor followed by tightly packed RGBA rows. One byte acknowledges a header
 * and lets the producer write to the mapping again. */
typedef struct UmlFramebuffer {
    VuGpu *gpu;
    int client;
    int memory_fd;
    void *memory;
    guint publish;
    guint watch;
    guint hardware_timeout;
    unsigned readback_failures;
    pixman_image_t *surface;
    pixman_image_t *shared_image;
    uint32_t cursor[UML_FB_CURSOR_EDGE * UML_FB_CURSOR_EDGE];
    int hot_x, hot_y;
    bool cursor_dirty;
    bool awaiting_ack;
    bool has_frame;
    bool hardware_available;
    bool hardware;
    bool readback_needed;
    int width, height;
    pixman_box32_t dirty;
    /* A window stream has its own buffer pool and has no CPU framebuffer. */
    uint32_t window_stream, window_resource;
    unsigned window_index;
    bool window_only;
} UmlFramebuffer;

typedef enum {
    UML_BUFFER_SENT,
    UML_BUFFER_BUSY,
    UML_BUFFER_UNSUPPORTED,
    UML_BUFFER_SOCKET_ERROR,
} UmlBufferResult;

static void uml_virgl_drop_buffers(UmlFramebuffer *fb);
static void uml_virgl_release_buffer(UmlFramebuffer *fb, uint32_t generation,
                                     uint32_t slot, int fence);
static UmlBufferResult uml_virgl_send_buffer(UmlFramebuffer *fb, uint32_t frame[8]);
static bool uml_virgl_refresh(VuGpu *gpu);
static void uml_fb_schedule(UmlFramebuffer *fb);
static void uml_fb_disconnect(UmlFramebuffer *fb);

static pixman_box32_t uml_fb_union(pixman_box32_t first, pixman_box32_t second)
{
    if (first.x1 == first.x2) return second;
    return (pixman_box32_t) {
        MIN(first.x1, second.x1), MIN(first.y1, second.y1),
        MAX(first.x2, second.x2), MAX(first.y2, second.y2),
    };
}

static void uml_fb_disable_hardware(UmlFramebuffer *fb)
{
    if (fb->hardware_timeout) {
        g_source_remove(fb->hardware_timeout);
        fb->hardware_timeout = 0;
    }
    fb->hardware = false;
    uml_virgl_drop_buffers(fb);
    fb->dirty = (pixman_box32_t) { 0, 0, fb->width, fb->height };
}

static gboolean uml_fb_hardware_timeout(gpointer opaque)
{
    UmlFramebuffer *fb = opaque;
    fb->hardware_timeout = 0;
    if (fb->window_only) {
        warn_report("UML VirGL window: hardware buffers were not released");
        uml_fb_disconnect(fb);
        return G_SOURCE_REMOVE;
    }
    info_report("UML VirGL scanout: hardware buffers were not released, using shared memory");
    uml_fb_disable_hardware(fb);
    uml_fb_schedule(fb);
    return G_SOURCE_REMOVE;
}

static void uml_fb_cancel_publish(UmlFramebuffer *fb)
{
    if (fb->publish) {
        g_source_remove(fb->publish);
        fb->publish = 0;
    }
    fb->readback_failures = 0;
}

static void uml_fb_disconnect(UmlFramebuffer *fb)
{
    uml_fb_cancel_publish(fb);
    if (fb->client < 0) {
        return;
    }
    if (fb->watch) {
        g_source_remove(fb->watch);
        fb->watch = 0;
    }
    close(fb->client);
    fb->client = -1;
    if (fb->hardware) uml_fb_disable_hardware(fb);
    g_clear_pointer(&fb->shared_image, pixman_image_unref);
    if (fb->memory) {
        qemu_memfd_free(fb->memory, UML_FB_BYTES, fb->memory_fd);
        fb->memory = NULL;
    }
    fb->awaiting_ack = false;
    if (fb->window_only) {
        fb->window_stream = fb->window_resource = 0;
        fb->has_frame = false;
    }
}

static gboolean uml_fb_publish(gpointer opaque)
{
    UmlFramebuffer *fb = opaque;
    if (fb->client < 0 || fb->awaiting_ack || !fb->has_frame) {
        fb->publish = 0;
        return G_SOURCE_REMOVE;
    }
    /* A successful refresh reports damage while this publish is active. */
    bool ready = fb->hardware || !fb->readback_needed || uml_virgl_refresh(fb->gpu);
    fb->publish = 0;
    if (!ready) {
        if (++fb->readback_failures <= UML_FB_READBACK_RETRIES) {
            fb->publish = g_timeout_add(UML_FB_READBACK_RETRY_MS, uml_fb_publish, fb);
        } else {
            warn_report("UML VirGL scanout: shared-memory readback failed, disconnecting display client");
            uml_fb_disconnect(fb);
        }
        return G_SOURCE_REMOVE;
    }
    fb->readback_failures = 0;

    pixman_box32_t box = fb->dirty;
    int w = box.x2 - box.x1;
    int h = box.y2 - box.y1;
    int hot_x = -2;
    int hot_y = 0;

    if (!w && !fb->cursor_dirty) {
        return G_SOURCE_REMOVE;
    }
    if (w && !fb->hardware) {
        if (!fb->shared_image) {
            fb->shared_image = pixman_image_create_bits(PIXMAN_a8b8g8r8,
                fb->width, fb->height, (uint32_t *)((char *)fb->memory + UML_FB_CURSOR_BYTES),
                fb->width * 4);
            if (!fb->shared_image) {
                uml_fb_disconnect(fb);
                return G_SOURCE_REMOVE;
            }
        }
        pixman_image_composite32(PIXMAN_OP_SRC, fb->surface, NULL, fb->shared_image,
                                 box.x1, box.y1, 0, 0, box.x1, box.y1, w, h);
    }
    if (fb->cursor_dirty) {
        hot_x = fb->hot_x;
        hot_y = fb->hot_y;
        if (hot_x >= 0) memcpy(fb->memory, fb->cursor, sizeof(fb->cursor));
    }

    uint32_t frame[] = {
        cpu_to_be32(fb->width), cpu_to_be32(fb->height),
        cpu_to_be32(box.x1), cpu_to_be32(box.y1), cpu_to_be32(w), cpu_to_be32(h),
        cpu_to_be32(hot_x), cpu_to_be32(hot_y),
    };
    atomic_thread_fence(memory_order_release);
    bool sent = false;
    if (w && fb->hardware) {
        switch (uml_virgl_send_buffer(fb, frame)) {
        case UML_BUFFER_SENT:
            if (fb->hardware_timeout) {
                g_source_remove(fb->hardware_timeout);
                fb->hardware_timeout = 0;
            }
            sent = true;
            break;
        case UML_BUFFER_BUSY:
            if (!fb->hardware_timeout) {
                fb->hardware_timeout = g_timeout_add_seconds(2, uml_fb_hardware_timeout, fb);
            }
            if (!fb->cursor_dirty) return G_SOURCE_REMOVE;
            memset(&frame[2], 0, 4 * sizeof(frame[0]));
            w = 0;
            break;
        case UML_BUFFER_UNSUPPORTED:
            if (fb->window_only) {
                uml_fb_disconnect(fb);
                return G_SOURCE_REMOVE;
            }
            info_report("UML VirGL scanout: hardware buffer unavailable, using shared memory");
            uml_fb_disable_hardware(fb);
            uml_fb_schedule(fb);
            return G_SOURCE_REMOVE;
        case UML_BUFFER_SOCKET_ERROR:
            uml_fb_disconnect(fb);
            return G_SOURCE_REMOVE;
        }
    }
    if (!sent && uml_display_send(fb->client, frame, sizeof(frame), -1) != (ssize_t)sizeof(frame)) {
        uml_fb_disconnect(fb);
        return G_SOURCE_REMOVE;
    }
    if (w) fb->dirty = (pixman_box32_t) { 0 };
    fb->cursor_dirty = false;
    fb->awaiting_ack = true;
    return G_SOURCE_REMOVE;
}

static void uml_fb_schedule(UmlFramebuffer *fb)
{
    if (fb->client >= 0 && !fb->awaiting_ack && !fb->publish) {
        fb->publish = g_idle_add_full(G_PRIORITY_DEFAULT, uml_fb_publish, fb, NULL);
    }
}

static gboolean uml_fb_ack(gint fd, GIOCondition condition, gpointer opaque)
{
    UmlFramebuffer *fb = opaque;
    union {
        uint8_t ack;
        uint32_t release[3];
        uint32_t window[5];
    } message;
    int fence;
    ssize_t len = uml_display_receive(fd, &message, sizeof(message), &fence);

    if (len < 0 && errno == EAGAIN) {
        return G_SOURCE_CONTINUE;
    }
    if (len == (ssize_t)sizeof(message.release) &&
        be32_to_cpu(message.release[0]) == UML_DISPLAY_RELEASE) {
        uml_virgl_release_buffer(fb, be32_to_cpu(message.release[1]),
                                 be32_to_cpu(message.release[2]), fence);
        return G_SOURCE_CONTINUE;
    }
    if (len == sizeof(message.window) && fence < 0 && fb->window_only &&
        be32_to_cpu(message.window[0]) == UML_DISPLAY_WINDOW_FRAME) {
        uint32_t stream = be32_to_cpu(message.window[1]);
        uint32_t resource = be32_to_cpu(message.window[2]);
        uint32_t width = be32_to_cpu(message.window[3]);
        uint32_t height = be32_to_cpu(message.window[4]);
        if (fb->awaiting_ack || fb->publish || !stream || !resource ||
            (fb->window_stream && fb->window_stream != stream) ||
            !width || width > 2560 || !height || height > 1600) {
            uml_fb_disconnect(fb);
            return G_SOURCE_REMOVE;
        }
        fb->window_stream = stream;
        if (fb->width != width || fb->height != height || fb->window_resource != resource) {
            uml_virgl_drop_buffers(fb);
            fb->width = width;
            fb->height = height;
            fb->window_resource = resource;
        }
        fb->has_frame = true;
        fb->dirty = (pixman_box32_t) { 0, 0, width, height };
        uml_fb_schedule(fb);
        return G_SOURCE_CONTINUE;
    }
    bool fallback = len == 1 && message.ack == UML_DISPLAY_FALLBACK &&
                    fb->hardware && !fb->window_only;
    if (fence >= 0) close(fence);
    if (len != 1 || fence >= 0 || !fb->awaiting_ack ||
        (message.ack != UML_DISPLAY_ACK && !fallback)) {
        uml_fb_disconnect(fb);
        return G_SOURCE_REMOVE;
    }
    if (fallback) {
        info_report("UML VirGL scanout: Android requested shared memory");
        uml_fb_disable_hardware(fb);
    }
    fb->awaiting_ack = false;
    uml_fb_schedule(fb);
    return G_SOURCE_CONTINUE;
}

static gboolean uml_fb_accept(gint fd, GIOCondition condition, gpointer opaque)
{
    UmlFramebuffer *fb = opaque;
    int client = accept4(fd, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
    if (client < 0) {
        return G_SOURCE_CONTINUE;
    }
    uml_fb_disconnect(fb);
    fb->client = client;

    Error *err = NULL;
    fb->memory = qemu_memfd_alloc("uml-framebuffer", UML_FB_BYTES, 0,
                                &fb->memory_fd, &err);
    if (!fb->memory) {
        error_report_err(err);
        uml_fb_disconnect(fb);
        return G_SOURCE_CONTINUE;
    }

    fb->hardware = fb->hardware_available;
    const char *version = fb->hardware ? "UFB2" : "UFB1";
    if (uml_display_send(client, version, 4, fb->memory_fd) != 4) {
        uml_fb_disconnect(fb);
        return G_SOURCE_CONTINUE;
    }

    fb->watch = g_unix_fd_add(client, G_IO_IN | G_IO_HUP | G_IO_ERR, uml_fb_ack, fb);
    fb->cursor_dirty = true;
    fb->dirty = (pixman_box32_t) { 0, 0, fb->width, fb->height };
    uml_fb_schedule(fb);
    return G_SOURCE_CONTINUE;
}

static void uml_fb_resize(UmlFramebuffer *fb, int width, int height)
{
    uml_fb_cancel_publish(fb);
    if (fb->hardware_timeout) {
        g_source_remove(fb->hardware_timeout);
        fb->hardware_timeout = 0;
    }
    if (fb->hardware) uml_virgl_drop_buffers(fb);
    g_clear_pointer(&fb->shared_image, pixman_image_unref);
    if (fb->surface) pixman_image_unref(fb->surface);
    fb->surface = width && height && (uint64_t)width * height <= UML_FB_MAX_PIXELS ?
        pixman_image_create_bits(PIXMAN_x8r8g8b8, width, height, NULL, 0) : NULL;
    fb->width = width;
    fb->height = height;
    fb->has_frame = false;
    fb->readback_needed = false;
    fb->dirty = (pixman_box32_t) { 0 };
}

static void uml_fb_damage(UmlFramebuffer *fb, int x, int y, int w, int h)
{
    if (!fb->surface) {
        return;
    }
    if (!fb->has_frame) {
        fb->has_frame = true;
        fb->dirty = (pixman_box32_t) { 0, 0, fb->width, fb->height };
    } else {
        fb->dirty = uml_fb_union(fb->dirty, (pixman_box32_t) { x, y, x + w, y + h });
    }
    uml_fb_schedule(fb);
}

static void uml_fb_set_cursor(UmlFramebuffer *fb, const VhostUserGpuCursorUpdate *cursor)
{
    fb->hot_x = -1;
    fb->hot_y = 0;
    if (cursor) {
        fb->hot_x = MIN(cursor->hot_x, UML_FB_CURSOR_EDGE - 1);
        fb->hot_y = MIN(cursor->hot_y, UML_FB_CURSOR_EDGE - 1);
        memcpy(fb->cursor, cursor->data, sizeof(fb->cursor));
    }
    fb->cursor_dirty = true;
    uml_fb_schedule(fb);
}
