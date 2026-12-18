/* SPDX-License-Identifier: GPL-2.0-or-later */

#include <epoxy/egl.h>
#include <epoxy/gl.h>
#include <virglrenderer.h>

#ifdef __ANDROID__
#include <android/hardware_buffer.h>
#include <poll.h>
#include <sys/system_properties.h>

#if VIRGL_ANDROID_SCANOUT != 2
#error Rebuild virglrenderer with the matching virgl-scanout.patch
#endif

typedef struct UmlScanoutImage {
    struct UmlVirgl *gl;
    AHardwareBuffer *buffer;
    GLuint texture, sibling;
    uint32_t handle, width, height;
    bool published;
    bool retry_import;
    gint64 retry_after;
} UmlScanoutImage;

typedef struct UmlSpareImage {
    AHardwareBuffer *buffer;
    EGLImageKHR native;
    uint32_t width, height;
} UmlSpareImage;

typedef struct UmlHardwareSlot {
    UmlFramebuffer *fb;
    AHardwareBuffer *buffer;
    bool direct;
    GLuint texture;
    GLuint fbo;
    pixman_box32_t dirty;
    guint release_watch;
    int release_fd;
    bool sent_handle;
    bool busy;
    bool recyclable;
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
    GThread *render_thread;
    guint fence_watch;
    guint poll;
    GLuint read_fbo;
    uint32_t *pixels;
    size_t pixel_count;
    bool logged_read_error;
    bool hardware_available;
#ifdef __ANDROID__
    EGLClientBuffer (*get_native_client_buffer)(const AHardwareBuffer *);
    UmlHardwarePool desktop;
    bool spare_enabled;
    UmlSpareImage spare;
    gint64 spare_retry_after;
    /* Xorg creates the next mode's swapchain before releasing the old one.
     * The display protocol still limits outstanding frames to one swapchain. */
    UmlScanoutImage *images[2 * UML_DISPLAY_BUFFER_COUNT];
    unsigned detached;
    bool storage_changed;
    bool copy_image;
    bool wait_release;
    bool logged_direct;
    UmlHardwarePool windows[UML_DISPLAY_WINDOW_COUNT];
#endif
} UmlVirgl;

#ifdef __ANDROID__
static UmlScanoutImage *uml_virgl_image(UmlVirgl *gl, GLuint texture, AHardwareBuffer *buffer)
{
    for (unsigned i = 0; i < ARRAY_SIZE(gl->images); i++) {
        UmlScanoutImage *image = gl->images[i];
        if (image && ((texture && image->texture == texture) ||
                      (buffer && image->buffer == buffer))) return image;
    }
    return NULL;
}

static void uml_virgl_retire_image(UmlScanoutImage *image)
{
    UmlVirgl *gl = image->gl;
    for (unsigned i = 0; i < ARRAY_SIZE(gl->images); i++) {
        if (gl->images[i] == image) gl->images[i] = NULL;
    }
    glDeleteTextures(1, &image->sibling);
    image->sibling = 0;
    AHardwareBuffer_release(image->buffer);
    image->buffer = NULL;
    image->published = false;
}

static void uml_virgl_destroy_image(void *opaque)
{
    UmlScanoutImage *image = opaque;
    if (image->buffer) uml_virgl_retire_image(image);
    else image->gl->detached--;
    g_free(image);
}

static EGLImageKHR uml_virgl_allocate_image(UmlVirgl *gl, AHardwareBuffer **buffer,
                                             uint32_t width, uint32_t height);

static void uml_virgl_check_release(UmlScanoutImage *image, bool allow_wait);

/* The destination is bound on entry. Private storage and retry imports
 * also use this path, so never change the guest texture's sampler state. */
