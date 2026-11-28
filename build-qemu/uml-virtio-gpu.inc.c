/* SPDX-License-Identifier: GPL-2.0-or-later */
/*
 * Connect QEMU's vhost-user-gpu backend to the Android display. This file is
 * included by contrib/vhost-user-gpu/vhost-user-gpu.c in the UbuntuVM build.
 */

#include "uml-framebuffer.inc.c"
#ifdef UBUNTUVM_UML_VIRGL
#include "uml-virgl.inc.c"
#endif

#define TYPE_UML_VIRTIO_GPU "uml-virtio-gpu"
OBJECT_DECLARE_SIMPLE_TYPE(UmlVirtioGpu, UML_VIRTIO_GPU)

struct UmlVirtioGpu {
    DeviceState parent_obj;
    VuGpu gpu;
    UmlFramebuffer framebuffer;
    int32_t listener_fd;
    bool enable_virgl;
    bool connected;
    bool failed;
    QEMUBH *disconnect;
};

static const GraphicHwOps uml_gpu_hw_ops = { };

static void uml_gpu_display_update(VuGpu *gpu, int x, int y, int w, int h)
{
    UmlVirtioGpu *device = container_of(gpu, UmlVirtioGpu, gpu);

    uml_fb_damage(&device->framebuffer, x, y, w, h);
    qemu_console_update(gpu->console, x, y, w, h);
}

static void uml_gpu_display_message(VuGpu *gpu, const VhostUserGpuMsg *message)
{
    UmlVirtioGpu *device = container_of(gpu, UmlVirtioGpu, gpu);

    switch (message->request) {
    case VHOST_USER_GPU_SCANOUT: {
        const VhostUserGpuScanout *scanout = &message->payload.scanout;
        DisplaySurface *current = qemu_console_surface(gpu->console);

        if (!scanout->width || !scanout->height) {
            uml_fb_resize(&device->framebuffer, 0, 0);
            qemu_console_set_surface(gpu->console, NULL);
        } else if (surface_width(current) != scanout->width ||
                   surface_height(current) != scanout->height) {
            qemu_console_set_surface(gpu->console,
                qemu_create_displaysurface(scanout->width, scanout->height));
        }
        if (device->framebuffer.width != scanout->width ||
            device->framebuffer.height != scanout->height) {
            uml_fb_resize(&device->framebuffer, scanout->width, scanout->height);
        }
        break;
    }
    case VHOST_USER_GPU_CURSOR_UPDATE: {
        const VhostUserGpuCursorUpdate *shape = &message->payload.cursor_update;
        QEMUCursor *cursor = cursor_alloc(64, 64);

        cursor->hot_x = MIN(shape->hot_x, 63);
        cursor->hot_y = MIN(shape->hot_y, 63);
        memcpy(cursor->data, shape->data, sizeof(shape->data));
        qemu_console_set_cursor(gpu->console, cursor);
        uml_fb_set_cursor(&device->framebuffer, cursor);
        cursor_unref(cursor);
        break;
    }
    case VHOST_USER_GPU_CURSOR_POS_HIDE: {
        QEMUCursor *cursor = cursor_builtin_hidden();

        qemu_console_set_cursor(gpu->console, cursor);
        uml_fb_set_cursor(&device->framebuffer, NULL);
        cursor_unref(cursor);
        break;
    }
    }
}

static void uml_gpu_disconnect(void *opaque)
{
    UmlVirtioGpu *device = opaque;

    if (device->connected) {
        device->connected = false;
#ifdef UBUNTUVM_UML_VIRGL
        if (device->gpu.virgl_inited) {
            uml_virgl_destroy(&device->gpu);
        }
#endif
        vg_destroy(&device->gpu);
    }
}

static void uml_gpu_panic(VuDev *dev, const char *message)
{
    UmlVirtioGpu *device = container_of(dev, UmlVirtioGpu, gpu.dev.parent);

    if (!device->failed) {
        device->failed = true;
        error_report("UML virtio-gpu: %s", message);
        qemu_bh_schedule(device->disconnect);
    }
}

static void uml_gpu_accept(void *opaque)
{
    UmlVirtioGpu *device = opaque;
    VuGpu *gpu = &device->gpu;
    int fd = qemu_accept(device->listener_fd, NULL, NULL);

    if (fd < 0) {
        return;
    }

    qemu_set_fd_handler(device->listener_fd, NULL, NULL, NULL);
    close(device->listener_fd);
    device->listener_fd = -1;
    vugbm_device_init(&gpu->gdev, -1);
    if (!vug_init(&gpu->dev, VHOST_USER_GPU_MAX_QUEUES, fd, uml_gpu_panic,
                  &vuiface)) {
        error_report("Cannot initialize UML virtio-gpu connection");
        vugbm_device_destroy(&gpu->gdev);
        close(fd);
        return;
    }
    device->connected = true;
}

