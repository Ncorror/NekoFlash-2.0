/* Release only an unpublished inode created by this invocation. */
#pragma once
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

static inline int image_same_inode(const struct stat *a, const struct stat *b) {
    return a->st_dev == b->st_dev && a->st_ino == b->st_ino;
}
static inline int image_owned_name(const char *path, const struct stat *owner) {
    struct stat s;
    return lstat(path, &s) == 0 && image_same_inode(&s, owner);
}

/* Reclaim blocks on the owned descriptor. Truncation can be unsupported on
 * shared storage, especially after unlink. In that case the caller still
 * closes/removes its staging file; never retry through an unrelated path.
 * This intentionally handles the result even in signal-handler cleanup. */
static inline void image_reclaim_blocks(int fd) {
    if (ftruncate(fd, 0) != 0) return;
}

/* Never change data through an added hard link or a moved staging file. */
static inline void image_truncate_owned_fd(int fd, const char *path, const struct stat *owner) {
    struct stat s;
    if (fstat(fd, &s) == 0 && image_same_inode(&s, owner) &&
            (!s.st_nlink || (s.st_nlink == 1 && image_owned_name(path, owner))))
        image_reclaim_blocks(fd);
}

/* A partition writer need not park an FD per partition (up to 4096). A
 * reopened name is never opened with O_TRUNC. Only truncate that FD once it
 * matches our original inode AND no names anywhere still point to it. */
static inline void image_discard_closed(const char *path, const struct stat *owner) {
    if (!image_owned_name(path, owner)) return;
    int fd = open(path, O_WRONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    struct stat s;
    if (fd >= 0 && fstat(fd, &s) == 0 && image_same_inode(&s, owner)
            && image_owned_name(path, owner) && unlink(path) == 0) {
        if (fstat(fd, &s) == 0 && !s.st_nlink) image_reclaim_blocks(fd);
        (void)close(fd);
        return;
    }
    if (fd >= 0) (void)close(fd);
    // Shared storage can refuse unlink while we hold an FD. Close first,
    // revalidate, and remove only our original name (no unverified truncation).
    if (image_owned_name(path, owner)) (void)unlink(path);
}
