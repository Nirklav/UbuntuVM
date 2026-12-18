#include "android-services/uml-display-protocol.h"
#include "vsync-shm.h"

#include <android/hardware_buffer.h>
#include <android/native_window_jni.h>
#include <android/surface_control.h>
#include <arpa/inet.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>

enum {
    CURSOR_PIXELS = 64 * 64,
    CURSOR_BYTES = CURSOR_PIXELS * 4,
    FRAMEBUFFER_BYTES = CURSOR_BYTES + 3840 * 2160 * 4,
};

typedef struct HardwareLayer {
    ANativeWindow *window;
    ASurfaceControl *control;
    int socket;
    atomic_uint refs;
    uint32_t generation;
    uint32_t slot;
    float applied_frame_rate;
} HardwareLayer;

typedef struct ReleasedBuffer {
    HardwareLayer *layer;
    uint32_t generation;
    uint32_t slot;
} ReleasedBuffer;

typedef void (*SetBufferWithRelease)(ASurfaceTransaction *, ASurfaceControl *,
                                     AHardwareBuffer *, int, void *, void (*)(void *, int));
typedef void (*SetFrameRateWithChangeStrategy)(ASurfaceTransaction *, ASurfaceControl *,
                                               float, int8_t, int8_t);

typedef struct HardwareDisplay {
    int socket;
    int acquire_fence;
    uint32_t generation;
    uint32_t slot;
    AHardwareBuffer *buffers[UML_DISPLAY_BUFFER_COUNT];
    bool flip_y;
    HardwareLayer *layer;
    SetBufferWithRelease set_buffer_with_release;
    SetFrameRateWithChangeStrategy set_frame_rate_with_strategy;
} HardwareDisplay;

static void release_layer(HardwareLayer *layer)
{
    if (atomic_fetch_sub_explicit(&layer->refs, 1, memory_order_acq_rel) == 1) {
        ASurfaceControl_release(layer->control);
        ANativeWindow_release(layer->window);
        close(layer->socket);
        free(layer);
    }
}

static void buffer_released(void *context, int fence)
{
    ReleasedBuffer *released = context;
    HardwareLayer *layer = released->layer;
    uint32_t message[] = {
        htonl(UML_DISPLAY_RELEASE), htonl(released->generation), htonl(released->slot),
    };
    if (uml_display_send(layer->socket, message, sizeof(message), fence) !=
            (ssize_t)sizeof(message)) {
        shutdown(layer->socket, SHUT_RDWR);
    }
    if (fence >= 0) close(fence);
    release_layer(layer);
    free(released);
}

static void previous_buffer_released(void *context, ASurfaceTransactionStats *stats)
{
    ReleasedBuffer *released = context;
    HardwareLayer *layer = released->layer;
    ASurfaceControl **controls;
    size_t count;
    ASurfaceTransactionStats_getASurfaceControls(stats, &controls, &count);
    bool found = false;
    for (size_t i = 0; i < count; i++) {
        if (controls[i] == layer->control) {
            found = true;
            break;
        }
    }
    ASurfaceTransactionStats_releaseASurfaceControls(controls);
    if (found) {
        buffer_released(released, ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, layer->control));
    } else {
        release_layer(layer);
        free(released);
    }
}

static ReleasedBuffer *track_buffer(HardwareLayer *layer, uint32_t generation, uint32_t slot)
{
    ReleasedBuffer *released = malloc(sizeof(*released));
    if (released) {
        *released = (ReleasedBuffer) { layer, generation, slot };
        atomic_fetch_add_explicit(&layer->refs, 1, memory_order_relaxed);
    }
    return released;
}

static void detach_layer(HardwareDisplay *display)
{
    HardwareLayer *layer = display->layer;
    if (!layer) return;
    display->layer = NULL;
    ASurfaceTransaction *transaction = ASurfaceTransaction_create();
    ASurfaceTransaction_reparent(transaction, layer->control, NULL);
    ASurfaceTransaction_apply(transaction);
    ASurfaceTransaction_delete(transaction);
    release_layer(layer);
}