static void uml_gpu_realize(DeviceState *dev, Error **errp)
{
    UmlVirtioGpu *device = UML_VIRTIO_GPU(dev);
    VuGpu *gpu = &device->gpu;
    int accepting = 0;
    socklen_t len = sizeof(accepting);

    if (device->listener_fd < 0 ||
        getsockopt(device->listener_fd, SOL_SOCKET, SO_ACCEPTCONN,
                   &accepting, &len) < 0 || !accepting) {
        error_setg(errp, "UML virtio-gpu requires a listening socket");
        return;
    }

    QTAILQ_INIT(&gpu->reslist);
    QTAILQ_INIT(&gpu->fenceq);
    gpu->sock_fd = -1;
    gpu->virtio_config.num_scanouts = cpu_to_le32(1);
    gpu->console = qemu_graphic_console_create(dev, 0, &uml_gpu_hw_ops, gpu);
#ifdef UBUNTUVM_UML_VIRGL
    if (device->enable_virgl) {
        if (uml_virgl_init(gpu)) {
            gpu->virtio_config.num_capsets = cpu_to_le32(vg_virgl_get_num_capsets());
        } else {
            warn_report("UML VirGL could not initialize OpenGL ES, using 2D");
        }
    }
#endif
    device->framebuffer.client = -1;
    if (device->framebuffer.listener >= 0) {
        device->framebuffer.console = gpu->console;
        device->framebuffer.publish = qemu_bh_new(uml_fb_publish, &device->framebuffer);
        qemu_set_cloexec(device->framebuffer.listener);
        qemu_set_fd_handler(device->framebuffer.listener, uml_fb_accept, NULL,
                            &device->framebuffer);
    }
    device->disconnect = qemu_bh_new(uml_gpu_disconnect, device);
    qemu_set_cloexec(device->listener_fd);
    qemu_set_fd_handler(device->listener_fd, uml_gpu_accept, NULL, device);
}

static void uml_gpu_unrealize(DeviceState *dev)
{
    UmlVirtioGpu *device = UML_VIRTIO_GPU(dev);

    if (device->listener_fd >= 0) {
        qemu_set_fd_handler(device->listener_fd, NULL, NULL, NULL);
        close(device->listener_fd);
        device->listener_fd = -1;
    }
    qemu_bh_delete(device->disconnect);
    uml_gpu_disconnect(device);
#ifdef UBUNTUVM_UML_VIRGL
    if (device->gpu.virgl_inited) {
        uml_virgl_destroy(&device->gpu);
    }
#endif
    if (device->framebuffer.listener >= 0) {
        UmlFramebuffer *fb = &device->framebuffer;
        qemu_set_fd_handler(fb->listener, NULL, NULL, NULL);
        close(fb->listener);
        uml_fb_disconnect(fb);
        qemu_bh_delete(fb->publish);
        cursor_unref(fb->cursor);
    }
    qemu_graphic_console_close(device->gpu.console);
}

static const Property uml_gpu_properties[] = {
    DEFINE_PROP_INT32("listener-fd", UmlVirtioGpu, listener_fd, -1),
    DEFINE_PROP_INT32("framebuffer-fd", UmlVirtioGpu, framebuffer.listener, -1),
    DEFINE_PROP_BOOL("virgl", UmlVirtioGpu, enable_virgl, false),
};

static void uml_gpu_class_init(ObjectClass *klass, const void *data)
{
    DeviceClass *dc = DEVICE_CLASS(klass);

    dc->desc = "UbuntuVM UML virtio-gpu backend";
    dc->realize = uml_gpu_realize;
    dc->unrealize = uml_gpu_unrealize;
    set_bit(DEVICE_CATEGORY_DISPLAY, dc->categories);
    device_class_set_props(dc, uml_gpu_properties);
}

static const TypeInfo uml_gpu_type = {
    .name = TYPE_UML_VIRTIO_GPU,
    .parent = TYPE_DEVICE,
    .instance_size = sizeof(UmlVirtioGpu),
    .class_init = uml_gpu_class_init,
};

static void uml_gpu_register(void)
{
    type_register_static(&uml_gpu_type);
}
type_init(uml_gpu_register)