static bool uml_virgl_copy_pixels(UmlScanoutImage *image, bool private_storage)
{
    GLint read;
    GLuint fbo = 0;
    glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &read);
    glGenFramebuffers(1, &fbo);
    if (!fbo) return false;
    glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                           image->buffer ? image->sibling : image->texture, 0);
    bool ok = glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE &&
              glGetError() == GL_NO_ERROR;
    if (ok) {
        if (private_storage)
            glCopyTexImage2D(GL_TEXTURE_2D, 0, GL_RGB8, 0, 0, image->width, image->height, 0);
        else
            glCopyTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 0, 0, image->width, image->height);
        ok = glGetError() == GL_NO_ERROR;
    }
    glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
    glDeleteFramebuffers(1, &fbo);
    return ok;
}

static void uml_virgl_bind_sibling(EGLImageKHR native, GLuint sibling)
{
    glBindTexture(GL_TEXTURE_2D, sibling);
    glEGLImageTargetTexture2DOES(GL_TEXTURE_2D, native);
    /* CopyImageSubData requires complete textures. Siblings have one level. */
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
}

static void uml_virgl_drop_spare(UmlVirgl *gl)
{
    if (gl->spare.buffer) {
        eglDestroyImageKHR(gl->display, gl->spare.native);
        AHardwareBuffer_release(gl->spare.buffer);
        gl->spare = (UmlSpareImage) { 0 };
    }
    gl->spare_retry_after = 0;
}

/* Take a released orphan out of circulation even if the desktop slot
 * still caches its handle. The spare owns an independent reference. */
static UmlSpareImage uml_virgl_reserve(UmlVirgl *gl, uint32_t width, uint32_t height)
{
    for (unsigned i = 0; i < ARRAY_SIZE(gl->desktop.slots); i++) {
        UmlHardwareSlot *slot = &gl->desktop.slots[i];
        if (!slot->recyclable || slot->fb->width != width ||
            slot->fb->height != height) continue;
        EGLClientBuffer client = gl->get_native_client_buffer(slot->buffer);
        if (!client) continue;
        EGLImageKHR native = eglCreateImageKHR(gl->display, EGL_NO_CONTEXT,
                                              EGL_NATIVE_BUFFER_ANDROID, client, NULL);
        if (native == EGL_NO_IMAGE_KHR) continue;
        AHardwareBuffer_acquire(slot->buffer);
        slot->recyclable = false;
        return (UmlSpareImage) { slot->buffer, native, width, height };
    }
    AHardwareBuffer *buffer = NULL;
    EGLImageKHR native = uml_virgl_allocate_image(gl, &buffer, width, height);
    if (native == EGL_NO_IMAGE_KHR) {
        if (buffer) AHardwareBuffer_release(buffer);
        return (UmlSpareImage) { 0 };
    }
    return (UmlSpareImage) { buffer, native, width, height };
}

static bool uml_virgl_has_spare(UmlScanoutImage *image)
{
    UmlSpareImage *spare = &image->gl->spare;
    return spare->buffer && spare->width == image->width && spare->height == image->height;
}

static void uml_virgl_refill_spare(UmlScanoutImage *image)
{
    UmlVirgl *gl = image->gl;
    if (!gl->spare_enabled) return;
    if (uml_virgl_has_spare(image) || g_get_monotonic_time() < gl->spare_retry_after) return;
    uml_virgl_drop_spare(gl);
    gl->spare = uml_virgl_reserve(gl, image->width, image->height);
    if (!gl->spare.buffer) gl->spare_retry_after = g_get_monotonic_time() + G_USEC_PER_SEC;
}

/* SurfaceFlinger may hold the front buffer until we submit its replacement.
 * Keep the VirGL texture name. Only a guaranteed full overwrite can skip
 * preserving the old sibling's pixels.
 * Only reuse orphaned desktop buffers after their release fence signalled. */