static HardwareLayer *get_layer(HardwareDisplay *display, ANativeWindow *window)
{
    if (display->layer) {
        if (display->layer->window == window) return display->layer;
        if (!display->set_buffer_with_release) return NULL;
        detach_layer(display);
    }
    HardwareLayer *layer = calloc(1, sizeof(*layer));
    if (!layer) return NULL;
    layer->socket = fcntl(display->socket, F_DUPFD_CLOEXEC, 0);
    if (layer->socket < 0) {
        free(layer);
        return NULL;
    }
    layer->control = ASurfaceControl_createFromWindow(window, "UbuntuVM desktop");
    if (!layer->control) {
        close(layer->socket);
        free(layer);
        return NULL;
    }
    layer->window = window;
    ANativeWindow_acquire(window);
    atomic_init(&layer->refs, 1);
    display->layer = layer;
    return layer;
}

static void clear_hardware_buffers(HardwareDisplay *display)
{
    if (display->acquire_fence >= 0) {
        close(display->acquire_fence);
        display->acquire_fence = -1;
    }
    for (size_t slot = 0; slot < UML_DISPLAY_BUFFER_COUNT; slot++) {
        if (display->buffers[slot]) {
            AHardwareBuffer_release(display->buffers[slot]);
            display->buffers[slot] = NULL;
        }
    }
}

JNIEXPORT jlong JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_openHardware(JNIEnv *env, jclass type, jint fd)
{
    (void)env;
    (void)type;
    HardwareDisplay *display = calloc(1, sizeof(*display));
    if (!display) return 0;
    display->socket = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (display->socket < 0) {
        free(display);
        return 0;
    }
    display->acquire_fence = -1;
    display->set_buffer_with_release = (SetBufferWithRelease)
        dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setBufferWithRelease");
    display->set_frame_rate_with_strategy = (SetFrameRateWithChangeStrategy)
        dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setFrameRateWithChangeStrategy");
    return (jlong)(uintptr_t)display;
}

JNIEXPORT jint JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_receiveHardware(JNIEnv *env, jclass type, jlong address,
                                                       jbyteArray header)
{
    (void)type;
    HardwareDisplay *display = (void *)(uintptr_t)address;
    uint32_t frame[8];
    int fence;
    if (uml_display_receive(display->socket, frame, sizeof(frame), &fence) !=
            (ssize_t)sizeof(frame)) {
        if (fence >= 0) close(fence);
        return 0;
    }
    (*env)->SetByteArrayRegion(env, header, 0, sizeof(frame), (const jbyte *)frame);
    if (ntohl(frame[2]) != (uint32_t)UML_DISPLAY_HARDWARE_FRAME) {
        if (fence < 0) return 1;
        close(fence);
        return 0;
    }

    uint32_t generation = ntohl(frame[3]);
    uint32_t slot = ntohl(frame[4]);
    uint32_t flags = ntohl(frame[5]);
    if (fence < 0 || generation == 0 || slot >= UML_DISPLAY_BUFFER_COUNT ||
        (flags & ~(UML_DISPLAY_NEW_BUFFER | UML_DISPLAY_FLIP_Y)) || display->acquire_fence >= 0) {
        if (fence >= 0) close(fence);
        return 0;
    }
    if (display->generation != generation) {
        clear_hardware_buffers(display);
        display->generation = generation;
    }
    display->acquire_fence = fence;
    display->slot = slot;
    display->flip_y = flags & UML_DISPLAY_FLIP_Y;
    if (flags & UML_DISPLAY_NEW_BUFFER) {
        AHardwareBuffer *buffer = NULL;
        if (AHardwareBuffer_recvHandleFromUnixSocket(display->socket, &buffer) || !buffer) {
            return 2;
        }
        if (display->buffers[slot]) AHardwareBuffer_release(display->buffers[slot]);
        display->buffers[slot] = buffer;
    }
    if (!display->buffers[slot]) return 0;
    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(display->buffers[slot], &desc);
    const uint64_t usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                           AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
    return desc.width == ntohl(frame[0]) && desc.height == ntohl(frame[1]) &&
           desc.layers == 1 && desc.format == AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM &&
           (desc.usage & usage) == usage ? 1 : 2;
}

JNIEXPORT jboolean JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_waitForCopy(JNIEnv *env, jclass type, jlong address)
{
    (void)env;
    (void)type;
    HardwareDisplay *display = (void *)(uintptr_t)address;
    struct pollfd fence = { .fd = display->acquire_fence, .events = POLLIN };
    int ready;
    do {
        ready = poll(&fence, 1, 2000);
    } while (ready < 0 && errno == EINTR);
    return ready == 1 && (fence.revents & POLLIN);
}

