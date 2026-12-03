/* SPDX-License-Identifier: GPL-2.0-or-later */

#include <epoxy/egl.h>
#include <epoxy/gl.h>
#include <virglrenderer.h>

#ifdef __ANDROID__
#include <android/hardware_buffer.h>

typedef struct UmlHardwareSlot {
    UmlFramebuffer *fb;
    AHardwareBuffer *buffer;
    GLuint texture;
    GLuint fbo;
    pixman_box32_t dirty;
    guint release_watch;
    int release_fd;
    bool sent_handle;
    bool busy;
} UmlHardwareSlot;

typedef struct UmlHardwarePool {
    UmlHardwareSlot slots[UML_DISPLAY_BUFFER_COUNT];
    uint32_t generation;
    bool logged_frame;
} UmlHardwarePool;
#endif

typedef struct UmlVirgl {
    EGLDisplay display;
    EGLConfig config;
    EGLSurface surface;
    EGLContext base;
    guint poll;
    GLuint read_fbo;
    uint32_t *pixels;
    size_t pixel_count;
    bool logged_read_error;
    bool hardware_available;
#ifdef __ANDROID__
    EGLClientBuffer (*get_native_client_buffer)(const AHardwareBuffer *);
    UmlHardwarePool desktop;
    UmlHardwarePool windows[UML_DISPLAY_WINDOW_COUNT];
#endif
} UmlVirgl;

#ifdef __ANDROID__
static UmlHardwarePool *uml_virgl_pool(UmlFramebuffer *fb)
{
    UmlVirgl *gl = fb->gpu->uml_gl;
    return fb->window_only ? &gl->windows[fb->window_index] : &gl->desktop;
}

static void uml_virgl_drop_buffers(UmlFramebuffer *fb)
{
    UmlVirgl *gl = fb->gpu->uml_gl;
    if (!gl || !gl->hardware_available) return;
    UmlHardwarePool *pool = uml_virgl_pool(fb);

    virgl_renderer_force_ctx_0();
    for (unsigned i = 0; i < ARRAY_SIZE(pool->slots); i++) {
        UmlHardwareSlot *slot = &pool->slots[i];
        if (slot->release_watch) {
            g_source_remove(slot->release_watch);
            close(slot->release_fd);
        }
        if (slot->buffer) {
            glDeleteFramebuffers(1, &slot->fbo);
            glDeleteTextures(1, &slot->texture);
            AHardwareBuffer_release(slot->buffer);
        }
        *slot = (UmlHardwareSlot) { 0 };
    }
    if (++pool->generation > INT32_MAX) pool->generation = 1;
}

static gboolean uml_virgl_buffer_released(gint fd, GIOCondition condition, gpointer opaque)
{
    UmlHardwareSlot *slot = opaque;
    close(fd);
    slot->release_watch = 0;
    slot->busy = false;
    uml_fb_schedule(slot->fb);
    return G_SOURCE_REMOVE;
}

static void uml_virgl_release_buffer(UmlFramebuffer *fb, uint32_t generation,
                                     uint32_t index, int fence)
{
    UmlHardwarePool *pool = fb->hardware ? uml_virgl_pool(fb) : NULL;
    if (pool && generation == pool->generation && index < ARRAY_SIZE(pool->slots)) {
        UmlHardwareSlot *slot = &pool->slots[index];
        if (slot->busy && !slot->release_watch) {
            if (fence >= 0) {
                slot->release_fd = fence;
                slot->release_watch = g_unix_fd_add(fence, G_IO_IN | G_IO_HUP | G_IO_ERR,
                                                     uml_virgl_buffer_released, slot);
            } else {
                slot->busy = false;
                uml_fb_schedule(fb);
            }
            return;
        }
    }
    if (fence >= 0) close(fence);
}

