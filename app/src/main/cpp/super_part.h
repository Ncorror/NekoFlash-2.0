#pragma once
#include <string.h>
#include <strings.h>

// A single fastboot fragment may contain valid LP metadata but holes for other pieces.
static inline int is_super_part(const char *path) {
    const char *slash = strrchr(path, '/');
    const char *base = slash ? slash + 1 : path;
    const char prefix[] = "super.img";
    if (strncasecmp(base, prefix, sizeof(prefix) - 1)) return 0;
    const char *suffix = base + sizeof(prefix) - 1;
    if (*suffix == '_' && !strncasecmp(suffix + 1, "sparsechunk.", 12)) suffix += 13;
    else if (*suffix == '.') {
        ++suffix;
        if (!strncasecmp(suffix, "sparsechunk.", 12)) suffix += 12;
    } else return 0;
    return *suffix && suffix[strspn(suffix, "0123456789")] == '\0';
}
