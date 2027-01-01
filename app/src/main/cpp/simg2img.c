/* NekoFlash streaming sparse v1 decoder. Android NDK and Linux host tests. */
#define _GNU_SOURCE
#define _FILE_OFFSET_BITS 64
#include "super_part.h"
#include "image_rollback.h"
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <zlib.h>

static FILE *source;
static char temp[PATH_MAX];
static volatile sig_atomic_t staged;
static volatile sig_atomic_t committed;
static struct stat staging_identity;
static volatile sig_atomic_t staging_fd = -1;
static unsigned char buffer[256 * 1024];

static void cleanup(void) {
    if (staged) {
        // A FUSE daemon or another reader may still hold the inode after unlink.
        // Release the partial allocation via our own FD, not a reopened pathname.
        // Publication blocks cancellation until this FD is disarmed.
        int fd = staging_fd;
        if (fd >= 0) {
            image_truncate_owned_fd(fd, temp, &staging_identity);
            (void)close(fd);
            staging_fd = -1;
        }
        if (image_owned_name(temp, &staging_identity)) unlink(temp);
    }
}
static void interrupt(int sig) {
    if (committed) return;  // A signal queued during the successful commit is late.
    cleanup();
    _exit(128 + sig);
}
static void fail(const char *reason) {
    fprintf(stderr, "simg2img: %s\n", reason);
    fflush(stderr);
    // exit() would flush the still-open stdio writer *after* our atexit
    // rollback and could allocate a tail on an already unlinked inode again.
    cleanup();
    _exit(1);
}
static void take(void *dst, size_t n) {
    if (fread(dst, 1, n, source) != n)
        fail(ferror(source) ? "input read error" : "truncated sparse image");
}
static unsigned u16(void) {
    unsigned char b[2];
    take(b, 2);
    return b[0] | (b[1] << 8);
}
static uint32_t u32(void) {
    uint32_t low = u16();
    return low | ((uint32_t)u16() << 16);
}

static void publish(const char *out) {
#ifdef SYS_renameat2
    if (syscall(SYS_renameat2, AT_FDCWD, temp, AT_FDCWD, out, 1 /* NOREPLACE */) == 0) return;
    if (errno != ENOSYS && errno != EINVAL && errno != EOPNOTSUPP) fail(strerror(errno));
#endif
    // Older Android shared storage may lack both hard links and rename flags.
    int fd = open(out, O_CREAT | O_EXCL | O_WRONLY, 0600);
    if (fd < 0) fail(strerror(errno));
    struct stat placeholder;
    if (fstat(fd, &placeholder)) { int error = errno; close(fd); unlink(out); fail(strerror(error)); }
    if (close(fd) != 0 || rename(temp, out) != 0) {
        int error = errno;
        if (image_owned_name(out, &placeholder)) unlink(out);
        fail(strerror(error));
    }
}