static bool uml_virgl_rotate_image(UmlScanoutImage *image, bool overwrite)
{
    UmlVirgl *gl = image->gl;
    UmlSpareImage replacement;
    if (uml_virgl_has_spare(image)) {
        replacement = gl->spare;
        gl->spare = (UmlSpareImage) { 0 };
    } else {
        replacement = uml_virgl_reserve(gl, image->width, image->height);
    }
    AHardwareBuffer *buffer = replacement.buffer;
    EGLImageKHR native = replacement.native;
    GLuint sibling = 0;
    if (native == EGL_NO_IMAGE_KHR) goto fail;
    glGenTextures(1, &sibling);
    if (!sibling || glGetError() != GL_NO_ERROR) goto fail;
    uml_virgl_bind_sibling(native, sibling);
    if (glGetError() != GL_NO_ERROR) goto fail;
    bool copied = false;
    if (!overwrite && gl->copy_image && image->buffer) {
        glCopyImageSubData(image->sibling, GL_TEXTURE_2D, 0, 0, 0, 0,
                           sibling, GL_TEXTURE_2D, 0, 0, 0, 0, image->width, image->height, 1);
        copied = glGetError() == GL_NO_ERROR;
        if (!copied) gl->copy_image = false;
    }
    if (!overwrite && !copied && !uml_virgl_copy_pixels(image, false)) goto fail;

    /* Keep the original storage until the replacement is ready. */
    glBindTexture(GL_TEXTURE_2D, image->texture);
    glEGLImageTargetTexture2DOES(GL_TEXTURE_2D, native);
    if (glGetError() != GL_NO_ERROR) goto fail;
    eglDestroyImageKHR(gl->display, native);
    glDeleteTextures(1, &image->sibling);
    if (image->buffer) AHardwareBuffer_release(image->buffer);
    image->buffer = buffer;
    image->sibling = sibling;
    image->published = false;
    gl->storage_changed = true;
    return true;

fail:
    if (native != EGL_NO_IMAGE_KHR) eglDestroyImageKHR(gl->display, native);
    glDeleteTextures(1, &sibling);
    if (buffer) AHardwareBuffer_release(buffer);
    return false;
}

static bool uml_virgl_before_write(void *opaque, bool retire, bool overwrite)
{
    UmlScanoutImage *image = opaque;
    UmlVirgl *gl = image->gl;
    unsigned index = 0;
    bool retry = !image->buffer;
    if (retry) {
        /* Shader image bindings and implicit MSAA can bypass future write
         * guards. Retirement is permanent even if we were already detached. */
        if (retire) image->retry_import = false;
        if (!image->retry_import) return true;
        gint64 now = g_get_monotonic_time();
        if (now < image->retry_after) return true;
        image->retry_after = now + G_USEC_PER_SEC;
        while (index < ARRAY_SIZE(gl->images) && gl->images[index]) index++;
        if (index == ARRAY_SIZE(gl->images)) return true;
    } else if (!retire) {
        /* Poll first. Queue a GPU wait only if rotation would need new
         * storage and the old pixels must be preserved. */
        if (image->published) {
            uml_virgl_check_release(image, !overwrite && !uml_virgl_has_spare(image));
        }
        if (!image->published) return true;
    }
    GLint texture;
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &texture);
    bool ok = glGetError() == GL_NO_ERROR;
    bool imported = ok && !retire && uml_virgl_rotate_image(image, overwrite);
    if (ok && !imported && !retry) {
        glBindTexture(GL_TEXTURE_2D, image->texture);
        ok = uml_virgl_copy_pixels(image, true);
    }
    glBindTexture(GL_TEXTURE_2D, texture);
    if (retry) {
        /* Failed retries leave the private texture writable. The resource
         * still owns its original VirGL name and destruction callback. */
        if (imported) {
            gl->images[index] = image;
            gl->detached--;
            image->retry_import = false;
        }
        return true;
    }
    if (ok && !imported) {
        gl->detached++;
        uml_virgl_retire_image(image);
        image->retry_import = !retire;
        image->retry_after = 0;
    }
    return ok;
}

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
    if (pool == &gl->desktop) uml_virgl_drop_spare(gl);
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

static void uml_virgl_slot_available(UmlHardwareSlot *slot, bool released)
{
    if (slot->direct && released) {
        UmlScanoutImage *image = uml_virgl_image(slot->fb->gpu->uml_gl, 0, slot->buffer);
        if (image) image->published = false;
        else slot->recyclable = true;
    }
    slot->busy = false;
    uml_fb_schedule(slot->fb);
}

static void uml_virgl_finish_release(UmlHardwareSlot *slot, bool released)
{
    close(slot->release_fd);
    slot->release_watch = 0;
    uml_virgl_slot_available(slot, released);
}

