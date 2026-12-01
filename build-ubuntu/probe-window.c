/* Show a known X11 pattern and report its virgl resource without mapping pixels. */
#include <drm.h>
#include <errno.h>
#include <inttypes.h>
#include <poll.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <virtgpu_drm.h>
#include <xcb/composite.h>
#include <xcb/dri3.h>
#include <xcb/xcb.h>

enum { WIDTH = 320, HEIGHT = 240, BORDER = 0 };

static void check_request(xcb_connection_t *x, xcb_void_cookie_t cookie, const char *operation)
{
    xcb_generic_error_t *error = xcb_request_check(x, cookie);
    if (error) {
        fprintf(stderr, "%s failed with X11 error %u\n", operation, error->error_code);
        free(error);
        exit(1);
    }
}

static void check(bool ok, const char *message)
{
    if (!ok) {
        fprintf(stderr, "%s\n", message);
        exit(1);
    }
}

static void check_ioctl(int fd, unsigned long request, void *argument, const char *operation)
{
    int result;
    do {
        result = ioctl(fd, request, argument);
    } while (result < 0 && errno == EINTR);
    if (result < 0) {
        perror(operation);
        exit(1);
    }
}

static void paint(xcb_connection_t *x, xcb_drawable_t window, xcb_gcontext_t gc,
                  xcb_visualtype_t visual, bool alternate)
{
    /* Top left red, top right green, bottom left blue, bottom right yellow. */
    const uint32_t color[] = { visual.red_mask, visual.green_mask, visual.blue_mask,
                               visual.red_mask | visual.green_mask };
    for (unsigned i = 0; i < 4; i++) {
        const xcb_rectangle_t rectangle = {
            .x = (i % 2) * (WIDTH / 2), .y = (i / 2) * (HEIGHT / 2),
            .width = WIDTH / 2, .height = HEIGHT / 2,
        };
        uint32_t pixel = color[(i + alternate) % 4];
        check_request(x, xcb_change_gc_checked(x, gc, XCB_GC_FOREGROUND, &pixel), "ChangeGC");
        check_request(x, xcb_poly_fill_rectangle_checked(x, window, gc, 1, &rectangle), "FillRectangle");
    }
}

static bool viewable(xcb_connection_t *x, xcb_window_t window)
{
    xcb_get_window_attributes_reply_t *reply =
        xcb_get_window_attributes_reply(x, xcb_get_window_attributes(x, window), NULL);
    bool mapped = reply && reply->map_state == XCB_MAP_STATE_VIEWABLE;
    free(reply);
    return mapped;
}

static void cover_window(xcb_connection_t *x, xcb_screen_t *screen, xcb_window_t window)
{
    xcb_translate_coordinates_reply_t *position = xcb_translate_coordinates_reply(
        x, xcb_translate_coordinates(x, window, screen->root, 0, 0), NULL);
    check(position && position->same_screen, "Could not locate the probe window");
    xcb_window_t cover = xcb_generate_id(x);
    const uint32_t values[] = { screen->white_pixel, 1 };
    check_request(x, xcb_create_window_checked(x, XCB_COPY_FROM_PARENT, cover, screen->root,
        position->dst_x, position->dst_y, WIDTH, HEIGHT, BORDER, XCB_WINDOW_CLASS_INPUT_OUTPUT,
        screen->root_visual, XCB_CW_BACK_PIXEL | XCB_CW_OVERRIDE_REDIRECT, values), "Create cover");
    free(position);
    check_request(x, xcb_map_window_checked(x, cover), "Map cover");
}

