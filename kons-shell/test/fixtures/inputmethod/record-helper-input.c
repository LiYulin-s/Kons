// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only read observer. Records bytes the real helper actually reads from stdin.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <sys/syscall.h>
#include <unistd.h>

static ssize_t (*original_read)(int, void *, size_t);
static int capture_fd = -1;

__attribute__((constructor)) static void initialize_capture(void) {
    original_read = dlsym(RTLD_NEXT, "read");
    const char *path = getenv("KONS_IME_INPUT_CAPTURE");
    if (!original_read || !path) _exit(125);
    capture_fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (capture_fd < 0) _exit(125);
}

ssize_t read(int fd, void *buffer, size_t size) {
    // Loader constructors may read before this observer's constructor runs.
    ssize_t count = original_read ? original_read(fd, buffer, size) : syscall(SYS_read, fd, buffer, size);
    int saved_errno = errno;
    if (fd == STDIN_FILENO && count > 0 && capture_fd >= 0) {
        size_t offset = 0;
        while (offset < (size_t)count) {
            ssize_t written = write(capture_fd, (char *)buffer + offset, (size_t)count - offset);
            if (written < 0 && errno == EINTR) continue;
            if (written <= 0) _exit(125);
            offset += (size_t)written;
        }
    }
    errno = saved_errno;
    return count;
}
