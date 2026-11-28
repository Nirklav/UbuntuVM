/* SPDX-License-Identifier: GPL-2.0-or-later */

#include "qemu/memfd.h"

#define UML_FB_MAX_PIXELS (3840 * 2160)
#define UML_FB_CURSOR_EDGE 64
#define UML_FB_CURSOR_BYTES (UML_FB_CURSOR_EDGE * UML_FB_CURSOR_EDGE * 4)
#define UML_FB_BYTES (UML_FB_CURSOR_BYTES + UML_FB_MAX_PIXELS * 4)

/* The private seqpacket socket sends a UFB1 handshake with the memory fd,
 * followed by big-endian frame headers. Shared memory holds the native ARGB
 * cursor followed by tightly packed RGBA rows. One byte acknowledges a header
 * and lets the producer write to the mapping again. */
typedef struct UmlFramebuffer {
    int32_t listener;
    int client;
    int memory_fd;
    void *memory;
    QEMUBH *publish;
    QemuConsole *console;
    QEMUCursor *cursor;
    bool cursor_dirty;
    bool awaiting_ack;
    bool has_frame;
    int width, height;
    pixman_box32_t dirty;
} UmlFramebuffer;

static void uml_fb_disconnect(UmlFramebuffer *fb)
{
    if (fb->client < 0) {
        return;
    }
    qemu_set_fd_handler(fb->client, NULL, NULL, NULL);
    close(fb->client);
    fb->client = -1;
    if (fb->memory) {
        qemu_memfd_free(fb->memory, UML_FB_BYTES, fb->memory_fd);
        fb->memory = NULL;
    }
    fb->awaiting_ack = false;
}

static void uml_fb_publish(void *opaque)
{
    UmlFramebuffer *fb = opaque;
    pixman_box32_t box = fb->dirty;
    int w = box.x2 - box.x1;
    int h = box.y2 - box.y1;
    int hot_x = -2;
    int hot_y = 0;

    if (fb->client < 0 || fb->awaiting_ack || !fb->has_frame ||
        (!w && !fb->cursor_dirty)) {
        return;
    }
    if (w) {
        DisplaySurface *surface = qemu_console_surface(fb->console);
        pixman_image_t *image = pixman_image_create_bits(PIXMAN_a8b8g8r8,
            fb->width, fb->height, (uint32_t *)((char *)fb->memory + UML_FB_CURSOR_BYTES),
            fb->width * 4);

        if (!image) {
            uml_fb_disconnect(fb);
            return;
        }
        pixman_image_composite32(PIXMAN_OP_SRC, surface->image, NULL, image,
                                 box.x1, box.y1, 0, 0, box.x1, box.y1, w, h);
        pixman_image_unref(image);
    }
    if (fb->cursor_dirty) {
        hot_x = -1;
        if (fb->cursor) {
            hot_x = fb->cursor->hot_x;
            hot_y = fb->cursor->hot_y;
            memcpy(fb->memory, fb->cursor->data, UML_FB_CURSOR_BYTES);
        }
    }

    uint32_t frame[] = {
        cpu_to_be32(fb->width), cpu_to_be32(fb->height),
        cpu_to_be32(box.x1), cpu_to_be32(box.y1), cpu_to_be32(w), cpu_to_be32(h),
        cpu_to_be32(hot_x), cpu_to_be32(hot_y),
    };
    smp_wmb();
    if (send(fb->client, frame, sizeof(frame), MSG_NOSIGNAL) != (ssize_t)sizeof(frame)) {
        uml_fb_disconnect(fb);
        return;
    }
    fb->dirty = (pixman_box32_t) { 0 };
    fb->cursor_dirty = false;
    fb->awaiting_ack = true;
}

static void uml_fb_ack(void *opaque)
{
    UmlFramebuffer *fb = opaque;
    uint8_t ack;
    ssize_t len = recv(fb->client, &ack, sizeof(ack), MSG_TRUNC);

    if (len < 0 && (errno == EAGAIN || errno == EINTR)) {
        return;
    }
    if (len != 1 || ack != 1 || !fb->awaiting_ack) {
        uml_fb_disconnect(fb);
        return;
    }
    fb->awaiting_ack = false;
    qemu_bh_schedule(fb->publish);
}

static void uml_fb_accept(void *opaque)
{
    UmlFramebuffer *fb = opaque;
    int client = accept4(fb->listener, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
    if (client < 0) {
        return;
    }
    uml_fb_disconnect(fb);
    fb->client = client;

    Error *err = NULL;
    fb->memory = qemu_memfd_alloc("uml-framebuffer", UML_FB_BYTES, 0,
                                &fb->memory_fd, &err);
    if (!fb->memory) {
        error_report_err(err);
        uml_fb_disconnect(fb);
        return;
    }

    char version[] = "UFB1";
    struct iovec data = { version, sizeof(version) - 1 };
    union {
        struct cmsghdr header;
        char space[CMSG_SPACE(sizeof(fb->memory_fd))];
    } control = { 0 };
    struct msghdr msg = {
        .msg_iov = &data, .msg_iovlen = 1,
        .msg_control = control.space, .msg_controllen = sizeof(control.space),
    };
    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(fb->memory_fd));
    memcpy(CMSG_DATA(cmsg), &fb->memory_fd, sizeof(fb->memory_fd));
    if (sendmsg(client, &msg, MSG_NOSIGNAL) != (ssize_t)data.iov_len) {
        uml_fb_disconnect(fb);
        return;
    }

    qemu_set_fd_handler(client, uml_fb_ack, NULL, fb);
    fb->cursor_dirty = true;
    fb->dirty = (pixman_box32_t) { 0, 0, fb->width, fb->height };
    qemu_bh_schedule(fb->publish);
}

static void uml_fb_resize(UmlFramebuffer *fb, int width, int height)
{
    if ((uint64_t)width * height > UML_FB_MAX_PIXELS) {
        uml_fb_disconnect(fb);
        width = height = 0;
    }
    fb->width = width;
    fb->height = height;
    fb->has_frame = false;
    fb->dirty = (pixman_box32_t) { 0 };
}

static void uml_fb_damage(UmlFramebuffer *fb, int x, int y, int w, int h)
{
    if (fb->listener < 0 || !fb->width || !fb->height) {
        return;
    }
    if (!fb->has_frame) {
        fb->has_frame = true;
        fb->dirty = (pixman_box32_t) { 0, 0, fb->width, fb->height };
    } else if (fb->dirty.x1 == fb->dirty.x2) {
        fb->dirty = (pixman_box32_t) { x, y, x + w, y + h };
    } else {
        fb->dirty.x1 = MIN(fb->dirty.x1, x);
        fb->dirty.y1 = MIN(fb->dirty.y1, y);
        fb->dirty.x2 = MAX(fb->dirty.x2, x + w);
        fb->dirty.y2 = MAX(fb->dirty.y2, y + h);
    }
    if (fb->client >= 0) {
        qemu_bh_schedule(fb->publish);
    }
}

static void uml_fb_set_cursor(UmlFramebuffer *fb, QEMUCursor *cursor)
{
    if (fb->listener < 0) {
        return;
    }
    cursor_unref(fb->cursor);
    fb->cursor = cursor ? cursor_ref(cursor) : NULL;
    fb->cursor_dirty = true;
    if (fb->client >= 0) {
        qemu_bh_schedule(fb->publish);
    }
}