static gboolean uml_virgl_buffer_released(gint fd, GIOCondition condition, gpointer opaque)
{
    uml_virgl_finish_release(opaque, condition == G_IO_IN);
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
                uml_virgl_slot_available(slot, true);
            }
            return;
        }
    }
    if (fence >= 0) close(fence);
}

/* Queue the dependency in the context about to write. The normal context
 * switch fences order later writers and the next scanout acquire fence.
 * EGL owns the duplicate. Keep the original watch intact on failure. */
static bool uml_virgl_wait_release(UmlVirgl *gl, int fd)
{
    if (!gl->wait_release) return false;
    int copy = dup(fd);
    if (copy < 0) return false;
    EGLint attrs[] = { EGL_SYNC_NATIVE_FENCE_FD_ANDROID, copy, EGL_NONE };
    EGLSyncKHR sync = eglCreateSyncKHR(gl->display, EGL_SYNC_NATIVE_FENCE_ANDROID, attrs);
    if (sync == EGL_NO_SYNC_KHR) return false;
    bool queued = eglWaitSyncKHR(gl->display, sync, 0) == EGL_TRUE;
    eglDestroySyncKHR(gl->display, sync);
    return queued;
}

/* A batch of guest commands can run before GLib dispatches the release
 * socket or fence. Consume only complete release packets at the head of
 * the desktop queue. ACKs and fallback requests must stay on the main loop. */
static void uml_virgl_check_release(UmlScanoutImage *image, bool allow_wait)
{
    UmlHardwarePool *pool = &image->gl->desktop;
    for (unsigned i = 0; i < ARRAY_SIZE(pool->slots); i++) {
        UmlHardwareSlot *slot = &pool->slots[i];
        if (!slot->busy || slot->buffer != image->buffer) continue;
        UmlFramebuffer *fb = slot->fb;
        for (unsigned n = 0; !slot->release_watch && n < ARRAY_SIZE(pool->slots); n++) {
            uint32_t msg[3];
            int fence;
            if (recv(fb->client, msg, sizeof(msg), MSG_PEEK | MSG_TRUNC | MSG_DONTWAIT) !=
                    sizeof(msg) || be32_to_cpu(msg[0]) != UML_DISPLAY_RELEASE) break;
            if (uml_display_receive(fb->client, msg, sizeof(msg), &fence) != sizeof(msg)) break;
            uml_virgl_release_buffer(fb, be32_to_cpu(msg[1]), be32_to_cpu(msg[2]), fence);
            if (!image->published) return;
        }
        if (slot->release_watch) {
            struct pollfd ready = { .fd = slot->release_fd, .events = POLLIN };
            int status = poll(&ready, 1, 0);
            if ((status == 1 && ready.revents == POLLIN) ||
                (status == 0 && allow_wait && uml_virgl_wait_release(image->gl, ready.fd))) {
                g_source_remove(slot->release_watch);
                uml_virgl_finish_release(slot, true);
            }
        }
        return;
    }
}

static EGLImageKHR uml_virgl_allocate_image(UmlVirgl *gl, AHardwareBuffer **buffer,
                                             uint32_t width, uint32_t height)
{
    const AHardwareBuffer_Desc desc = {
        .width = width, .height = height, .layers = 1,
        .format = AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM,
        .usage = AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER |
                 AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                 AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY,
    };
    if (AHardwareBuffer_allocate(&desc, buffer)) return EGL_NO_IMAGE_KHR;

    EGLClientBuffer native = gl->get_native_client_buffer(*buffer);
    if (!native) return EGL_NO_IMAGE_KHR;
    return eglCreateImageKHR(gl->display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, native, NULL);
}