int main(int argc, char **argv) {
    if (argc != 3) {
        fprintf(stderr, "Usage: simg2img INPUT.img OUTPUT.img\n");
        return 2;
    }
    if (is_super_part(argv[1])) fail("select a complete super.img, not a numbered part");
    const char *out = argv[2];
    int stream = !strcmp(argv[1], "-");
    source = stream ? stdin : fopen(argv[1], "rb");
    if (!source) fail(strerror(errno));
    struct stat previous;
    if (!lstat(out, &previous)) fail("destination already exists");
    if (errno != ENOENT) fail(strerror(errno));
    if (u32() != 0xed26ff3a || u16() != 1) fail("expected Android sparse v1");
    u16(); // minor
    unsigned header = u16(), chunkHeader = u16();
    uint64_t block = u32(), blocks = u32(), chunks = u32();
    uint32_t checksum = u32();
    if (header < 28 || chunkHeader < 12 || !block || block % 4 || !blocks || !chunks ||
        blocks > INT64_MAX / block) fail("invalid sparse header");
    take(buffer, header - 28);
    uint64_t length = block * blocks;
    const char *slash = strrchr(out, '/');
    size_t dir = slash ? (size_t)(slash - out + 1) : 0;
    const char suffix[] = ".neko-raw-XXXXXX";
    if (dir + sizeof suffix > sizeof temp) fail("output path too long");
    memcpy(temp, out, dir);
    memcpy(temp + dir, suffix, sizeof suffix);
    atexit(cleanup);
    struct sigaction action = {0};
    action.sa_handler = interrupt;
    const int signals[] = {SIGINT, SIGTERM, SIGHUP, SIGPIPE};
    sigemptyset(&action.sa_mask);
    for (size_t i = 0; i < sizeof signals / sizeof signals[0]; i++) sigaddset(&action.sa_mask, signals[i]);
    for (size_t i = 0; i < sizeof signals / sizeof signals[0]; i++)
        if (sigaction(signals[i], &action, NULL)) fail(strerror(errno));
    // Don't strand a new, unregistered temp if cancellation races mkstemp.
    sigset_t oldmask;
    if (sigprocmask(SIG_BLOCK, &action.sa_mask, &oldmask)) fail(strerror(errno));
    int fd = mkstemp(temp);
    if (fd < 0) fail(strerror(errno));
    if (fstat(fd, &staging_identity)) { int error = errno; close(fd); unlink(temp); fail(strerror(error)); }
    staging_fd = fd;
    staged = 1;
    if (sigprocmask(SIG_SETMASK, &oldmask, NULL)) fail(strerror(errno));
    struct statvfs space;
    if (fstatvfs(fd, &space)) fail(strerror(errno));
    if (!space.f_frsize || (length - 1) / space.f_frsize >= space.f_bavail)
        fail("insufficient free space");
    // Keep an independent handle for rollback even if fclose on the writer
    // fails or a destination collision is discovered after its successful close.
    int writer = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (writer < 0) fail(strerror(errno));
    FILE *target = fdopen(writer, "wb");
    if (!target) fail(strerror(errno));
    uint64_t done = 0;
    uint32_t crc = 0;
    int last = -1;
    if (stream) fprintf(stderr, "RAW 0 %" PRIu64 "\n", length);
    for (uint64_t i = 0; i < chunks; ++i) {
        unsigned type = u16();
        u16(); // reserved
        uint64_t count = u32(), size = u32();
        if (count > (length - done) / block) fail("chunk exceeds declared length");
        uint64_t remaining = count * block;
        take(buffer, chunkHeader - 12);
        switch (type) {
        case 0xcac1:
            if (size != chunkHeader + remaining) fail("bad RAW size");
            break;
        case 0xcac2:
            if (size != chunkHeader + 4) fail("bad FILL size");
            take(buffer, 4);
            for (size_t n = 4; n < sizeof buffer && n < remaining; n *= 2) memcpy(buffer + n, buffer, n);
            break;
        case 0xcac3:
            if (size != chunkHeader) fail("bad DONT_CARE size");
            memset(buffer, 0, remaining < sizeof buffer ? (size_t)remaining : sizeof buffer);
            break;
        case 0xcac4:
            if (count || size != chunkHeader + 4 || u32() != crc) fail("bad CRC32 chunk");
            continue;
        default: fail("unknown sparse chunk");
        }
        while (remaining) {
            unsigned n = remaining < sizeof buffer ? (unsigned)remaining : sizeof buffer;
            if (type == 0xcac1) take(buffer, n);
            if (fwrite(buffer, 1, n, target) != n) fail("output write failed");
            crc = crc32(crc, buffer, n);
            done += n;
            remaining -= n;
            int percent = (int)(99.0 * (double)done / (double)length);
            if (percent > last) {
                if (stream) fprintf(stderr, "RAW %" PRIu64 " %" PRIu64 "\n", done, length);
                else fprintf(stderr, "simg2img %d%%\n", percent);
                last = percent;
            }
        }
    }
    if (done != length || fgetc(source) != EOF || ferror(source)) fail("sparse length mismatch");
    if (checksum && checksum != crc) fail("header CRC32 mismatch");
    if (fflush(target) || fsync(writer) || fclose(target)) fail("cannot finish output");
    // Reserve/rename/disarm is one commit. In particular SIGTERM during the
    // O_EXCL fallback cannot strand a zero-byte destination or retract success.
    if (sigprocmask(SIG_BLOCK, &action.sa_mask, &oldmask)) fail(strerror(errno));
    publish(out);
    staged = 0;
    staging_fd = -1;
    if (close(fd)) {
        image_discard_closed(out, &staging_identity);
        fail("cannot finish output");
    }
    committed = 1;
    if (sigprocmask(SIG_SETMASK, &oldmask, NULL)) fail(strerror(errno));
    fprintf(stderr, "simg2img 100%% (%" PRIu64 " bytes)\n", length);
    return 0;
}
