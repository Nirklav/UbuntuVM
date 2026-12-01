/* SPDX-License-Identifier: GPL-2.0-or-later */
/* Static-pattern test for the DRI3 pixmap -> VirGL texture -> AHardwareBuffer path. */
#include <inttypes.h>
#include <poll.h>

static GLuint uml_probe_shader(GLenum type, const char *source)
{
    GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &source, NULL);
    glCompileShader(shader);
    GLint compiled;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
    if (!compiled) {
        char log[256] = { 0 };
        glGetShaderInfoLog(shader, sizeof(log), NULL, log);
        warn_report("UML VirGL window probe shader: %s", log);
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

/* Only a one-bit occlusion result leaves the GPU. Sample all four quadrants
 * in the AHB in a shader, using a separate one-pixel render target. */
static bool uml_probe_matches_pattern(GLuint texture, int width, int height, int alternate)
{
    static const char vertex_source[] =
        "#version 300 es\n"
        "void main() {\n"
        "  vec2 xy = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));\n"
        "  gl_Position = vec4(xy * 2.0 - 1.0, 0.0, 1.0);\n"
        "}\n";
    static const char fragment_source[] =
        "#version 300 es\n"
        "precision highp float;\n"
        "uniform sampler2D sourceImage;\n"
        "uniform ivec2 sampleStep;\n"
        "uniform int alternate;\n"
        "out vec4 outputColor;\n"
        "void main() {\n"
        "  vec3 colors[4] = vec3[4](vec3(1,0,0), vec3(0,1,0), vec3(0,0,1), vec3(1,1,0));\n"
        "  for (int i = 0; i < 4; i++) {\n"
        "    ivec2 xy = ivec2(1 + 2 * (i % 2), 1 + 2 * (i / 2)) * sampleStep;\n"
        "    vec3 delta = abs(texelFetch(sourceImage, xy, 0).rgb - colors[(i + alternate) % 4]);\n"
        "    if (any(greaterThan(delta, vec3(0.05)))) discard;\n"
        "  }\n"
        "  outputColor = vec4(1);\n"
        "}\n";

    GLuint vertex = uml_probe_shader(GL_VERTEX_SHADER, vertex_source);
    GLuint fragment = uml_probe_shader(GL_FRAGMENT_SHADER, fragment_source);
    GLuint program = 0, frame = 0, pixel = 0, query = 0;
    GLuint matched = 0;
    if (!vertex || !fragment) goto done;
    program = glCreateProgram();
    glAttachShader(program, vertex);
    glAttachShader(program, fragment);
    glLinkProgram(program);
    GLint linked;
    glGetProgramiv(program, GL_LINK_STATUS, &linked);
    if (!linked) goto done;

    glGenRenderbuffers(1, &pixel);
    glBindRenderbuffer(GL_RENDERBUFFER, pixel);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, 1, 1);
    glGenFramebuffers(1, &frame);
    glBindFramebuffer(GL_FRAMEBUFFER, frame);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, pixel);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) goto done;

    glViewport(0, 0, 1, 1);
    glUseProgram(program);
    glUniform1i(glGetUniformLocation(program, "sourceImage"), 0);
    glUniform2i(glGetUniformLocation(program, "sampleStep"), width / 4, height / 4);
    glUniform1i(glGetUniformLocation(program, "alternate"), alternate);
    glBindTexture(GL_TEXTURE_2D, texture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glGenQueries(1, &query);
    glBeginQuery(GL_ANY_SAMPLES_PASSED, query);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    glEndQuery(GL_ANY_SAMPLES_PASSED);
    glGetQueryObjectuiv(query, GL_QUERY_RESULT, &matched);

done:
    glDeleteQueries(1, &query);
    glDeleteFramebuffers(1, &frame);
    glDeleteRenderbuffers(1, &pixel);
    glDeleteProgram(program);
    glDeleteShader(fragment);
    glDeleteShader(vertex);
    return matched && glGetError() == GL_NO_ERROR;
}