static bool uml_virgl_import_scanout(UmlVirgl *gl, struct virgl_renderer_resource_create_args *args)
{
    /* Gallium PIPE_TEXTURE_2D, VIRGL_BIND_SCANOUT and VIRGL_BIND_RENDER_TARGET.
     * VirGL handles BGRX channel conversion on GLES. Both X formats use
     * RGB8 when backed by an EGLImage. Never discard a real alpha channel. */
    const uint32_t scanout = 1u << 18, render = 1u << 1;
    if (!gl->hardware_available || args->target != 2 ||
        (args->format != VIRTIO_GPU_FORMAT_B8G8R8X8_UNORM &&
         args->format != VIRTIO_GPU_FORMAT_R8G8B8X8_UNORM) ||
        (args->bind & (scanout | render)) != (scanout | render) ||
        !args->width || !args->height || args->width > UML_GPU_MAX_DIMENSION ||
        args->height > UML_GPU_MAX_DIMENSION ||
        (uint64_t)args->width * args->height > UML_FB_MAX_PIXELS ||
        args->depth != 1 || args->array_size != 1 || args->last_level ||
        args->nr_samples > 1 || args->flags & ~VIRTIO_GPU_RESOURCE_FLAG_Y_0_TOP) return false;

    unsigned i = 0;
    while (i < ARRAY_SIZE(gl->images) && gl->images[i]) i++;
    if (i == ARRAY_SIZE(gl->images)) return false;

    AHardwareBuffer *buffer = NULL;
    EGLImageKHR native = uml_virgl_allocate_image(gl, &buffer, args->width, args->height);
    if (native == EGL_NO_IMAGE_KHR) {
        if (buffer) AHardwareBuffer_release(buffer);
        return false;
    }
    virgl_renderer_force_ctx_0();
    glGetError();
    GLint texture, read;
    GLuint sibling = 0, fbo = 0;
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &texture);
    glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &read);
    glGenTextures(1, &sibling);
    uml_virgl_bind_sibling(native, sibling);
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, sibling, 0);
    bool valid = sibling && fbo &&
        glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
    glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
    glDeleteFramebuffers(1, &fbo);
    bool imported = glGetError() == GL_NO_ERROR && valid &&
        !virgl_renderer_resource_import_eglimage(args, native);
    glBindTexture(GL_TEXTURE_2D, texture);
    eglDestroyImageKHR(gl->display, native);
    struct virgl_renderer_resource_info info;
    if (glGetError() != GL_NO_ERROR || !imported ||
        virgl_renderer_resource_get_info(args->handle, &info) || !info.tex_id) {
        if (imported) virgl_renderer_resource_unref(args->handle);
        glDeleteTextures(1, &sibling);
        AHardwareBuffer_release(buffer);
        return false;
    }
    UmlScanoutImage *image = g_new0(UmlScanoutImage, 1);
    *image = (UmlScanoutImage) {
        .gl = gl, .buffer = buffer, .texture = info.tex_id, .sibling = sibling,
        .handle = args->handle, .width = args->width, .height = args->height,
    };
    gl->images[i] = image;
    virgl_renderer_watch_scanout(args->handle, image, uml_virgl_before_write,
                                 uml_virgl_destroy_image);
    return true;
}

