/* SPDX-License-Identifier: GPL-2.0-or-later */
/* Standalone Android display entry point for the vhost-user GPU device. */

#include <signal.h>

#include "uml-framebuffer.inc.c"

static UmlFramebuffer *uml_gpu_framebuffer(VuGpu *gpu);

#include "uml-virgl.inc.c"
#if defined(__ANDROID__) && defined(UBUNTUVM_WINDOW_PROBE)
#include "uml-window-probe.inc.c"
#endif

typedef struct {
    VuGpu gpu;
    UmlFramebuffer framebuffer;
    GMainLoop *loop;
    bool connected;
} UmlVirtioGpu;

static UmlFramebuffer *uml_gpu_framebuffer(VuGpu *gpu)
{
    return &container_of(gpu, UmlVirtioGpu, gpu)->framebuffer;
}

static pixman_image_t *uml_gpu_surface(VuGpu *gpu)
{
    return uml_gpu_framebuffer(gpu)->surface;
}

static void uml_gpu_display_update(VuGpu *gpu, int x, int y, int w, int h)
{
    uml_fb_damage(uml_gpu_framebuffer(gpu), x, y, w, h);
}

static void uml_gpu_display_message(VuGpu *gpu, const VhostUserGpuMsg *message)
{
    UmlFramebuffer *framebuffer = uml_gpu_framebuffer(gpu);

    switch (message->request) {
    case VHOST_USER_GPU_SCANOUT: {
        const VhostUserGpuScanout *scanout = &message->payload.scanout;
        if (framebuffer->width != scanout->width || framebuffer->height != scanout->height ||
            (!framebuffer->surface && scanout->width && scanout->height)) {
            uml_fb_resize(framebuffer, scanout->width, scanout->height);
        }
        break;
    }
    case VHOST_USER_GPU_CURSOR_UPDATE:
        uml_fb_set_cursor(framebuffer, &message->payload.cursor_update);
        break;
    case VHOST_USER_GPU_CURSOR_POS_HIDE:
        uml_fb_set_cursor(framebuffer, NULL);
        break;
    }
}

static void uml_gpu_panic(VuDev *dev, const char *message)
{
    UmlVirtioGpu *device = container_of(dev, UmlVirtioGpu, gpu.dev.parent);
    error_report("UML virtio-gpu: %s", message);
    g_main_loop_quit(device->loop);
}

static gboolean uml_gpu_accept(gint listener, GIOCondition condition, gpointer opaque)
{
    UmlVirtioGpu *device = opaque;
    VuGpu *gpu = &device->gpu;
    int fd = accept4(listener, NULL, NULL, SOCK_CLOEXEC);
    if (fd < 0) {
        if (errno == EINTR || errno == EAGAIN) return G_SOURCE_CONTINUE;
        error_report("UML virtio-gpu accept: %s", strerror(errno));
        g_main_loop_quit(device->loop);
        return G_SOURCE_REMOVE;
    }

    vugbm_device_init(&gpu->gdev, -1);
    if (!vug_init(&gpu->dev, VHOST_USER_GPU_MAX_QUEUES, fd, uml_gpu_panic, &vuiface)) {
        error_report("Cannot initialize UML virtio-gpu connection");
        vugbm_device_destroy(&gpu->gdev);
        close(fd);
        g_main_loop_quit(device->loop);
    } else {
        device->connected = true;
    }
    return G_SOURCE_REMOVE;
}

int main(int argc, char **argv)
{
    int control_fd, framebuffer_fd;
    if (argc != 3 || qemu_strtoi(argv[1], NULL, 10, &control_fd) || control_fd < 0 ||
        qemu_strtoi(argv[2], NULL, 10, &framebuffer_fd) || framebuffer_fd < 0) {
        error_report("Usage: uml-graphics CONTROL_FD FRAMEBUFFER_FD");
        return EXIT_FAILURE;
    }
    /* The NDK buffer transport uses sendmsg without MSG_NOSIGNAL. */
    signal(SIGPIPE, SIG_IGN);
    UmlVirtioGpu device = {
        .gpu = { .sock_fd = -1, .drm_rnode_fd = -1 },
        .framebuffer = { .client = -1, .hot_x = -1 },
        .loop = g_main_loop_new(NULL, false),
    };
    VuGpu *gpu = &device.gpu;
    device.framebuffer.gpu = gpu;
    QTAILQ_INIT(&gpu->reslist);
    QTAILQ_INIT(&gpu->fenceq);
    gpu->virtio_config.num_scanouts = cpu_to_le32(1);
    if (uml_virgl_init(gpu)) {
        gpu->virtio_config.num_capsets = cpu_to_le32(vg_virgl_get_num_capsets());
        device.framebuffer.hardware_available = gpu->uml_gl->hardware_available;
    } else {
        warn_report("UML VirGL could not initialize OpenGL ES, using 2D");
    }
    guint framebuffer_watch = g_unix_fd_add(framebuffer_fd, G_IO_IN, uml_fb_accept,
                                            &device.framebuffer);
    g_unix_fd_add(control_fd, G_IO_IN | G_IO_ERR | G_IO_HUP, uml_gpu_accept, &device);
#if defined(__ANDROID__) && defined(UBUNTUVM_WINDOW_PROBE)
    guint window_probe = g_timeout_add(250, uml_probe_window_request, gpu);
#endif
    g_main_loop_run(device.loop);

#if defined(__ANDROID__) && defined(UBUNTUVM_WINDOW_PROBE)
    g_source_remove(window_probe);
#endif
    g_source_remove(framebuffer_watch);
    if (device.framebuffer.publish) g_source_remove(device.framebuffer.publish);
    uml_fb_disconnect(&device.framebuffer);
    if (gpu->virgl_inited) uml_virgl_destroy(gpu);
    if (device.connected) vg_destroy(gpu);
    uml_fb_resize(&device.framebuffer, 0, 0);
    g_main_loop_unref(device.loop);
    return EXIT_FAILURE;
}