static const char *uml_probe_window_blit(VuGpu *gpu, const struct virgl_renderer_resource_info *info,
                                         int alternate)
{
    UmlVirgl *gl = gpu->uml_gl;
    virgl_renderer_force_ctx_0();
    EGLContext previous = eglGetCurrentContext();
    const EGLint attributes[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    EGLContext context = eglCreateContext(gl->display, gl->config, previous, attributes);
    if (context == EGL_NO_CONTEXT) return "could not create shared GLES context";

    const char *result = "could not bind shared GLES context";
    if (!eglMakeCurrent(gl->display, gl->surface, gl->surface, context)) goto destroy_context;
    UmlFramebuffer window = { .width = info->width, .height = info->height };
    UmlHardwareSlot slot = { 0 };
    GLuint source = 0;
    int fence = -1;
    result = "could not allocate an AHardwareBuffer GLES target";
    if (!uml_virgl_allocate_slot(gl, &slot, &window)) goto done;

    glGenFramebuffers(1, &source);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, source);
    glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                           GL_TEXTURE_2D, info->tex_id, 0);
    result = "window VirGL texture cannot be read as a GLES framebuffer";
    if (glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) goto done;
    glReadBuffer(GL_COLOR_ATTACHMENT0);
    bool flip = info->flags & VIRTIO_GPU_RESOURCE_FLAG_Y_0_TOP;
    glBlitFramebuffer(0, flip ? info->height : 0, info->width, flip ? 0 : info->height,
                      0, 0, info->width, info->height, GL_COLOR_BUFFER_BIT, GL_NEAREST);
    result = "GLES blit failed";
    if (glGetError() != GL_NO_ERROR) goto done;

    result = "could not export an AHardwareBuffer acquire fence";
    EGLSyncKHR sync = eglCreateSyncKHR(gl->display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
    if (sync == EGL_NO_SYNC_KHR) goto done;
    glFlush();
    fence = eglDupNativeFenceFDANDROID(gl->display, sync);
    eglDestroySyncKHR(gl->display, sync);
    if (fence < 0) goto done;
    struct pollfd ready = { .fd = fence, .events = POLLIN };
    result = "copy fence did not signal";
    if (poll(&ready, 1, 2000) != 1 || !(ready.revents & POLLIN)) goto done;

    result = "AHardwareBuffer did not contain the expected window pattern";
    if (uml_probe_matches_pattern(slot.texture, info->width, info->height, alternate)) result = NULL;

done:
    if (fence >= 0) close(fence);
    glDeleteFramebuffers(1, &source);
    glDeleteFramebuffers(1, &slot.fbo);
    glDeleteTextures(1, &slot.texture);
    if (slot.buffer) AHardwareBuffer_release(slot.buffer);
    if (!eglMakeCurrent(gl->display, gl->surface, gl->surface, previous)) {
        result = "could not restore the VirGL context";
    }
destroy_context:
    eglDestroyContext(gl->display, context);
    return result;
}

static gboolean uml_probe_window_request(gpointer opaque)
{
    VuGpu *gpu = opaque;
    const char *request = "window-probe.request";
    FILE *input = fopen(request, "re");
    if (!input) return G_SOURCE_CONTINUE;
    unlink(request);
    uint32_t resource, width, height, stride, offset, alternate;
    uint64_t modifier;
    int fields = fscanf(input, "%10" SCNu32 " %10" SCNu32 " %10" SCNu32
                         " %10" SCNu32 " %10" SCNu32 " %20" SCNu64 " %1" SCNu32,
                        &resource, &width, &height, &stride, &offset, &modifier, &alternate);
    fclose(input);
    if (fields != 7 || !resource || width != 320 || height != 240 ||
        stride < width * 4 || offset != 0 || alternate > 1) {
        warn_report("UML VirGL window probe: invalid request");
        return G_SOURCE_CONTINUE;
    }
    struct virgl_renderer_resource_info info;
    if (!gpu->virgl_inited || !gpu->uml_gl->hardware_available) {
        warn_report("UML VirGL window probe: GLES or hardware buffers are unavailable");
    } else if (resource == gpu->scanout[0].resource_id || !gpu->scanout[0].resource_id) {
        warn_report("UML VirGL window probe: resource %u is not independent of active scanout %u",
                    resource, gpu->scanout[0].resource_id);
    } else if (virgl_renderer_resource_get_info(resource, &info) || !info.tex_id) {
        warn_report("UML VirGL window probe: resource %u has no host GLES texture", resource);
    } else if (info.width != width || info.height != height) {
        warn_report("UML VirGL window probe: actual resource size %ux%u", info.width, info.height);
    } else {
        const char *error = uml_probe_window_blit(gpu, &info, alternate);
        if (error) {
            warn_report("UML VirGL window probe: resource=%u format=%u flags=%#x: %s",
                        resource, info.virgl_format, info.flags, error);
        } else {
            info_report("UML VirGL window probe PASS: resource=%u scanout=%u format=%u flags=%#x "
                        "stride=%u modifier=%" PRIu64 " pattern=%u AHardwareBuffer GPU match",
                        resource, gpu->scanout[0].resource_id, info.virgl_format, info.flags,
                        stride, modifier, alternate);
        }
    }
    return G_SOURCE_CONTINUE;
}
