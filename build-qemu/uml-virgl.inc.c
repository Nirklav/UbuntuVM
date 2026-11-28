/* SPDX-License-Identifier: GPL-2.0-or-later */

#include <epoxy/egl.h>
#include <epoxy/gl.h>
#include <virglrenderer.h>

typedef struct UmlVirgl {
    EGLDisplay display;
    EGLConfig config;
    EGLSurface surface;
    EGLContext base;
    QEMUTimer *poll;
    GLuint read_fbo;
    uint32_t *pixels;
    size_t pixel_count;
    bool logged_read_error;
} UmlVirgl;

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

static void uml_virgl_poll(void *opaque)
{
    VuGpu *gpu = opaque;

    virgl_renderer_poll();
    if (!QTAILQ_EMPTY(&gpu->fenceq)) {
        timer_mod(gpu->uml_gl->poll, qemu_clock_get_ms(QEMU_CLOCK_REALTIME) + 1);
    }
}

void uml_virgl_schedule_poll(VuGpu *gpu)
{
    if (!timer_pending(gpu->uml_gl->poll)) {
        timer_mod(gpu->uml_gl->poll, qemu_clock_get_ms(QEMU_CLOCK_REALTIME) + 1);
    }
}

static void uml_virgl_destroy(VuGpu *gpu)
{
    UmlVirgl *gl = gpu->uml_gl;
    struct virtio_gpu_ctrl_command *cmd, *next;

    if (gpu->virgl_inited) {
        timer_free(gl->poll);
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
    }
    uml_virgl_destroy_context(gpu, context);
    if (!usable || !vg_virgl_init(gpu)) {
        uml_virgl_destroy(gpu);
        return false;
    }
    gl->poll = timer_new_ms(QEMU_CLOCK_REALTIME, uml_virgl_poll, gpu);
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
        rect->width > info.width - rect->x || rect->y > info.height ||
        rect->height > info.height - rect->y) {
        return VIRTIO_GPU_RESP_ERR_INVALID_PARAMETER;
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
    return 0;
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
    DisplaySurface *surface = qemu_console_surface(gpu->console);
    for (uint32_t row = 0; row < height; row++) {
        const uint32_t *source = gl->pixels + (flip ? height - row - 1 : row) * width;
        uint32_t *destination = (uint32_t *)(surface_data(surface) +
                                (y + row) * surface_stride(surface)) + x;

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
    uml_gpu_display_update(gpu, x, y, width, height);
    return 0;
}