static bool uml_virgl_allocate_slot(UmlVirgl *gl, UmlHardwareSlot *slot, UmlFramebuffer *fb)
{
    const AHardwareBuffer_Desc desc = {
        .width = fb->width, .height = fb->height, .layers = 1,
        .format = AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM,
        .usage = AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER |
                 AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                 AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY,
    };
    if (AHardwareBuffer_allocate(&desc, &slot->buffer)) return false;

    EGLClientBuffer native = gl->get_native_client_buffer(slot->buffer);
    if (!native) return false;
    EGLImageKHR image = eglCreateImageKHR(gl->display, EGL_NO_CONTEXT,
                                          EGL_NATIVE_BUFFER_ANDROID, native, NULL);
    if (image == EGL_NO_IMAGE_KHR) return false;

    GLint texture;
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &texture);
    glGenTextures(1, &slot->texture);
    glBindTexture(GL_TEXTURE_2D, slot->texture);
    glEGLImageTargetTexture2DOES(GL_TEXTURE_2D, image);
    glBindTexture(GL_TEXTURE_2D, texture);
    eglDestroyImageKHR(gl->display, image);
    glGenFramebuffers(1, &slot->fbo);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, slot->fbo);
    glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                           GL_TEXTURE_2D, slot->texture, 0);
    slot->fb = fb;
    return glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE &&
           glGetError() == GL_NO_ERROR;
}

static UmlBufferResult uml_virgl_send_buffer(UmlFramebuffer *fb, uint32_t frame[8])
{
    VuGpu *gpu = fb->gpu;
    UmlVirgl *gl = gpu->uml_gl;
    UmlHardwarePool *pool = uml_virgl_pool(fb);
    const struct virtio_gpu_scanout *scanout = &gpu->scanout[0];
    uint32_t resource = fb->window_stream ? fb->window_resource : scanout->resource_id;
    uint32_t x = fb->window_stream ? 0 : scanout->x;
    uint32_t y = fb->window_stream ? 0 : scanout->y;
    struct virgl_renderer_resource_info info;
    unsigned index;
    for (index = 0; index < ARRAY_SIZE(pool->slots); index++) {
        if (!pool->slots[index].busy) break;
    }
    if (index == ARRAY_SIZE(pool->slots)) return UML_BUFFER_BUSY;

    if (virgl_renderer_resource_get_info(resource, &info) || !info.tex_id ||
        (fb->window_stream && (resource == scanout->resource_id ||
                               info.width != fb->width || info.height != fb->height))) {
        return UML_BUFFER_UNSUPPORTED;
    }
    virgl_renderer_force_ctx_0();
    UmlHardwareSlot *slot = &pool->slots[index];
    pixman_box32_t damage = slot->buffer ? uml_fb_union(slot->dirty, fb->dirty)
        : (pixman_box32_t) { 0, 0, fb->width, fb->height };
    GLint read, draw;
    glGetError();
    glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &read);
    glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &draw);
    bool usable = slot->buffer || uml_virgl_allocate_slot(gl, slot, fb);
    if (usable) {
        if (!gl->read_fbo) glGenFramebuffers(1, &gl->read_fbo);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, gl->read_fbo);
        glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                               GL_TEXTURE_2D, info.tex_id, 0);
        usable = glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
        if (usable) {
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, slot->fbo);
            GLboolean scissor = glIsEnabled(GL_SCISSOR_TEST);
            if (scissor) glDisable(GL_SCISSOR_TEST);
            bool flip = info.flags & VIRTIO_GPU_RESOURCE_FLAG_Y_0_TOP;
            GLint origin_y = flip ? info.height - y : y;
            GLint top = origin_y + (flip ? -damage.y1 : damage.y1);
            GLint bottom = origin_y + (flip ? -damage.y2 : damage.y2);
            glBlitFramebuffer(x + damage.x1, top, x + damage.x2, bottom,
                              damage.x1, damage.y1, damage.x2, damage.y2,
                              GL_COLOR_BUFFER_BIT, GL_NEAREST);
            if (scissor) glEnable(GL_SCISSOR_TEST);
            usable = glGetError() == GL_NO_ERROR;
        }
        glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                               GL_TEXTURE_2D, 0, 0);
    }
    glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
    if (!usable) return UML_BUFFER_UNSUPPORTED;

    EGLSyncKHR sync = eglCreateSyncKHR(gl->display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
    if (sync == EGL_NO_SYNC_KHR) return UML_BUFFER_UNSUPPORTED;
    glFlush();
    int fence = eglDupNativeFenceFDANDROID(gl->display, sync);
    eglDestroySyncKHR(gl->display, sync);
    if (fence < 0) return UML_BUFFER_UNSUPPORTED;

    frame[2] = cpu_to_be32((uint32_t)UML_DISPLAY_HARDWARE_FRAME);
    frame[3] = cpu_to_be32(pool->generation);
    frame[4] = cpu_to_be32(index);
    frame[5] = cpu_to_be32(slot->sent_handle ? 0 : UML_DISPLAY_NEW_BUFFER);
    ssize_t sent = uml_display_send(fb->client, frame, 8 * sizeof(*frame), fence);
    close(fence);
    if (sent != (ssize_t)(8 * sizeof(*frame)) ||
        (!slot->sent_handle && AHardwareBuffer_sendHandleToUnixSocket(slot->buffer, fb->client))) {
        return UML_BUFFER_SOCKET_ERROR;
    }
    slot->sent_handle = slot->busy = true;
    slot->dirty = (pixman_box32_t) { 0 };
    for (unsigned other = 0; other < ARRAY_SIZE(pool->slots); other++) {
        if (other != index && pool->slots[other].buffer) {
            pool->slots[other].dirty = uml_fb_union(pool->slots[other].dirty, fb->dirty);
        }
    }
    if (!pool->logged_frame) {
        if (fb->window_stream) {
            info_report("UML VirGL window %u: using AHardwareBuffer (%ux%u)",
                        fb->window_stream, fb->width, fb->height);
        } else {
            info_report("UML VirGL scanout: using AHardwareBuffer");
        }
        pool->logged_frame = true;
    }
    return UML_BUFFER_SENT;
}
#else
static void uml_virgl_drop_buffers(UmlFramebuffer *fb) {}

