#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <sys/wait.h>
#include <sys/ioctl.h>
#include <sys/types.h>
#include <signal.h>
#include <termios.h>
#include <stdio.h>

#if defined(__APPLE__)
#include <util.h>
#else
#include <pty.h>
#endif


JNIEXPORT jintArray JNICALL
Java_com_freedroid_vm_Pty_create(JNIEnv *env, jclass clazz, jobjectArray cmd, jobjectArray envp, jstring cwd, jint rows, jint cols) {
    int master = -1;
    struct winsize ws;
    ws.ws_row = (rows > 0) ? rows : 24;
    ws.ws_col = (cols > 0) ? cols : 80;
    ws.ws_xpixel = 0;
    ws.ws_ypixel = 0;

    pid_t pid = forkpty(&master, NULL, NULL, &ws);
    if (pid < 0) {
        return NULL;
    }

    if (pid == 0) {
        // child
        setsid();
        // env
        if (envp != NULL) {
            jsize n = (*env)->GetArrayLength(env, envp);
            for (jsize i = 0; i < n; i++) {
                jstring s = (jstring)(*env)->GetObjectArrayElement(env, envp, i);
                if (!s) continue;
                const char *cs = (*env)->GetStringUTFChars(env, s, NULL);
                if (cs) {
                    putenv(strdup(cs)); // intentionally leak in child
                    (*env)->ReleaseStringUTFChars(env, s, cs);
                }
                (*env)->DeleteLocalRef(env, s);
            }
        }
        // cwd
        if (cwd != NULL) {
            const char *cc = (*env)->GetStringUTFChars(env, cwd, NULL);
            if (cc && cc[0]) chdir(cc);
            if (cc) (*env)->ReleaseStringUTFChars(env, cwd, cc);
        }

        // build argv
        jsize argc = (*env)->GetArrayLength(env, cmd);
        char **argv = (char **)calloc((size_t)argc + 1, sizeof(char *));
        for (jsize i = 0; i < argc; i++) {
            jstring s = (jstring)(*env)->GetObjectArrayElement(env, cmd, i);
            const char *cs = s ? (*env)->GetStringUTFChars(env, s, NULL) : NULL;
            argv[i] = cs ? strdup(cs) : strdup("");
            if (s && cs) (*env)->ReleaseStringUTFChars(env, s, cs);
            if (s) (*env)->DeleteLocalRef(env, s);
        }
        argv[argc] = NULL;

        execvp(argv[0], argv);
        // try execv absolute
        execv(argv[0], argv);
        fprintf(stderr, "exec failed: %s (%d)\n", argv[0], errno);
        _exit(127);
    }

    // parent
    // make master blocking (we'll use threads on Java side)
    int flags = fcntl(master, F_GETFL);
    if (flags >= 0) fcntl(master, F_SETFL, flags & ~O_NONBLOCK);

    jintArray res = (*env)->NewIntArray(env, 2);
    if (!res) { close(master); return NULL; }
    jint vals[2];
    vals[0] = master;
    vals[1] = (jint)pid;
    (*env)->SetIntArrayRegion(env, res, 0, 2, vals);
    return res;
}

JNIEXPORT jint JNICALL
Java_com_freedroid_vm_Pty_write(JNIEnv *env, jclass clazz, jint fd, jbyteArray data, jint off, jint len) {
    if (data == NULL) return -1;
    jbyte *buf = (*env)->GetByteArrayElements(env, data, NULL);
    if (!buf) return -1;
    ssize_t n = write(fd, buf + off, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, data, buf, JNI_ABORT);
    return (jint)n;
}

JNIEXPORT jbyteArray JNICALL
Java_com_freedroid_vm_Pty_read(JNIEnv *env, jclass clazz, jint fd, jint maxLen) {
    if (maxLen <= 0) maxLen = 4096;
    jbyte *buf = (jbyte *)malloc((size_t)maxLen);
    if (!buf) return NULL;
    ssize_t n = read(fd, buf, (size_t)maxLen);
    if (n <= 0) {
        free(buf);
        return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, (jsize)n);
    if (!out) { free(buf); return NULL; }
    (*env)->SetByteArrayRegion(env, out, 0, (jsize)n, buf);
    free(buf);
    return out;
}

JNIEXPORT void JNICALL
Java_com_freedroid_vm_Pty_resize(JNIEnv *env, jclass clazz, jint fd, jint rows, jint cols) {
    struct winsize ws;
    ws.ws_row = (rows > 0) ? rows : 24;
    ws.ws_col = (cols > 0) ? cols : 80;
    ws.ws_xpixel = 0;
    ws.ws_ypixel = 0;
    ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL
Java_com_freedroid_vm_Pty_waitpid(JNIEnv *env, jclass clazz, jint pid) {
    int status = 0;
    pid_t r = waitpid((pid_t)pid, &status, 0);
    if (r < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}

JNIEXPORT void JNICALL
Java_com_freedroid_vm_Pty_close(JNIEnv *env, jclass clazz, jint fd) {
    if (fd >= 0) close(fd);
}

JNIEXPORT void JNICALL
Java_com_freedroid_vm_Pty_kill(JNIEnv *env, jclass clazz, jint pid, jint sig) {
    if (pid > 0) kill((pid_t)pid, sig > 0 ? sig : SIGTERM);
}
