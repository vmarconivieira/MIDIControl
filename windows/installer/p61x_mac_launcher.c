/*
 * Native Mach-O GUI & CLI launcher for P61x Console.app on macOS.
 * Compiled as Contents/MacOS/P61x Console so macOS Gatekeeper, AMFI, Dock, TCC
 * permissions (CoreAudio / CoreMIDI / Bluetooth) and bottom-up codesign see a
 * genuine Mach-O CFBundleExecutable instead of a shell script.
 */
#include <errno.h>
#include <limits.h>
#include <mach-o/dyld.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static void ensure_dir_recursive(const char *path) {
    char tmp[PATH_MAX];
    size_t len = strlen(path);
    if (len == 0 || len >= sizeof(tmp)) return;
    memcpy(tmp, path, len + 1);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = '\0';
            mkdir(tmp, 0755);
            *p = '/';
        }
    }
    mkdir(tmp, 0755);
}

int main(int argc, char *argv[]) {
    char raw_exe[PATH_MAX];
    uint32_t sz = sizeof(raw_exe);
    if (_NSGetExecutablePath(raw_exe, &sz) != 0) {
        fprintf(stderr, "P61x Console: failed to locate executable path\n");
        return 1;
    }

    char exe_real[PATH_MAX];
    if (!realpath(raw_exe, exe_real)) {
        strncpy(exe_real, raw_exe, sizeof(exe_real) - 1);
        exe_real[sizeof(exe_real) - 1] = '\0';
    }

    char *slash = strrchr(exe_real, '/');
    if (!slash) return 1;
    *slash = '\0'; /* Contents/MacOS */
    char *contents_slash = strrchr(exe_real, '/');
    if (!contents_slash) return 1;
    *contents_slash = '\0'; /* Contents */

    char app_dir[PATH_MAX];
    char main_py[PATH_MAX];
    char py_bin[PATH_MAX];
    char dsp_libs[PATH_MAX];
    char dsp_dir[PATH_MAX];
    snprintf(app_dir, sizeof(app_dir), "%s/Resources/app", exe_real);
    snprintf(main_py, sizeof(main_py), "%s/main.py", app_dir);
    snprintf(py_bin, sizeof(py_bin), "%s/Resources/runtime/bin/python3.12", exe_real);
    if (access(py_bin, X_OK) != 0) {
        snprintf(py_bin, sizeof(py_bin), "%s/Resources/runtime/bin/python3", exe_real);
    }
    snprintf(dsp_dir, sizeof(dsp_dir), "%s/dsp", app_dir);
    snprintf(dsp_libs, sizeof(dsp_libs), "%s/dsp/libs", app_dir);

    const char *home = getenv("HOME");
    if (home && *home) {
        char log_dir[PATH_MAX];
        char log_path[PATH_MAX];
        snprintf(log_dir, sizeof(log_dir), "%s/Library/Logs/P61xConsole", home);
        ensure_dir_recursive(log_dir);
        snprintf(log_path, sizeof(log_path), "%s/p61x_runtime.log", log_dir);
        setenv("P61X_RUNTIME_LOG", log_path, 1);
    }

    setenv("PYTHONUTF8", "1", 1);
    setenv("PYTHONNOUSERSITE", "1", 1);
    setenv("QT_ENABLE_HIGHDPI_SCALING", "1", 1);
    setenv("QTWEBENGINE_DISABLE_SANDBOX", "1", 1);
    setenv("QTWEBENGINE_CHROMIUM_FLAGS",
           "--disable-features=WebMidi,WebHID,WebUSB,HardwareMediaKeyHandling", 0);

    const char *old_pp = getenv("PYTHONPATH");
    if (old_pp && *old_pp) {
        char new_pp[PATH_MAX * 2];
        snprintf(new_pp, sizeof(new_pp), "%s:%s", app_dir, old_pp);
        setenv("PYTHONPATH", new_pp, 1);
    } else {
        setenv("PYTHONPATH", app_dir, 1);
    }

    const char *old_dyld = getenv("DYLD_FALLBACK_LIBRARY_PATH");
    char new_dyld[PATH_MAX * 2];
    if (old_dyld && *old_dyld) {
        snprintf(new_dyld, sizeof(new_dyld), "%s:%s:%s", dsp_libs, dsp_dir, old_dyld);
    } else {
        snprintf(new_dyld, sizeof(new_dyld), "%s:%s:/usr/local/lib:/usr/lib", dsp_libs, dsp_dir);
    }
    setenv("DYLD_FALLBACK_LIBRARY_PATH", new_dyld, 1);

    char **child_argv = (char **)calloc((size_t)argc + 3, sizeof(char *));
    if (!child_argv) return 1;
    child_argv[0] = py_bin;
    child_argv[1] = main_py;
    for (int i = 1; i < argc; i++) {
        child_argv[i + 1] = argv[i];
    }
    child_argv[argc + 1] = NULL;

    execv(py_bin, child_argv);
    fprintf(stderr, "P61x Console: execv('%s') failed: %s\n", py_bin, strerror(errno));
    free(child_argv);
    return 1;
}