static bool uml_virgl_allocate_slot(UmlVirgl *gl, UmlHardwareSlot *slot, UmlFramebuffer *fb)
{
    EGLImageKHR image = uml_virgl_allocate_image(gl, &slot->buffer, fb->width, fb->height);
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

static bool uml_virgl_copy_frame(UmlFramebuffer *fb, UmlHardwareSlot *slot,
                                 const struct virgl_renderer_resource_info *info,
                                 uint32_t x, uint32_t y)
{
    UmlVirgl *gl = fb->gpu->uml_gl;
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
                               GL_TEXTURE_2D, info->tex_id, 0);
        usable = glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
        if (usable) {
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, slot->fbo);
            GLboolean scissor = glIsEnabled(GL_SCISSOR_TEST);
            if (scissor) glDisable(GL_SCISSOR_TEST);
            bool flip = info->flags & VIRTIO_GPU_RESOURCE_FLAG_Y_0_TOP;
            GLint origin_y = flip ? info->height - y : y;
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
    return usable;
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
    UmlScanoutImage *image = fb->window_stream || x || y ||
        info.width != fb->width || info.height != fb->height ? NULL :
        uml_virgl_image(gl, info.tex_id, NULL);
    if (image && (image->handle != resource || image->published)) image = NULL;
    /* Prefer an existing mapping. Replace a cached handle only in a
     * released slot, never one awaiting the compositor's release fence. */
    for (unsigned i = index; i < ARRAY_SIZE(pool->slots); i++) {
        UmlHardwareSlot *cached = &pool->slots[i];
        if (cached->busy) continue;
        if (image ? cached->buffer == image->buffer : cached->buffer && !cached->direct) {
            index = i;
            break;
        }
        if (!cached->buffer) index = i;
    }
    UmlHardwareSlot *slot = &pool->slots[index];
    if (slot->buffer && (image ? slot->buffer != image->buffer : slot->direct)) {
        /* Rescue a released orphan before replacing its cached handle. */
        if (image && slot->recyclable) uml_virgl_refill_spare(image);
        glDeleteFramebuffers(1, &slot->fbo);
        glDeleteTextures(1, &slot->texture);
        AHardwareBuffer_release(slot->buffer);
        *slot = (UmlHardwareSlot) { 0 };
    }
    if (image) {
        if (!slot->buffer) {
            slot->buffer = image->buffer;
            AHardwareBuffer_acquire(slot->buffer);
            slot->fb = fb;
            slot->direct = true;
        }
    } else if (!uml_virgl_copy_frame(fb, slot, &info, x, y)) {
        return UML_BUFFER_UNSUPPORTED;
    }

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
    if (image && (info.flags & VIRTIO_GPU_RESOURCE_FLAG_Y_0_TOP))
        frame[5] |= cpu_to_be32(UML_DISPLAY_FLIP_Y);
    ssize_t sent = uml_display_send(fb->client, frame, 8 * sizeof(*frame), fence);
    close(fence);
    if (sent != (ssize_t)(8 * sizeof(*frame)) ||
        (!slot->sent_handle && AHardwareBuffer_sendHandleToUnixSocket(slot->buffer, fb->client))) {
        return UML_BUFFER_SOCKET_ERROR;
    }
    slot->sent_handle = slot->busy = true;
    if (image) {
        image->published = true;
        /* Prepare one writable backing after handing off the frame. This
         * does not increase the number of frames queued to Android. */
        uml_virgl_refill_spare(image);
        if (!gl->logged_direct) {
            info_report("UML VirGL scanout: direct EGLImage (%ux%u)", fb->width, fb->height);
            gl->logged_direct = true;
        }
    }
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

int uml_virgl_create_resource(VuGpu *gpu, struct virgl_renderer_resource_create_args *args)
{
#ifdef __ANDROID__
    if (uml_virgl_import_scanout(gpu->uml_gl, args)) return 0;
#endif
    return virgl_renderer_resource_create(args, NULL, 0);
}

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

#ifdef __ANDROID__
static bool uml_virgl_has_images(UmlVirgl *gl)
{
    for (unsigned i = 0; i < ARRAY_SIZE(gl->images); i++)
        if (gl->images[i]) return true;
    return false;
}
#endif

static void uml_virgl_destroy_context(void *opaque, virgl_renderer_gl_context context)
{
    UmlVirgl *gl = ((VuGpu *)opaque)->uml_gl;

    if (eglGetCurrentContext() == context) {
#ifdef __ANDROID__
        if (uml_virgl_has_images(gl) || gl->detached) glFinish();
#endif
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

    /* The fence worker only waits on shared sync objects. Never touch the
     * render thread's scanout state or attachments from that context. */
    if (gl->render_thread && g_thread_self() != gl->render_thread) {
        return eglMakeCurrent(gl->display, EGL_NO_SURFACE, EGL_NO_SURFACE,
                              context) ? 0 : -EIO;
    }

#ifdef __ANDROID__
    /* Order the compositor's acquire fence after all shared-context writes,
     * including the renderer's internal blitter. No CPU wait on a page flip. */
    GLsync producer = NULL;
    EGLContext previous = eglGetCurrentContext();
    /* Each renderer context always uses the same surface. Only a switch
     * can expose storage replaced by another rendering context. */
    if (previous == context && context != EGL_NO_CONTEXT) return 0;
    if (previous != EGL_NO_CONTEXT &&
        (uml_virgl_has_images(gl) || gl->detached)) {
        if (context != EGL_NO_CONTEXT)
            producer = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (producer) glFlush();
        else glFinish();
    }
#endif
    bool current = eglMakeCurrent(gl->display, surface, surface, context);
#ifdef __ANDROID__
    if (producer) {
        if (current) glWaitSync(producer, 0, GL_TIMEOUT_IGNORED);
        glDeleteSync(producer);
    }
    if (current && context != EGL_NO_CONTEXT && (gl->detached || gl->storage_changed)) {
        /* Rebind cached attachments after a storage change in another context. */
        GLint draw;
        glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &draw);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
    }
#endif
    return current ? 0 : -EIO;
}

static gboolean uml_virgl_fences_ready(gint fd, GIOCondition condition, gpointer opaque)
{
    VuGpu *gpu = opaque;

    if (condition & (G_IO_ERR | G_IO_HUP | G_IO_NVAL)) {
        gpu->uml_gl->fence_watch = 0;
        uml_virgl_schedule_poll(gpu);
        return G_SOURCE_REMOVE;
    }
    /* The renderer drains its own eventfd and retires fences here, on
     * the same main loop that owns the virtqueue. */
    virgl_renderer_poll();
    return G_SOURCE_CONTINUE;
}

int uml_virgl_renderer_init(VuGpu *gpu, void (*write_fence)(void *, uint32_t))
{
    static struct virgl_renderer_callbacks callbacks = {
        .version = 1,
        .create_gl_context = uml_virgl_create_context,
        .destroy_gl_context = uml_virgl_destroy_context,
        .make_current = uml_virgl_make_current,
    };

    UmlVirgl *gl = gpu->uml_gl;
    int flags = gl->surface == EGL_NO_SURFACE ? VIRGL_RENDERER_THREAD_SYNC : 0;

    gl->render_thread = g_thread_self();
    callbacks.write_fence = write_fence;
    int ret = virgl_renderer_init(gpu, flags, &callbacks);
    if (ret) return ret;

    /* THREAD_SYNC is a hint. A renderer without a worker needs our timer. */
    int fd = virgl_renderer_get_poll_fd();
    if (fd >= 0) {
        gl->fence_watch = g_unix_fd_add(fd, G_IO_IN | G_IO_ERR | G_IO_HUP | G_IO_NVAL,
                                        uml_virgl_fences_ready, gpu);
    }
    info_report("UML VirGL fences: %s", gl->fence_watch ? "eventfd" : "timer");
    return 0;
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
    if (!gpu->uml_gl->fence_watch && !gpu->uml_gl->poll) {
        gpu->uml_gl->poll = g_timeout_add(1, uml_virgl_poll, gpu);
    }
}

static void uml_virgl_destroy(VuGpu *gpu)
{
    UmlVirgl *gl = gpu->uml_gl;
    struct virtio_gpu_ctrl_command *cmd, *next;

    if (gpu->virgl_inited) {
        if (gl->fence_watch) g_source_remove(gl->fence_watch);
        if (gl->poll) g_source_remove(gl->poll);
        virgl_renderer_force_ctx_0();
        glDeleteFramebuffers(1, &gl->read_fbo);
#ifdef __ANDROID__
        uml_virgl_drop_spare(gl);
#endif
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
        gl->copy_image = epoxy_gl_version() >= 32;
        gl->wait_release = epoxy_has_egl_extension(gl->display, "EGL_KHR_wait_sync");
        /* Lower fence latency can cost displayed FPS on triple-buffered GNOME. */
        char spare[PROP_VALUE_MAX] = { 0 };
        __system_property_get("debug.uvm.scanout_spare", spare);
        gl->spare_enabled = strcmp(spare, "1") == 0;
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
    if (previous->resource_id != request->resource_id ||
        previous->x != rect->x || previous->y != rect->y) {
        /* Keep the readback retry budget across same-size page flips. */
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
    const struct virtio_gpu_rect *rect = &request->r;

    if (!scanout->resource_id || scanout->resource_id != request->resource_id) {
        return 0;
    }
    UmlFramebuffer *fb = uml_gpu_framebuffer(gpu);
    if (!fb->surface) return VIRTIO_GPU_RESP_ERR_OUT_OF_MEMORY;
    if (fb->client < 0 && fb->readback_needed) return 0;
    uint32_t x = MAX(rect->x, scanout->x), y = MAX(rect->y, scanout->y);
    uint64_t right = MIN((uint64_t)rect->x + rect->width, scanout->x + scanout->width);
    uint64_t bottom = MIN((uint64_t)rect->y + rect->height, scanout->y + scanout->height);
    if (right <= x || bottom <= y) {
        return 0;
    }
    /* The CPU surface is stale until a software publish reads the texture.
     * Reconnect and hardware fallback already request a full frame. */
    fb->readback_needed = true;
    if (fb->client < 0) {
        fb->has_frame = true;
    } else {
        uml_fb_damage(fb, x - scanout->x, y - scanout->y, right - x, bottom - y);
    }
    return 0;
}

static bool uml_virgl_refresh(UmlFramebuffer *fb)
{
    VuGpu *gpu = fb->gpu;
    UmlVirgl *gl = gpu->uml_gl;
    const struct virtio_gpu_scanout *scanout = &gpu->scanout[0];
    struct virgl_renderer_resource_info info;
    pixman_image_t *surface = fb->surface;
    pixman_box32_t box = fb->dirty;
    uint32_t x = scanout->x + box.x1, y = scanout->y + box.y1;
    uint32_t width = box.x2 - box.x1, height = box.y2 - box.y1;
    if (!scanout->resource_id || !surface ||
        virgl_renderer_resource_get_info(scanout->resource_id, &info) || !info.tex_id) {
        return false;
    }
    size_t count = (size_t)width * height;
    if (count > gl->pixel_count) {
        uint32_t *pixels = g_try_renew(uint32_t, gl->pixels, count);
        if (!pixels) {
            return false;
        }
        gl->pixels = pixels;
        gl->pixel_count = count;
    }
    /* Match the framebuffer blit in QEMU's egl-headless display. */
    bool flip = info.flags & VIRTIO_GPU_RESOURCE_FLAG_Y_0_TOP;
    GLint fbo, pack_buffer, alignment, row_length, skip_rows, skip_pixels;
    GLenum error = GL_NO_ERROR;
    bool bgra = false;

    /* Discard errors from earlier renderer commands before validating readback. */
    virgl_renderer_force_ctx_0();
    glGetError();
    glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &fbo);
    glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &pack_buffer);
    glGetIntegerv(GL_PACK_ALIGNMENT, &alignment);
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
        /* Merged damage can have an odd width. Keep rows tightly packed. */
        glPixelStorei(GL_PACK_ALIGNMENT, 4);
        glPixelStorei(GL_PACK_ROW_LENGTH, 0);
        glPixelStorei(GL_PACK_SKIP_ROWS, 0);
        glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
        GLint read_y = flip ? info.height - y - height : y;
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
        glPixelStorei(GL_PACK_ALIGNMENT, alignment);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pack_buffer);
    }
    glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                           GL_TEXTURE_2D, 0, 0);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
    if (!complete || error != GL_NO_ERROR) {
        if (!gl->logged_read_error) {
            warn_report("UML VirGL scanout read failed for resource %u (format %u, FBO 0x%x, GL 0x%x)",
                        scanout->resource_id, info.virgl_format, status, error);
            gl->logged_read_error = true;
        }
        return false;
    }

    uint8_t *data = (uint8_t *)pixman_image_get_data(surface);
    int stride = pixman_image_get_stride(surface);
    for (uint32_t row = 0; row < height; row++) {
        const uint32_t *source = gl->pixels + (flip ? height - row - 1 : row) * width;
        uint32_t *destination = (uint32_t *)(data + (box.y1 + row) * stride) + box.x1;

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
    return true;
}