static void uml_virgl_release_buffer(UmlFramebuffer *fb, uint32_t generation,
                                     uint32_t slot, int fence)
{
    if (fence >= 0) close(fence);
}

static UmlBufferResult uml_virgl_send_buffer(UmlFramebuffer *fb, uint32_t frame[8])
{
    return UML_BUFFER_UNSUPPORTED;
}
#endif

static virgl_renderer_gl_context uml_virgl_create_context(
    void *opaque, int scanout, struct virgl_renderer_gl_ctx_param *param)
{
    UmlVirgl *gl = ((VuGpu *)opaque)->uml_gl;
    const EGLint attributes[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    EGLContext context = eglCreateContext(gl->display, gl->config,
                                         param->shared ? gl->base : EGL_NO_CONTEXT,
                                         attributes);

    if (gl->base == EGL_NO_CONTEXT) {
        gl->base = context;
    }
    return context;
}

static void uml_virgl_destroy_context(void *opaque, virgl_renderer_gl_context context)
{
    UmlVirgl *gl = ((VuGpu *)opaque)->uml_gl;

    if (eglGetCurrentContext() == context) {
        eglMakeCurrent(gl->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }
    eglDestroyContext(gl->display, context);
    if (gl->base == context) {
        gl->base = EGL_NO_CONTEXT;
    }
}

static int uml_virgl_make_current(void *opaque, int scanout,
                                  virgl_renderer_gl_context context)
{
    UmlVirgl *gl = ((VuGpu *)opaque)->uml_gl;
    EGLSurface surface = context == EGL_NO_CONTEXT ? EGL_NO_SURFACE : gl->surface;

    return eglMakeCurrent(gl->display, surface, surface, context) ? 0 : -EIO;
}

int uml_virgl_renderer_init(VuGpu *gpu, void (*write_fence)(void *, uint32_t))
{
    static struct virgl_renderer_callbacks callbacks = {
        .version = 1,
        .create_gl_context = uml_virgl_create_context,
        .destroy_gl_context = uml_virgl_destroy_context,
        .make_current = uml_virgl_make_current,
    };

    callbacks.write_fence = write_fence;
    return virgl_renderer_init(gpu, 0, &callbacks);
}

static gboolean uml_virgl_poll(gpointer opaque)
{
    VuGpu *gpu = opaque;

    virgl_renderer_poll();
    if (!QTAILQ_EMPTY(&gpu->fenceq)) {
        return G_SOURCE_CONTINUE;
    }
    gpu->uml_gl->poll = 0;
    return G_SOURCE_REMOVE;
}

void uml_virgl_schedule_poll(VuGpu *gpu)
{
    if (!gpu->uml_gl->poll) {
        gpu->uml_gl->poll = g_timeout_add(1, uml_virgl_poll, gpu);
    }
}

static void uml_virgl_destroy(VuGpu *gpu)
{
    UmlVirgl *gl = gpu->uml_gl;
    struct virtio_gpu_ctrl_command *cmd, *next;

    if (gpu->virgl_inited) {
        if (gl->poll) g_source_remove(gl->poll);
        virgl_renderer_force_ctx_0();
        glDeleteFramebuffers(1, &gl->read_fbo);
        virgl_renderer_cleanup(gpu);
        gpu->virgl_inited = gpu->virgl = false;
        QTAILQ_FOREACH_SAFE(cmd, &gpu->fenceq, next, next) {
            QTAILQ_REMOVE(&gpu->fenceq, cmd, next);
            free(cmd);
        }
        gpu->inflight = 0;
    }
    if (gl->surface != EGL_NO_SURFACE) {
        eglDestroySurface(gl->display, gl->surface);
    }
    if (gl->display != EGL_NO_DISPLAY) {
        eglTerminate(gl->display);
    }
    g_free(gl->pixels);
    g_free(gl);
    gpu->uml_gl = NULL;
}

static bool uml_virgl_init(VuGpu *gpu)
{
    const EGLint config[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8,
        EGL_NONE,
    };
    const EGLint pbuffer[] = { EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE };
    EGLint count;
    UmlVirgl *gl = g_new0(UmlVirgl, 1);

    gpu->uml_gl = gl;
    gl->display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (gl->display == EGL_NO_DISPLAY || !eglInitialize(gl->display, NULL, NULL) ||
        !eglBindAPI(EGL_OPENGL_ES_API) ||
        !eglChooseConfig(gl->display, config, &gl->config, 1, &count) || !count) {
        uml_virgl_destroy(gpu);
        return false;
    }
    if (!epoxy_has_egl_extension(gl->display, "EGL_KHR_surfaceless_context")) {
        gl->surface = eglCreatePbufferSurface(gl->display, gl->config, pbuffer);
        if (gl->surface == EGL_NO_SURFACE) {
            uml_virgl_destroy(gpu);
            return false;
        }
    }
    /* Check context creation before virglrenderer can advertise 3D. */
    EGLContext context = uml_virgl_create_context(gpu, 0,
        &(struct virgl_renderer_gl_ctx_param) { .version = 1 });
    if (context == EGL_NO_CONTEXT) {
        uml_virgl_destroy(gpu);
        return false;
    }
    bool usable = !uml_virgl_make_current(gpu, 0, context) && epoxy_gl_version() >= 30;
    if (usable) {
        info_report("UML VirGL renderer: %s", (const char *)glGetString(GL_RENDERER));
#ifdef __ANDROID__
        gl->get_native_client_buffer = (EGLClientBuffer (*)(const AHardwareBuffer *))
            eglGetProcAddress("eglGetNativeClientBufferANDROID");
        gl->hardware_available = gl->get_native_client_buffer &&
            epoxy_has_egl_extension(gl->display, "EGL_ANDROID_get_native_client_buffer") &&
            epoxy_has_egl_extension(gl->display, "EGL_ANDROID_image_native_buffer") &&
            epoxy_has_egl_extension(gl->display, "EGL_KHR_image_base") &&
            epoxy_has_egl_extension(gl->display, "EGL_ANDROID_native_fence_sync") &&
            epoxy_has_gl_extension("GL_OES_EGL_image");
        gl->desktop.generation = 1;
        for (unsigned i = 0; i < ARRAY_SIZE(gl->windows); i++) {
            gl->windows[i].generation = 1;
        }
#endif
    }
    uml_virgl_destroy_context(gpu, context);
    if (!usable || !vg_virgl_init(gpu)) {
        uml_virgl_destroy(gpu);
        return false;
    }
    gpu->virgl_inited = true;
    return true;
}

void uml_virgl_clear_scanout(VuGpu *gpu, uint32_t resource)
{
    struct virtio_gpu_scanout *scanout = &gpu->scanout[0];
    const VhostUserGpuMsg message = { .request = VHOST_USER_GPU_SCANOUT };

    if (!resource || scanout->resource_id == resource) {
        *scanout = (struct virtio_gpu_scanout) { 0 };
        uml_gpu_display_message(gpu, &message);
    }
}

uint32_t uml_virgl_set_scanout(VuGpu *gpu, const struct virtio_gpu_set_scanout *request)
{
    const struct virtio_gpu_rect *rect = &request->r;
    struct virgl_renderer_resource_info info;

    if (request->scanout_id != 0) {
        return VIRTIO_GPU_RESP_ERR_INVALID_SCANOUT_ID;
    }
    if (!request->resource_id) {
        uml_virgl_clear_scanout(gpu, 0);
        return 0;
    }
    if (virgl_renderer_resource_get_info(request->resource_id, &info) || !info.tex_id) {
        return VIRTIO_GPU_RESP_ERR_INVALID_RESOURCE_ID;
    }
    if (!rect->width || !rect->height || rect->width > UML_GPU_MAX_DIMENSION ||
        rect->height > UML_GPU_MAX_DIMENSION || rect->x > info.width ||
        (uint64_t)rect->width * rect->height > UML_FB_MAX_PIXELS ||
        rect->width > info.width - rect->x || rect->y > info.height ||
        rect->height > info.height - rect->y) {
        return VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER;
    }
    UmlFramebuffer *fb = uml_gpu_framebuffer(gpu);
    const struct virtio_gpu_scanout *previous = &gpu->scanout[0];
    /* Wait for a flush before publishing a deferred frame from the new scanout. */
    if ((fb->hardware || fb->client < 0 || fb->readback_needed) &&
        (previous->resource_id != request->resource_id ||
         previous->x != rect->x || previous->y != rect->y)) {
        fb->has_frame = false;
        fb->readback_needed = false;
        fb->dirty = (pixman_box32_t) { 0 };
    }
    gpu->scanout[0] = (struct virtio_gpu_scanout) {
        .width = rect->width, .height = rect->height, .x = rect->x, .y = rect->y,
        .resource_id = request->resource_id,
    };
    const VhostUserGpuMsg message = {
        .request = VHOST_USER_GPU_SCANOUT,
        .payload.scanout = { .width = rect->width, .height = rect->height },
    };
    uml_gpu_display_message(gpu, &message);
    return uml_gpu_surface(gpu) ? 0 : VIRTIO_GPU_RESP_ERR_OUT_OF_MEMORY;
}

uint32_t uml_virgl_flush(VuGpu *gpu, const struct virtio_gpu_resource_flush *request)
{
    struct virtio_gpu_scanout *scanout = &gpu->scanout[0];
    UmlVirgl *gl = gpu->uml_gl;
    struct virgl_renderer_resource_info info;
    const struct virtio_gpu_rect *rect = &request->r;

    if (!scanout->resource_id || scanout->resource_id != request->resource_id) {
        return 0;
    }
    pixman_image_t *surface = uml_gpu_surface(gpu);
    if (!surface) return VIRTIO_GPU_RESP_ERR_OUT_OF_MEMORY;
    if (virgl_renderer_resource_get_info(request->resource_id, &info) || !info.tex_id) {
        return VIRTIO_GPU_RESP_ERR_INVALID_RESOURCE_ID;
    }
    uint32_t x = MAX(rect->x, scanout->x), y = MAX(rect->y, scanout->y);
    uint64_t right = MIN((uint64_t)rect->x + rect->width, scanout->x + scanout->width);
    uint64_t bottom = MIN((uint64_t)rect->y + rect->height, scanout->y + scanout->height);
    if (right <= x || bottom <= y) {
        return 0;
    }
    uint32_t width = right - x, height = bottom - y;
    UmlFramebuffer *fb = uml_gpu_framebuffer(gpu);
    /* The texture remains available for the next connected client. */
    if (fb->client < 0 || fb->hardware) {
        fb->readback_needed = true;
        uml_gpu_display_update(gpu, x - scanout->x, y - scanout->y, width, height);
        return 0;
    }
    if (fb->readback_needed || !fb->has_frame) {
        x = scanout->x;
        y = scanout->y;
        right = x + scanout->width;
        bottom = y + scanout->height;
        width = scanout->width;
        height = scanout->height;
    }
    size_t count = (size_t)width * height;
    if (count > gl->pixel_count) {
        uint32_t *pixels = g_try_renew(uint32_t, gl->pixels, count);
        if (!pixels) {
            return VIRTIO_GPU_RESP_ERR_OUT_OF_MEMORY;
        }
        gl->pixels = pixels;
        gl->pixel_count = count;
    }
    /* Match the framebuffer blit in QEMU's egl-headless display. */
    bool flip = info.flags & VIRTIO_GPU_RESOURCE_FLAG_Y_0_TOP;
    GLint fbo, pack_buffer, row_length, skip_rows, skip_pixels;
    GLenum error = GL_NO_ERROR;
    bool bgra = false;

    /* Discard errors from earlier renderer commands before validating readback. */
    glGetError();
    glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &fbo);
    glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &pack_buffer);
    glGetIntegerv(GL_PACK_ROW_LENGTH, &row_length);
    glGetIntegerv(GL_PACK_SKIP_ROWS, &skip_rows);
    glGetIntegerv(GL_PACK_SKIP_PIXELS, &skip_pixels);
    if (!gl->read_fbo) {
        glGenFramebuffers(1, &gl->read_fbo);
    }
    glBindFramebuffer(GL_READ_FRAMEBUFFER, gl->read_fbo);
    glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                           GL_TEXTURE_2D, info.tex_id, 0);
    GLenum status = glCheckFramebufferStatus(GL_READ_FRAMEBUFFER);
    bool complete = status == GL_FRAMEBUFFER_COMPLETE;
    if (complete) {
        glReadBuffer(GL_COLOR_ATTACHMENT0);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        glPixelStorei(GL_PACK_ROW_LENGTH, 0);
        glPixelStorei(GL_PACK_SKIP_ROWS, 0);
        glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
        GLint read_y = flip ? info.height - bottom : y;
        glReadPixels(x, read_y, width, height, GL_RGBA, GL_UNSIGNED_BYTE, gl->pixels);
        error = glGetError();
        if (error == GL_INVALID_OPERATION) {
            GLint format, type;
            glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_FORMAT, &format);
            glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_TYPE, &type);
            if (format == GL_BGRA && type == GL_UNSIGNED_BYTE) {
                glReadPixels(x, read_y, width, height, GL_BGRA, GL_UNSIGNED_BYTE, gl->pixels);
                error = glGetError();
                bgra = true;
            }
        }
        glPixelStorei(GL_PACK_SKIP_PIXELS, skip_pixels);
        glPixelStorei(GL_PACK_SKIP_ROWS, skip_rows);
        glPixelStorei(GL_PACK_ROW_LENGTH, row_length);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pack_buffer);
    }
    glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                           GL_TEXTURE_2D, 0, 0);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
    if (!complete || error != GL_NO_ERROR) {
        if (!gl->logged_read_error) {
            warn_report("UML VirGL scanout read failed for resource %u (format %u, FBO 0x%x, GL 0x%x)",
                        request->resource_id, info.virgl_format, status, error);
            gl->logged_read_error = true;
        }
        return VIRTIO_GPU_RESP_ERR_UNSPEC;
    }

    x -= scanout->x;
    y -= scanout->y;
    uint8_t *data = (uint8_t *)pixman_image_get_data(surface);
    int stride = pixman_image_get_stride(surface);
    for (uint32_t row = 0; row < height; row++) {
        const uint32_t *source = gl->pixels + (flip ? height - row - 1 : row) * width;
        uint32_t *destination = (uint32_t *)(data + (y + row) * stride) + x;

        if (bgra) {
            memcpy(destination, source, width * sizeof(*destination));
        } else {
            for (uint32_t col = 0; col < width; col++) {
                uint32_t rgba = source[col];
                destination[col] = 0xff000000u | ((rgba & 0xff) << 16) |
                                   (rgba & 0xff00) | ((rgba >> 16) & 0xff);
            }
        }
    }
    fb->readback_needed = false;
    uml_gpu_display_update(gpu, x, y, width, height);
    return 0;
}

static bool uml_virgl_refresh(VuGpu *gpu)
{
    const struct virtio_gpu_scanout *scanout = &gpu->scanout[0];
    const struct virtio_gpu_resource_flush request = {
        .r = { scanout->x, scanout->y, scanout->width, scanout->height },
        .resource_id = scanout->resource_id,
    };
    virgl_renderer_force_ctx_0();
    return uml_virgl_flush(gpu, &request) == 0;
}
