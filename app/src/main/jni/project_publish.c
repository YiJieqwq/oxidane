#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <linux/fs.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

// JNI's modified UTF-8 would change supplementary characters in attachment names.
static int path_bytes(JNIEnv *env, jbyteArray bytes, char out[PATH_MAX]) {
    jsize n = (*env)->GetArrayLength(env, bytes);
    if (n >= PATH_MAX) return ENAMETOOLONG;
    (*env)->GetByteArrayRegion(env, bytes, 0, n, (jbyte *)out);
    if ((*env)->ExceptionCheck(env) || !n || memchr(out, 0, n)) return EINVAL;
    out[n] = '\0';
    return 0;
}

JNIEXPORT jint JNICALL
Java_io_hydrion_hub_model_ProjectNative_renameExclusive(
        JNIEnv *env, jobject self, jbyteArray from, jbyteArray to) {
    (void)self;
    char src[PATH_MAX], dst[PATH_MAX];
    int error = path_bytes(env, from, src);
    if (error) return error;
    error = path_bytes(env, to, dst);
    if (error) return error;
    // Bionic's renameat2 wrapper starts at API 30. The kernel operation is in
    // Android's app syscall allowlist from API 26. Never fall back to rename().
    return syscall(SYS_renameat2, AT_FDCWD, src, AT_FDCWD, dst, RENAME_NOREPLACE) == 0
        ? 0 : errno;
}
