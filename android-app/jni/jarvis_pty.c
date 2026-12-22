/*
 * Native JNI Pseudo-Terminal (PTY) Engine for JarvisOS Android App.
 * Implements real Linux openpty/forkpty, window resize (TIOCSWINSZ),
 * full duplex master fd I/O, and process group signal handling.
 */
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pty.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static void free_str_array(char **arr, int count) {
    if (!arr) return;
    for (int i = 0; i < count; i++) {
        free(arr[i]);
    }
    free(arr);
}

static char **jstring_array_to_c(JNIEnv *env, jobjectArray jarr, int *out_len) {
    if (!jarr) {
        if (out_len) *out_len = 0;
        return NULL;
    }
    jsize len = (*env)->GetArrayLength(env, jarr);
    char **res = (char **)calloc((size_t)(len + 1), sizeof(char *));
    if (!res) return NULL;
    for (jsize i = 0; i < len; i++) {
        jstring js = (jstring)(*env)->GetObjectArrayElement(env, jarr, i);
        if (!js) {
            res[i] = strdup("");
            continue;
        }
        const char *utf = (*env)->GetStringUTFChars(env, js, NULL);
        res[i] = strdup(utf ? utf : "");
        if (utf) (*env)->ReleaseStringUTFChars(env, js, utf);
        (*env)->DeleteLocalRef(env, js);
    }
    res[len] = NULL;
    if (out_len) *out_len = (int)len;
    return res;
}

JNIEXPORT jintArray JNICALL
Java_com_israil_jarvisos_JarvisPty_nativeStartPty(
        JNIEnv *env, jclass clazz,
        jstring jcmd, jstring jcwd,
        jobjectArray jargv, jobjectArray jenvp,
        jint rows, jint cols) {
    (void)clazz;
    const char *cmd = (*env)->GetStringUTFChars(env, jcmd, NULL);
    const char *cwd = jcwd ? (*env)->GetStringUTFChars(env, jcwd, NULL) : NULL;

    int argc = 0, envc = 0;
    char **argv = jstring_array_to_c(env, jargv, &argc);
    char **envp = jstring_array_to_c(env, jenvp, &envc);

    int master_fd = -1;
    int slave_fd = -1;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 32);
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);

    if (openpty(&master_fd, &slave_fd, NULL, NULL, &ws) != 0) {
        (*env)->ReleaseStringUTFChars(env, jcmd, cmd);
        if (cwd) (*env)->ReleaseStringUTFChars(env, jcwd, cwd);
        free_str_array(argv, argc);
        free_str_array(envp, envc);
        return NULL;
    }

    struct termios tios;
    if (tcgetattr(slave_fd, &tios) == 0) {
        tios.c_iflag |= IUTF8;
        tios.c_cc[VERASE] = 0x7f;
        tcsetattr(slave_fd, TCSANOW, &tios);
    }

    pid_t pid = fork();
    if (pid < 0) {
        close(master_fd);
        close(slave_fd);
        (*env)->ReleaseStringUTFChars(env, jcmd, cmd);
        if (cwd) (*env)->ReleaseStringUTFChars(env, jcwd, cwd);
        free_str_array(argv, argc);
        free_str_array(envp, envc);
        return NULL;
    }

    if (pid == 0) {
        /* Child process inside fresh PTY session */
        close(master_fd);
        setsid();
        ioctl(slave_fd, TIOCSCTTY, 0);
        dup2(slave_fd, STDIN_FILENO);
        dup2(slave_fd, STDOUT_FILENO);
        dup2(slave_fd, STDERR_FILENO);
        if (slave_fd > STDERR_FILENO) close(slave_fd);

        /* Reset blocked/ignored signals before exec */
        sigset_t set;
        sigemptyset(&set);
        sigprocmask(SIG_SETMASK, &set, NULL);
        signal(SIGINT, SIG_DFL);
        signal(SIGQUIT, SIG_DFL);
        signal(SIGTERM, SIG_DFL);
        signal(SIGPIPE, SIG_DFL);

        if (cwd && cwd[0]) {
            if (chdir(cwd) != 0) {
                /* ignore if non-existent, parent tracks valid dir */
            }
        }
        if (envp) {
            execve(cmd, argv, envp);
        } else {
            execv(cmd, argv);
        }
        _exit(127);
    }

    /* Parent */
    close(slave_fd);
    int flags = fcntl(master_fd, F_GETFD, 0);
    if (flags >= 0) fcntl(master_fd, F_SETFD, flags | FD_CLOEXEC);

    (*env)->ReleaseStringUTFChars(env, jcmd, cmd);
    if (cwd) (*env)->ReleaseStringUTFChars(env, jcwd, cwd);
    free_str_array(argv, argc);
    free_str_array(envp, envc);

    jint pair[2] = {(jint)pid, (jint)master_fd};
    jintArray out = (*env)->NewIntArray(env, 2);
    if (out) (*env)->SetIntArrayRegion(env, out, 0, 2, pair);
    return out;
}

