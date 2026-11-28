#include <android/native_window_jni.h>
#include <jni.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>

enum {
    CURSOR_PIXELS = 64 * 64,
    CURSOR_BYTES = CURSOR_PIXELS * 4,
    FRAMEBUFFER_BYTES = CURSOR_BYTES + 3840 * 2160 * 4,
};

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