JNIEXPORT jboolean JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_discardHardware(JNIEnv *env, jclass type, jlong address)
{
    (void)env;
    (void)type;
    HardwareDisplay *display = (void *)(uintptr_t)address;
    uint32_t message[] = {
        htonl(UML_DISPLAY_RELEASE), htonl(display->generation), htonl(display->slot),
    };
    close(display->acquire_fence);
    display->acquire_fence = -1;
    return uml_display_send(display->socket, message, sizeof(message), -1) == sizeof(message);
}

JNIEXPORT jboolean JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_presentHardware(JNIEnv *env, jclass type, jlong address,
                                                       jobject surface, jfloat frameRate)
{
    (void)type;
    HardwareDisplay *display = (void *)(uintptr_t)address;
    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!window) return JNI_FALSE;
    HardwareLayer *layer = get_layer(display, window);
    ANativeWindow_release(window);
    if (!layer) return JNI_FALSE;

    ReleasedBuffer *release = NULL;
    if (display->set_buffer_with_release) {
        release = track_buffer(layer, display->generation, display->slot);
        if (!release) return JNI_FALSE;
    } else if (layer->generation) {
        release = track_buffer(layer, layer->generation, layer->slot);
        if (!release) return JNI_FALSE;
    }
    ASurfaceTransaction *transaction = ASurfaceTransaction_create();
    ASurfaceTransaction_setBufferTransparency(transaction, layer->control,
                                             ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
    if (frameRate > 0.0f && layer->applied_frame_rate != frameRate) {
        if (display->set_frame_rate_with_strategy) {
            display->set_frame_rate_with_strategy(transaction, layer->control, frameRate,
                                                  ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT,
                                                  0 /* ONLY_IF_SEAMLESS */);
        } else {
            ASurfaceTransaction_setFrameRate(transaction, layer->control, frameRate,
                                             ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT);
        }
        layer->applied_frame_rate = frameRate;
    }
    AHardwareBuffer *buffer = display->buffers[display->slot];
    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(buffer, &desc);
    ARect bounds = { 0, 0, (int32_t)desc.width, (int32_t)desc.height };
    ASurfaceTransaction_setGeometry(transaction, layer->control, &bounds, &bounds,
                                    display->flip_y ? ANATIVEWINDOW_TRANSFORM_MIRROR_VERTICAL : 0);
    if (display->set_buffer_with_release) {
        display->set_buffer_with_release(transaction, layer->control, buffer,
                                         display->acquire_fence, release, buffer_released);
    } else {
        if (release) ASurfaceTransaction_setOnComplete(transaction, release, previous_buffer_released);
        ASurfaceTransaction_setBuffer(transaction, layer->control, buffer, display->acquire_fence);
    }
    display->acquire_fence = -1;
    layer->generation = display->generation;
    layer->slot = display->slot;
    ASurfaceTransaction_apply(transaction);
    ASurfaceTransaction_delete(transaction);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_disableHardware(JNIEnv *env, jclass type, jlong address)
{
    (void)env;
    (void)type;
    HardwareDisplay *display = (void *)(uintptr_t)address;
    detach_layer(display);
    clear_hardware_buffers(display);
}

JNIEXPORT void JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_closeHardware(JNIEnv *env, jclass type, jlong address)
{
    HardwareDisplay *display = (void *)(uintptr_t)address;
    shutdown(display->socket, SHUT_RDWR);
    Java_dev_ubuntuvm_app_SharedFramebuffer_disableHardware(env, type, address);
    close(display->socket);
    free(display);
}

JNIEXPORT jlong JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_map(JNIEnv *env, jclass type, jint fd)
{
    (void)env;
    (void)type;
    struct stat statbuf;
    if (fstat(fd, &statbuf) < 0 || statbuf.st_size != FRAMEBUFFER_BYTES) {
        return 0;
    }
    void *memory = mmap(NULL, FRAMEBUFFER_BYTES, PROT_READ, MAP_SHARED, fd, 0);
    return memory == MAP_FAILED ? 0 : (jlong)(uintptr_t)memory;
}

JNIEXPORT void JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_unmap(JNIEnv *env, jclass type, jlong address)
{
    (void)env;
    (void)type;
    munmap((void *)(uintptr_t)address, FRAMEBUFFER_BYTES);
}

JNIEXPORT jintArray JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_readCursor(JNIEnv *env, jclass type, jlong address)
{
    (void)type;
    jintArray pixels = (*env)->NewIntArray(env, CURSOR_PIXELS);
    if (pixels) {
        atomic_thread_fence(memory_order_acquire);
        (*env)->SetIntArrayRegion(env, pixels, 0, CURSOR_PIXELS, (const jint *)(uintptr_t)address);
    }
    return pixels;
}

JNIEXPORT jboolean JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_present(JNIEnv *env, jclass type, jobject surface,
        jlong address, jint width, jint height, jint x, jint y, jint w, jint h)
{
    (void)type;
    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!window) return JNI_FALSE;
    ARect dirty = { x, y, x + w, y + h };
    if (ANativeWindow_getWidth(window) != width || ANativeWindow_getHeight(window) != height ||
            ANativeWindow_getFormat(window) != WINDOW_FORMAT_RGBA_8888) {
        if (ANativeWindow_setBuffersGeometry(window, width, height, WINDOW_FORMAT_RGBA_8888) < 0) {
            ANativeWindow_release(window);
            return JNI_FALSE;
        }
        dirty = (ARect){ 0, 0, width, height };
    }

    ANativeWindow_Buffer buffer;
    if (ANativeWindow_lock(window, &buffer, &dirty) < 0) {
        ANativeWindow_release(window);
        return JNI_FALSE;
    }
    int valid = buffer.bits && buffer.width == width && buffer.height == height &&
                buffer.stride >= width && buffer.format == WINDOW_FORMAT_RGBA_8888 &&
                dirty.left >= 0 && dirty.left <= dirty.right && dirty.right <= width &&
                dirty.top >= 0 && dirty.top <= dirty.bottom && dirty.bottom <= height;
    if (valid) {
        const uint32_t *frame = (const uint32_t *)((uintptr_t)address + CURSOR_BYTES);
        uint32_t *pixels = buffer.bits;
        size_t row_bytes = (dirty.right - dirty.left) * 4;
        atomic_thread_fence(memory_order_acquire);
        for (int row = dirty.top; row < dirty.bottom; row++) {
            memcpy(pixels + row * buffer.stride + dirty.left,
                   frame + row * width + dirty.left, row_bytes);
        }
    }
    int status = ANativeWindow_unlockAndPost(window);
    ANativeWindow_release(window);
    return valid && status == 0;
}