JNIEXPORT void JNICALL
Java_com_israil_jarvisos_JarvisPty_nativeSetPtySize(JNIEnv *env, jclass clazz, jint fd, jint rows, jint cols) {
    (void)env;
    (void)clazz;
    if (fd < 0) return;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 32);
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL
Java_com_israil_jarvisos_JarvisPty_nativeReadFd(JNIEnv *env, jclass clazz, jint fd, jbyteArray jbuf) {
    (void)clazz;
    if (fd < 0 || !jbuf) return -1;
    jsize cap = (*env)->GetArrayLength(env, jbuf);
    if (cap <= 0) return 0;
    jbyte stack_buf[4096];
    jbyte *ptr = (cap <= (jsize)sizeof(stack_buf)) ? stack_buf : (jbyte *)malloc((size_t)cap);
    if (!ptr) return -1;

    ssize_t n;
    do {
        n = read(fd, ptr, (size_t)cap);
    } while (n < 0 && errno == EINTR);

    if (n > 0) {
        (*env)->SetByteArrayRegion(env, jbuf, 0, (jsize)n, ptr);
    }
    if (ptr != stack_buf) free(ptr);
    return (jint)n;
}

JNIEXPORT jint JNICALL
Java_com_israil_jarvisos_JarvisPty_nativeWriteFd(JNIEnv *env, jclass clazz, jint fd, jbyteArray jbuf, jint len) {
    (void)clazz;
    if (fd < 0 || !jbuf || len <= 0) return -1;
    jbyte *ptr = (*env)->GetByteArrayElements(env, jbuf, NULL);
    if (!ptr) return -1;
    ssize_t total = 0;
    while (total < len) {
        ssize_t w = write(fd, ptr + total, (size_t)(len - total));
        if (w < 0) {
            if (errno == EINTR) continue;
            break;
        }
        total += w;
    }
    (*env)->ReleaseByteArrayElements(env, jbuf, ptr, JNI_ABORT);
    return (jint)total;
}

JNIEXPORT jint JNICALL
Java_com_israil_jarvisos_JarvisPty_nativeWaitFor(JNIEnv *env, jclass clazz, jint pid) {
    (void)env;
    (void)clazz;
    if (pid <= 0) return -1;
    int status = 0;
    pid_t r;
    do {
        r = waitpid((pid_t)pid, &status, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return status;
}

JNIEXPORT void JNICALL
Java_com_israil_jarvisos_JarvisPty_nativeKill(JNIEnv *env, jclass clazz, jint pid, jint sig) {
    (void)env;
    (void)clazz;
    if (pid <= 0) return;
    /* Send signal to foreground process group of child first, then pid itself */
    kill((pid_t)(-pid), sig);
    kill((pid_t)pid, sig);
}

JNIEXPORT void JNICALL
Java_com_israil_jarvisos_JarvisPty_nativeCloseFd(JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    if (fd >= 0) close(fd);
}