int main(int argc, char **argv)
{
    bool covered = argc == 2 && !strcmp(argv[1], "--covered");
    check(argc == 1 || covered, "Usage: ubuntuvm-probe-window [--covered]");
    int screen_number;
    xcb_connection_t *x = xcb_connect(NULL, &screen_number);
    check(!xcb_connection_has_error(x), "Could not connect to the GNOME X11 session");
    xcb_screen_iterator_t screen_iterator = xcb_setup_roots_iterator(xcb_get_setup(x));
    while (screen_number-- > 0) xcb_screen_next(&screen_iterator);
    xcb_screen_t *screen = screen_iterator.data;
    check(screen && screen->root_depth == 24, "The probe needs a 24-bit X11 screen");
    const xcb_depth_t *depth = NULL;
    for (xcb_depth_iterator_t it = xcb_screen_allowed_depths_iterator(screen); it.rem;
         xcb_depth_next(&it)) {
        if (it.data->depth == 24) depth = it.data;
    }
    check(depth != NULL, "Could not find the 24-bit X11 visual");
    xcb_visualtype_t visual = { 0 };
    for (xcb_visualtype_iterator_t it = xcb_depth_visuals_iterator(depth); it.rem;
         xcb_visualtype_next(&it)) {
        if (it.data->visual_id == screen->root_visual) visual = *it.data;
    }
    check(visual.visual_id != 0, "Could not find the root X11 visual");

    xcb_composite_query_version_reply_t *composite = xcb_composite_query_version_reply(
        x, xcb_composite_query_version(x, 0, 4), NULL);
    check(composite && (composite->major_version || composite->minor_version >= 2),
          "The X server did not negotiate XComposite 0.2 or newer");
    free(composite);
    xcb_dri3_query_version_reply_t *dri3 = xcb_dri3_query_version_reply(
        x, xcb_dri3_query_version(x, 1, 2), NULL);
    check(dri3 && (dri3->major_version > 1 || (dri3->major_version == 1 && dri3->minor_version >= 2)),
          "The X server did not negotiate DRI3 1.2 or newer");
    free(dri3);

    xcb_dri3_open_reply_t *open_reply = xcb_dri3_open_reply(
        x, xcb_dri3_open(x, screen->root, 0), NULL);
    check(open_reply && open_reply->nfd == 1, "DRI3 could not open its render device");
    int drm = *xcb_dri3_open_reply_fds(x, open_reply);
    free(open_reply);

    xcb_window_t window = xcb_generate_id(x);
    const uint32_t values[] = { screen->black_pixel, XCB_EVENT_MASK_EXPOSURE | XCB_EVENT_MASK_STRUCTURE_NOTIFY };
    check_request(x, xcb_create_window_checked(x, XCB_COPY_FROM_PARENT, window, screen->root,
        48, 64, WIDTH, HEIGHT, BORDER, XCB_WINDOW_CLASS_INPUT_OUTPUT, screen->root_visual,
        XCB_CW_BACK_PIXEL | XCB_CW_EVENT_MASK, values), "CreateWindow");
    const char title[] = "UbuntuVM window GPU probe";
    check_request(x, xcb_change_property_checked(x, XCB_PROP_MODE_REPLACE, window,
        XCB_ATOM_WM_NAME, XCB_ATOM_STRING, 8, sizeof(title) - 1, title), "Set window title");
    check_request(x, xcb_map_window_checked(x, window), "MapWindow");
    for (int attempt = 0; attempt < 60 && !viewable(x, window); attempt++) usleep(50000);
    check(viewable(x, window), "The window manager did not map the probe window");

    xcb_pixmap_t pixmap = xcb_generate_id(x);
    check_request(x, xcb_composite_name_window_pixmap_checked(x, window, pixmap), "NameWindowPixmap");
    xcb_dri3_buffers_from_pixmap_reply_t *buffers = xcb_dri3_buffers_from_pixmap_reply(
        x, xcb_dri3_buffers_from_pixmap(x, pixmap), NULL);
    check(buffers && buffers->nfd == 1 && buffers->depth == 24 && buffers->bpp == 32 &&
          buffers->width == WIDTH && buffers->height == HEIGHT,
          "The named pixmap did not export one 32 bpp DRI3 buffer of the expected size");
    int dma_buf = *xcb_dri3_buffers_from_pixmap_reply_fds(x, buffers);
    uint32_t stride = *xcb_dri3_buffers_from_pixmap_strides(buffers);
    uint32_t offset = *xcb_dri3_buffers_from_pixmap_offsets(buffers);
    uint64_t modifier = buffers->modifier;
    free(buffers);

    struct drm_prime_handle prime = { .fd = dma_buf };
    check_ioctl(drm, DRM_IOCTL_PRIME_FD_TO_HANDLE, &prime, "DRM PRIME import");
    struct drm_virtgpu_resource_info info = { .bo_handle = prime.handle };
    check_ioctl(drm, DRM_IOCTL_VIRTGPU_RESOURCE_INFO, &info, "virtio-gpu resource info");
    check(info.res_handle != 0, "The exported buffer has no virtio-gpu resource ID");

    xcb_gcontext_t gc = xcb_generate_id(x);
    check_request(x, xcb_create_gc_checked(x, gc, window, 0, NULL), "CreateGC");
    if (covered) cover_window(x, screen, window);
    bool alternate = false;
    for (;;) {
        paint(x, window, gc, visual, alternate);
        struct drm_virtgpu_3d_wait wait = { .handle = prime.handle };
        check_ioctl(drm, DRM_IOCTL_VIRTGPU_WAIT, &wait, "virtio-gpu resource wait");
        printf("Window 0x%08" PRIx32 "\nUML VirGL window probe guest: %" PRIu32
               " %d %d %" PRIu32 " %" PRIu32 " %" PRIu64 " %d\n",
               window, info.res_handle, WIDTH, HEIGHT, stride, offset, modifier, alternate);
        if (!covered) {
            puts("Keep this window open and send the numeric line to the Android probe.\n"
                 "Enter changes the pattern on the same resource. q then Enter quits.");
        }
        fflush(stdout);

        struct pollfd fds[] = { { .fd = covered ? -1 : STDIN_FILENO, .events = POLLIN },
                                { .fd = xcb_get_file_descriptor(x), .events = POLLIN } };
        for (;;) {
            xcb_generic_event_t *event;
            while ((event = xcb_poll_for_event(x))) {
                uint8_t type = event->response_type & 0x7f;
                free(event);
                if (type == XCB_DESTROY_NOTIFY || type == XCB_UNMAP_NOTIFY) goto done;
                if (type == XCB_EXPOSE) paint(x, window, gc, visual, alternate);
            }
            if (xcb_connection_has_error(x)) goto done;
            int ready = poll(fds, sizeof(fds) / sizeof(*fds), covered ? 30000 : -1);
            if (ready < 0 && errno == EINTR) continue;
            if (ready == 0) break;
            check(ready > 0, "poll failed");
            if (fds[0].revents) break;
        }
        if (!covered) {
            char input[64];
            if (!fgets(input, sizeof(input), stdin) || input[0] == 'q') break;
        }
        alternate = !alternate;
    }

done:
    /* Hold the X pixmap, DMA-BUF and imported handle until the operator is done. */
    close(drm);
    close(dma_buf);
    xcb_disconnect(x);
    return 0;
}
