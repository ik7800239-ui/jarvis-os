/*
 * Built-in JarvisOS Shell & Applet Dispatcher (Bionic NDK).
 * Ensures LD_LIBRARY_PATH includes nativeLibraryDir and dispatches
 * either `--applet <name> ...` or interactive/non-interactive BusyBox `ash`.
 */
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
    char self[PATH_MAX] = {0};
    ssize_t n = readlink("/proc/self/exe", self, sizeof(self) - 1);
    if (n <= 0) {
        fprintf(stderr, "jarvis_sh: cannot resolve self\n");
        return 127;
    }
    self[n] = '\0';

    char *slash = strrchr(self, '/');
    if (!slash) return 127;
    *slash = '\0'; /* self is now nativeLibraryDir */

    const char *old_ld = getenv("LD_LIBRARY_PATH");
    char ld_buf[4096];
    if (old_ld && old_ld[0]) {
        snprintf(ld_buf, sizeof(ld_buf), "%s:%s", self, old_ld);
    } else {
        snprintf(ld_buf, sizeof(ld_buf), "%s", self);
    }
    setenv("LD_LIBRARY_PATH", ld_buf, 1);
    setenv("JARVIS_LIB_DIR", self, 1);

    char sh_self[PATH_MAX];
    snprintf(sh_self, sizeof(sh_self), "%s/libjarvis_sh.so", self);
    setenv("JARVIS_SH", sh_self, 1);

    char bb_path[PATH_MAX];
    snprintf(bb_path, sizeof(bb_path), "%s/libbusybox.so", self);

    if (argc >= 3 && strcmp(argv[1], "--applet") == 0) {
        /* Execute specific BusyBox applet with argv[0] = argv[2] */
        execv(bb_path, &argv[2]);
        perror("jarvis_sh exec applet");
        return 127;
    }

    char **nargv = (char **)calloc((size_t)(argc + 1), sizeof(char *));
    if (!nargv) return 127;
    nargv[0] = "ash";
    for (int i = 1; i < argc; i++) {
        nargv[i] = argv[i];
    }
    nargv[argc] = NULL;

    execv(bb_path, nargv);
    perror("jarvis_sh exec ash");
    free(nargv);
    return 127;
}