JNIEXPORT jlong JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_openVsyncShm(JNIEnv *env, jclass type, jstring pathString)
{
    (void)type;
    if (!pathString) return 0;
    const char *path = (*env)->GetStringUTFChars(env, pathString, NULL);
    if (!path) return 0;
    int fd = open(path, O_RDWR | O_CREAT | O_CLOEXEC, 0600);
    (*env)->ReleaseStringUTFChars(env, pathString, path);
    if (fd < 0) return 0;
    if (ftruncate(fd, UBUNTUVM_VSYNC_SHM_SIZE) < 0) {
        close(fd);
        return 0;
    }
    void *mapped = mmap(NULL, UBUNTUVM_VSYNC_SHM_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    close(fd);
    if (mapped == MAP_FAILED) return 0;
    struct ubuntuvm_vsync_shm *shm = mapped;
    memset(shm, 0, sizeof(*shm));
    shm->magic = UBUNTUVM_VSYNC_SHM_MAGIC;
    shm->version = UBUNTUVM_VSYNC_SHM_VERSION;
    atomic_thread_fence(memory_order_release);
    return (jlong)(uintptr_t)shm;
}

JNIEXPORT void JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_updateVsyncShm(JNIEnv *env, jclass type, jlong address,
                                                       jlong vsyncNs, jlong periodNs,
                                                       jlong phaseOffsetNs)
{
    (void)env;
    (void)type;
    if (!address) return;
    struct ubuntuvm_vsync_shm *shm = (void *)(uintptr_t)address;
    uint32_t seq = __atomic_load_n(&shm->seq, __ATOMIC_RELAXED);
    __atomic_store_n(&shm->seq, seq + 1U, __ATOMIC_RELAXED);
    __atomic_thread_fence(__ATOMIC_RELEASE);
    shm->vsync_ns = vsyncNs;
    shm->period_ns = periodNs;
    shm->phase_offset_ns = phaseOffsetNs;
    __atomic_store_n(&shm->seq, seq + 2U, __ATOMIC_RELEASE);
}

JNIEXPORT void JNICALL
Java_dev_ubuntuvm_app_SharedFramebuffer_closeVsyncShm(JNIEnv *env, jclass type, jlong address)
{
    (void)env;
    (void)type;
    if (address) munmap((void *)(uintptr_t)address, UBUNTUVM_VSYNC_SHM_SIZE);
}
