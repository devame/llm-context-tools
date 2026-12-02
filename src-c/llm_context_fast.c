#if defined(__APPLE__)
#define _DARWIN_C_SOURCE
#else
#define _POSIX_C_SOURCE 200809L
#endif

#include <ctype.h>
#include <errno.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define FAST_TIMEOUT_MS 30000
#define MAX_DESC_BYTES (256 * 1024)
#define MAX_JSON_DEPTH 64

typedef struct {
    char *data;
    size_t len;
    size_t cap;
} strbuf_t;

static int sb_reserve(strbuf_t *sb, size_t extra) {
    if (extra > SIZE_MAX - sb->len - 1) return 0;
    size_t needed = sb->len + extra + 1;
    if (needed <= sb->cap) return 1;
    size_t ncap = sb->cap ? sb->cap : 256;
    while (ncap < needed) {
        if (ncap > SIZE_MAX / 2) {
            ncap = needed;
            break;
        }
        ncap *= 2;
    }
    char *nd = realloc(sb->data, ncap);
    if (!nd) return 0;
    sb->data = nd;
    sb->cap = ncap;
    return 1;
}

static int sb_append_n(strbuf_t *sb, const char *s, size_t n) {
    if (!sb_reserve(sb, n)) return 0;
    if (n > 0) memcpy(sb->data + sb->len, s, n);
    sb->len += n;
    sb->data[sb->len] = '\0';
    return 1;
}

static int sb_append_c(strbuf_t *sb, char c) {
    return sb_append_n(sb, &c, 1);
}

static int sb_append_s(strbuf_t *sb, const char *s) {
    return sb_append_n(sb, s, strlen(s));
}

static void sb_free(strbuf_t *sb) {
    free(sb->data);
    sb->data = NULL;
    sb->len = 0;
    sb->cap = 0;
}

static void fallback_java(int argc, char **argv) {
    if (argc < 2) _exit(1);
    size_t n_extra = (size_t)(argc - 2);
    char **jargv = calloc(n_extra + 6, sizeof(char *));
    if (!jargv) _exit(127);
    jargv[0] = "java";
    jargv[1] = "--enable-native-access=ALL-UNNAMED";
    jargv[2] = "-XX:TieredStopAtLevel=1";
    jargv[3] = "-jar";
    jargv[4] = argv[1];
    for (int i = 2; i < argc; i++) {
        jargv[3 + i] = argv[i];
    }
    jargv[n_extra + 5] = NULL;
    execvp("java", jargv);
    _exit(127);
}

static const char *trimmed_bounds(const char *s, size_t *out_len) {
    if (!s) return NULL;
    while (*s && isspace((unsigned char)*s)) s++;
    size_t len = strlen(s);
    while (len > 0 && isspace((unsigned char)s[len - 1])) len--;
    if (len == 0) return NULL;
    *out_len = len;
    return s;
}

static int equals_ci_n(const char *a, size_t alen, const char *b) {
    size_t blen = strlen(b);
    if (alen != blen) return 0;
    for (size_t i = 0; i < alen; i++) {
        if (tolower((unsigned char)a[i]) != tolower((unsigned char)b[i])) return 0;
    }
    return 1;
}

static int is_fast_path_allowed(int argc, char **argv) {
    int local_flag = 0;
    int help_flag = 0;
    const char *cmd = NULL;
    char **cmd_args = calloc((size_t)(argc > 0 ? argc : 1), sizeof(char *));
    if (!cmd_args) return 0;
    int n_cmd = 0;

    int i = 2;
    while (i < argc) {
        const char *a = argv[i];
        if (strcmp(a, "-C") == 0 || strcmp(a, "--project") == 0) {
            if (i + 1 >= argc) {
                free(cmd_args);
                return 0;
            }
            i += 2;
        } else if (strcmp(a, "--local") == 0) {
            local_flag = 1;
            i += 1;
        } else if (strcmp(a, "--global") == 0 || strcmp(a, "--no-autostart") == 0 ||
                   strcmp(a, "-q") == 0 || strcmp(a, "--quiet") == 0) {
            i += 1;
        } else if (strcmp(a, "--repo-id") == 0) {
            if (i + 1 >= argc) {
                free(cmd_args);
                return 0;
            }
            i += 2;
        } else if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            help_flag = 1;
            i += 1;
        } else if (cmd == NULL) {
            cmd = a;
            i += 1;
        } else {
            cmd_args[n_cmd++] = (char *)a;
            i += 1;
        }
    }

    int allowed = 0;
    if (!local_flag) {
        const char *eff_cmd = (help_flag || cmd == NULL) ? "help" : cmd;
        const char *subcmd = (n_cmd > 0) ? cmd_args[0] : NULL;
        if (strcmp(eff_cmd, "help") == 0 || strcmp(eff_cmd, "version") == 0 ||
            strcmp(eff_cmd, "query") == 0 || strcmp(eff_cmd, "context") == 0 ||
            strcmp(eff_cmd, "stats") == 0 || strcmp(eff_cmd, "entry-points") == 0 ||
            strcmp(eff_cmd, "side-effects") == 0) {
            allowed = 1;
        } else if (strcmp(eff_cmd, "export") == 0 || strcmp(eff_cmd, "summary") == 0) {
            allowed = 1;
            for (int j = 0; j < n_cmd; j++) {
                const char *x = cmd_args[j];
                if (strcmp(x, "--output") == 0 || strcmp(x, "-o") == 0 ||
                    strncmp(x, "--output=", 9) == 0) {
                    allowed = 0;
                    break;
                }
            }
        } else if (strcmp(eff_cmd, "semantic") == 0) {
            if (subcmd == NULL || strcmp(subcmd, "status") == 0 ||
                strcmp(subcmd, "failures") == 0 || strcmp(subcmd, "dirty") == 0) {
                allowed = 1;
                for (int j = 0; j < n_cmd; j++) {
                    if (strcmp(cmd_args[j], "--watch") == 0) {
                        allowed = 0;
                        break;
                    }
                }
            }
        } else if (strcmp(eff_cmd, "service") == 0) {
            if (subcmd == NULL || strcmp(subcmd, "status") == 0) {
                allowed = 1;
            }
        }
    }

    free(cmd_args);
    return allowed;
}

static char *get_cwd_alloc(void) {
    size_t cap = 4096;
    for (;;) {
        char *buf = malloc(cap);
        if (!buf) return NULL;
        if (getcwd(buf, cap) != NULL) return buf;
        free(buf);
        if (errno != ERANGE || cap > (1u << 20)) return NULL;
        cap *= 2;
    }
}

static char *normalize_abs_path(const char *path, size_t len) {
    if (!path || len == 0) return NULL;
    strbuf_t raw = {0};
    if (path[0] == '/') {
        if (!sb_append_n(&raw, path, len)) { sb_free(&raw); return NULL; }
    } else {
        char *cwd = get_cwd_alloc();
        if (!cwd) return NULL;
        int ok = sb_append_s(&raw, cwd) && sb_append_c(&raw, '/') && sb_append_n(&raw, path, len);
        free(cwd);
        if (!ok) { sb_free(&raw); return NULL; }
    }

    size_t n_parts = 0, cap_parts = 16;
    const char **parts = malloc(cap_parts * sizeof(char *));
    size_t *part_lens = malloc(cap_parts * sizeof(size_t));
    if (!parts || !part_lens) {
        free(parts);
        free(part_lens);
        sb_free(&raw);
        return NULL;
    }

    const char *p = raw.data;
    const char *end = raw.data + raw.len;
    while (p < end) {
        while (p < end && *p == '/') p++;
        if (p >= end) break;
        const char *seg = p;
        while (p < end && *p != '/') p++;
        size_t slen = (size_t)(p - seg);
        if (slen == 1 && seg[0] == '.') {
            continue;
        } else if (slen == 2 && seg[0] == '.' && seg[1] == '.') {
            if (n_parts > 0) n_parts--;
        } else {
            if (n_parts == cap_parts) {
                cap_parts *= 2;
                const char **np = realloc((void *)parts, cap_parts * sizeof(char *));
                size_t *nl = realloc(part_lens, cap_parts * sizeof(size_t));
                if (!np || !nl) {
                    free(np ? np : parts);
                    free(nl ? nl : part_lens);
                    sb_free(&raw);
                    return NULL;
                }
                parts = np;
                part_lens = nl;
            }
            parts[n_parts] = seg;
            part_lens[n_parts] = slen;
            n_parts++;
        }
    }

    strbuf_t out = {0};
    if (n_parts == 0) {
        sb_append_c(&out, '/');
    } else {
        for (size_t k = 0; k < n_parts; k++) {
            if (!sb_append_c(&out, '/') || !sb_append_n(&out, parts[k], part_lens[k])) {
                sb_free(&out);
                break;
            }
        }
    }
    free((void *)parts);
    free(part_lens);
    sb_free(&raw);
    return out.data;
}

static char *resolve_runtime_dir(void) {
    size_t len = 0;
    const char *rt = trimmed_bounds(getenv("LLM_CONTEXT_RUNTIME_DIR"), &len);
    if (rt) {
        return normalize_abs_path(rt, len);
    }
    const char *xdg = trimmed_bounds(getenv("XDG_RUNTIME_DIR"), &len);
    if (xdg) {
        char *base = normalize_abs_path(xdg, len);
        if (!base) return NULL;
        strbuf_t sb = {0};
        int ok = sb_append_s(&sb, base) && sb_append_s(&sb, "/llm-context");
        free(base);
        if (!ok) { sb_free(&sb); return NULL; }
        return sb.data;
    }
    const char *home = getenv("HOME");
    if (!home || !*home) return NULL;
    strbuf_t sb = {0};
    if (!sb_append_s(&sb, home) || !sb_append_s(&sb, "/.local/state/llm-context")) {
        sb_free(&sb);
        return NULL;
    }
    return sb.data;
}

static char *read_file_text(const char *path, size_t *out_len) {
    FILE *fp = fopen(path, "rb");
    if (!fp) return NULL;
    char *buf = malloc(MAX_DESC_BYTES + 1);
    if (!buf) {
        fclose(fp);
        return NULL;
    }
    size_t n = fread(buf, 1, MAX_DESC_BYTES, fp);
    int extra = fgetc(fp);
    fclose(fp);
    if (extra != EOF) {
        free(buf);
        return NULL;
    }
    buf[n] = '\0';
    if (out_len) *out_len = n;
    return buf;
}

static const char *find_edn_key_value(const char *text, const char *key) {
    size_t klen = strlen(key);
    const char *p = text;
    while ((p = strstr(p, key)) != NULL) {
        int boundary_before = (p == text || isspace((unsigned char)p[-1]) ||
                               p[-1] == '{' || p[-1] == ',');
        const char *after = p + klen;
        if (boundary_before && *after && isspace((unsigned char)*after)) {
            while (*after && isspace((unsigned char)*after)) after++;
            return after;
        }
        p += klen;
    }
    return NULL;
}

static int has_unix_transport(const char *text) {
    const char *val = find_edn_key_value(text, ":transport");
    if (!val) return 0;
    if (strncmp(val, ":unix", 5) != 0) return 0;
    unsigned char next = (unsigned char)val[5];
    return next == '\0' || (!isalnum(next) && next != '_');
}

static int extract_long(const char *text, const char *key, long long *out) {
    const char *val = find_edn_key_value(text, key);
    if (!val || !isdigit((unsigned char)*val)) return 0;
    errno = 0;
    char *endptr = NULL;
    long long v = strtoll(val, &endptr, 10);
    if (errno != 0 || endptr == val) return 0;
    *out = v;
    return 1;
}

static int hex_val(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static int parse_hex4(const char *p, uint32_t *out) {
    uint32_t v = 0;
    for (int i = 0; i < 4; i++) {
        int d = hex_val(p[i]);
        if (d < 0) return 0;
        v = (v << 4) | (uint32_t)d;
    }
    *out = v;
    return 1;
}

static int sb_append_utf8(strbuf_t *sb, uint32_t cp) {
    char buf[4];
    size_t n = 0;
    if (cp <= 0x7Fu) {
        buf[0] = (char)cp;
        n = 1;
    } else if (cp <= 0x7FFu) {
        buf[0] = (char)(0xC0u | (cp >> 6));
        buf[1] = (char)(0x80u | (cp & 0x3Fu));
        n = 2;
    } else if (cp <= 0xFFFFu) {
        buf[0] = (char)(0xE0u | (cp >> 12));
        buf[1] = (char)(0x80u | ((cp >> 6) & 0x3Fu));
        buf[2] = (char)(0x80u | (cp & 0x3Fu));
        n = 3;
    } else if (cp <= 0x10FFFFu) {
        buf[0] = (char)(0xF0u | (cp >> 18));
        buf[1] = (char)(0x80u | ((cp >> 12) & 0x3Fu));
        buf[2] = (char)(0x80u | ((cp >> 6) & 0x3Fu));
        buf[3] = (char)(0x80u | (cp & 0x3Fu));
        n = 4;
    } else {
        return 0;
    }
    return sb_append_n(sb, buf, n);
}

static char *parse_quoted_string_at(const char **pp, size_t *out_len) {
    const char *p = *pp;
    if (*p != '"') return NULL;
    p++;
    strbuf_t sb = {0};
    while (*p && *p != '"') {
        if (*p == '\\') {
            p++;
            if (!*p) { sb_free(&sb); return NULL; }
            switch (*p) {
                case '"': case '\\': case '/':
                    if (!sb_append_c(&sb, *p)) { sb_free(&sb); return NULL; }
                    p++;
                    break;
                case 'b':
                    if (!sb_append_c(&sb, '\b')) { sb_free(&sb); return NULL; }
                    p++;
                    break;
                case 'f':
                    if (!sb_append_c(&sb, '\f')) { sb_free(&sb); return NULL; }
                    p++;
                    break;
                case 'n':
                    if (!sb_append_c(&sb, '\n')) { sb_free(&sb); return NULL; }
                    p++;
                    break;
                case 'r':
                    if (!sb_append_c(&sb, '\r')) { sb_free(&sb); return NULL; }
                    p++;
                    break;
                case 't':
                    if (!sb_append_c(&sb, '\t')) { sb_free(&sb); return NULL; }
                    p++;
                    break;
                case 'u': {
                    uint32_t cp = 0;
                    if (!p[1] || !p[2] || !p[3] || !p[4] || !parse_hex4(p + 1, &cp)) {
                        sb_free(&sb);
                        return NULL;
                    }
                    p += 5;
                    if (cp >= 0xD800u && cp <= 0xDBFFu && p[0] == '\\' && p[1] == 'u') {
                        uint32_t low = 0;
                        if (p[2] && p[3] && p[4] && p[5] && parse_hex4(p + 2, &low) &&
                            low >= 0xDC00u && low <= 0xDFFFu) {
                            cp = 0x10000u + (((cp - 0xD800u) << 10) | (low - 0xDC00u));
                            p += 6;
                        }
                    }
                    if (!sb_append_utf8(&sb, cp)) { sb_free(&sb); return NULL; }
                    break;
                }
                default:
                    if (!sb_append_c(&sb, *p)) { sb_free(&sb); return NULL; }
                    p++;
                    break;
            }
        } else {
            if (!sb_append_c(&sb, *p)) { sb_free(&sb); return NULL; }
            p++;
        }
    }
    if (*p != '"') { sb_free(&sb); return NULL; }
    if (!sb.data) {
        if (!sb_reserve(&sb, 0)) return NULL;
        sb.data[0] = '\0';
    }
    *pp = p + 1;
    if (out_len) *out_len = sb.len;
    return sb.data;
}

static char *extract_edn_string(const char *text, const char *key, size_t *out_len) {
    const char *val = find_edn_key_value(text, key);
    if (!val || *val != '"') return NULL;
    return parse_quoted_string_at(&val, out_len);
}

static int sb_append_edn_string(strbuf_t *sb, const char *s) {
    if (!sb_append_c(sb, '"')) return 0;
    for (const unsigned char *p = (const unsigned char *)s; *p; p++) {
        unsigned char c = *p;
        switch (c) {
            case '"':  if (!sb_append_s(sb, "\\\"")) return 0; break;
            case '\\': if (!sb_append_s(sb, "\\\\")) return 0; break;
            case '\b': if (!sb_append_s(sb, "\\b")) return 0; break;
            case '\f': if (!sb_append_s(sb, "\\f")) return 0; break;
            case '\n': if (!sb_append_s(sb, "\\n")) return 0; break;
            case '\r': if (!sb_append_s(sb, "\\r")) return 0; break;
            case '\t': if (!sb_append_s(sb, "\\t")) return 0; break;
            default:
                if (c < 0x20u) {
                    char esc[8];
                    snprintf(esc, sizeof(esc), "\\u%04x", (unsigned int)c);
                    if (!sb_append_s(sb, esc)) return 0;
                } else {
                    if (!sb_append_c(sb, (char)c)) return 0;
                }
                break;
        }
    }
    return sb_append_c(sb, '"');
}

static long long monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return (long long)ts.tv_sec * 1000LL + (long long)(ts.tv_nsec / 1000000LL);
}

static const char *skip_ws(const char *p) {
    while (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r') p++;
    return p;
}

static int skip_json_value(const char **pp, int depth) {
    if (depth > MAX_JSON_DEPTH) return 0;
    const char *p = skip_ws(*pp);
    if (!*p) return 0;
    if (*p == '"') {
        size_t len = 0;
        char *tmp = parse_quoted_string_at(&p, &len);
        if (!tmp) return 0;
        free(tmp);
        *pp = p;
        return 1;
    }
    if (*p == '{') {
        p = skip_ws(p + 1);
        if (*p == '}') { *pp = p + 1; return 1; }
        for (;;) {
            p = skip_ws(p);
            if (*p != '"') return 0;
            size_t klen = 0;
            char *k = parse_quoted_string_at(&p, &klen);
            if (!k) return 0;
            free(k);
            p = skip_ws(p);
            if (*p != ':') return 0;
            p = skip_ws(p + 1);
            if (!skip_json_value(&p, depth + 1)) return 0;
            p = skip_ws(p);
            if (*p == '}') { *pp = p + 1; return 1; }
            if (*p != ',') return 0;
            p++;
        }
    }
    if (*p == '[') {
        p = skip_ws(p + 1);
        if (*p == ']') { *pp = p + 1; return 1; }
        for (;;) {
            if (!skip_json_value(&p, depth + 1)) return 0;
            p = skip_ws(p);
            if (*p == ']') { *pp = p + 1; return 1; }
            if (*p != ',') return 0;
            p++;
        }
    }
    if (strncmp(p, "true", 4) == 0) { *pp = p + 4; return 1; }
    if (strncmp(p, "false", 5) == 0) { *pp = p + 5; return 1; }
    if (strncmp(p, "null", 4) == 0) { *pp = p + 4; return 1; }
    if (*p == '-' || isdigit((unsigned char)*p)) {
        if (*p == '-') p++;
        if (!isdigit((unsigned char)*p)) return 0;
        while (isdigit((unsigned char)*p)) p++;
        if (*p == '.') {
            p++;
            if (!isdigit((unsigned char)*p)) return 0;
            while (isdigit((unsigned char)*p)) p++;
        }
        if (*p == 'e' || *p == 'E') {
            p++;
            if (*p == '+' || *p == '-') p++;
            if (!isdigit((unsigned char)*p)) return 0;
            while (isdigit((unsigned char)*p)) p++;
        }
        *pp = p;
        return 1;
    }
    return 0;
}

typedef struct {
    int fallback;
    int has_exit_code;
    int exit_code;
    char *stdout_str;
    size_t stdout_len;
    char *stderr_str;
    size_t stderr_len;
    char *error_str;
    size_t error_len;
} cli_fast_resp_t;

static void resp_free(cli_fast_resp_t *r) {
    free(r->stdout_str);
    free(r->stderr_str);
    free(r->error_str);
}

static int parse_cli_fast_response(const char *json, cli_fast_resp_t *r) {
    memset(r, 0, sizeof(*r));
    const char *p = skip_ws(json);
    if (*p != '{') return 0;
    p = skip_ws(p + 1);
    if (*p == '}') return 1;
    for (;;) {
        p = skip_ws(p);
        if (*p != '"') return 0;
        size_t klen = 0;
        char *key = parse_quoted_string_at(&p, &klen);
        if (!key) return 0;
        p = skip_ws(p);
        if (*p != ':') { free(key); return 0; }
        p = skip_ws(p + 1);

        if (strcmp(key, "fallback") == 0) {
            if (strncmp(p, "true", 4) == 0) {
                r->fallback = 1;
                p += 4;
            } else if (strncmp(p, "false", 5) == 0) {
                p += 5;
            } else if (strncmp(p, "null", 4) == 0) {
                p += 4;
            } else {
                if (!skip_json_value(&p, 1)) { free(key); return 0; }
            }
        } else if (strcmp(key, "exit-code") == 0) {
            if (strncmp(p, "null", 4) == 0) {
                p += 4;
            } else {
                errno = 0;
                char *endptr = NULL;
                long v = strtol(p, &endptr, 10);
                if (errno == 0 && endptr != p &&
                    (*endptr == '\0' || *endptr == ',' || *endptr == '}' ||
                     isspace((unsigned char)*endptr))) {
                    r->has_exit_code = 1;
                    r->exit_code = (int)v;
                    p = endptr;
                } else {
                    if (!skip_json_value(&p, 1)) { free(key); return 0; }
                }
            }
        } else if (strcmp(key, "stdout") == 0) {
            if (*p == '"') {
                free(r->stdout_str);
                r->stdout_str = parse_quoted_string_at(&p, &r->stdout_len);
                if (!r->stdout_str) { free(key); return 0; }
            } else {
                if (!skip_json_value(&p, 1)) { free(key); return 0; }
            }
        } else if (strcmp(key, "stderr") == 0) {
            if (*p == '"') {
                free(r->stderr_str);
                r->stderr_str = parse_quoted_string_at(&p, &r->stderr_len);
                if (!r->stderr_str) { free(key); return 0; }
            } else {
                if (!skip_json_value(&p, 1)) { free(key); return 0; }
            }
        } else if (strcmp(key, "error") == 0) {
            if (*p == '"') {
                free(r->error_str);
                r->error_str = parse_quoted_string_at(&p, &r->error_len);
                if (!r->error_str) { free(key); return 0; }
            } else if (strncmp(p, "null", 4) == 0) {
                p += 4;
            } else {
                const char *start = p;
                if (!skip_json_value(&p, 1)) { free(key); return 0; }
                size_t elen = (size_t)(p - start);
                free(r->error_str);
                r->error_str = malloc(elen + 1);
                if (!r->error_str) { free(key); return 0; }
                memcpy(r->error_str, start, elen);
                r->error_str[elen] = '\0';
                r->error_len = elen;
            }
        } else {
            if (!skip_json_value(&p, 1)) { free(key); return 0; }
        }

        free(key);
        p = skip_ws(p);
        if (*p == '}') {
            p = skip_ws(p + 1);
            return *p == '\0';
        }
        if (*p != ',') return 0;
        p++;
    }
}

int main(int argc, char **argv) {
    if (argc < 2) return 1;
    const char *jar_path = argv[1];

    const char *no_fast = getenv("LLM_CONTEXT_NO_FAST_PATH");
    if (no_fast && strcmp(no_fast, "1") == 0) {
        fallback_java(argc, argv);
    }

    size_t mode_len = 0;
    const char *mode = trimmed_bounds(getenv("LLM_CONTEXT_MODE"), &mode_len);
    if (mode && equals_ci_n(mode, mode_len, "local")) {
        fallback_java(argc, argv);
    }

    if (!is_fast_path_allowed(argc, argv)) {
        fallback_java(argc, argv);
    }

    char *runtime_dir = resolve_runtime_dir();
    if (!runtime_dir) fallback_java(argc, argv);

    strbuf_t desc_path = {0};
    if (!sb_append_s(&desc_path, runtime_dir) || !sb_append_s(&desc_path, "/service.edn")) {
        free(runtime_dir);
        sb_free(&desc_path);
        fallback_java(argc, argv);
    }
    free(runtime_dir);

    char *text = read_file_text(desc_path.data, NULL);
    sb_free(&desc_path);
    if (!text) fallback_java(argc, argv);

    long long pv = 0, started_at = 0, pid = 0, remote_jar_mtime = 0;
    int has_jar_mtime = extract_long(text, ":jar-mtime", &remote_jar_mtime);
    if (!has_unix_transport(text) ||
        !extract_long(text, ":protocol-version", &pv) ||
        !extract_long(text, ":started-at", &started_at) ||
        !extract_long(text, ":pid", &pid) ||
        pv != 2 || pid <= 0) {
        free(text);
        fallback_java(argc, argv);
    }

    char *token = extract_edn_string(text, ":token", NULL);
    char *sock_path = extract_edn_string(text, ":socket-path", NULL);
    if (!sock_path) sock_path = extract_edn_string(text, ":socket", NULL);
    if (!token || !sock_path) {
        free(token);
        free(sock_path);
        free(text);
        fallback_java(argc, argv);
    }

    struct stat st;
    if (stat(jar_path, &st) != 0) {
        free(token);
        free(sock_path);
        free(text);
        fallback_java(argc, argv);
    }
#if defined(__APPLE__)
    long long jar_mtime_ms = (long long)st.st_mtimespec.tv_sec * 1000LL +
                             (long long)(st.st_mtimespec.tv_nsec / 1000000LL);
#else
    long long jar_mtime_ms = (long long)st.st_mtim.tv_sec * 1000LL +
                             (long long)(st.st_mtim.tv_nsec / 1000000LL);
#endif
    if ((has_jar_mtime && jar_mtime_ms != remote_jar_mtime) || jar_mtime_ms > started_at) {
        free(token);
        free(sock_path);
        free(text);
        fallback_java(argc, argv);
    }

    size_t data_env_len = 0;
    const char *data_env = trimmed_bounds(getenv("LLM_CONTEXT_DATA_DIR"), &data_env_len);
    if (data_env) {
        size_t dd_len = 0;
        char *desc_data = extract_edn_string(text, ":data-dir", &dd_len);
        char *norm_env = normalize_abs_path(data_env, data_env_len);
        char *norm_desc = desc_data ? normalize_abs_path(desc_data, dd_len) : NULL;
        int match = (norm_env && norm_desc && strcmp(norm_env, norm_desc) == 0);
        free(desc_data);
        free(norm_env);
        free(norm_desc);
        if (!match) {
            free(token);
            free(sock_path);
            free(text);
            fallback_java(argc, argv);
        }
    }
    free(text);

    if (kill((pid_t)pid, 0) != 0 && errno != EPERM) {
        free(token);
        free(sock_path);
        fallback_java(argc, argv);
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    if (strlen(sock_path) >= sizeof(addr.sun_path)) {
        free(token);
        free(sock_path);
        fallback_java(argc, argv);
    }
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path, sock_path, strlen(sock_path) + 1);
    free(sock_path);

    char *cwd = get_cwd_alloc();
    if (!cwd) {
        free(token);
        fallback_java(argc, argv);
    }

    strbuf_t payload = {0};
    int built = sb_append_s(&payload, "{:op :cli-fast :protocol-version 2 :token ") &&
                sb_append_edn_string(&payload, token) &&
                sb_append_s(&payload, " :cwd ") &&
                sb_append_edn_string(&payload, cwd) &&
                sb_append_s(&payload, " :args [");
    free(token);
    free(cwd);
    for (int i = 2; built && i < argc; i++) {
        if (i > 2) built = sb_append_c(&payload, ' ');
        if (built) built = sb_append_edn_string(&payload, argv[i]);
    }
    if (built) built = sb_append_s(&payload, "]}\n");
    if (!built) {
        sb_free(&payload);
        fallback_java(argc, argv);
    }

    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        sb_free(&payload);
        fallback_java(argc, argv);
    }

    struct timeval tv;
    tv.tv_sec = FAST_TIMEOUT_MS / 1000;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(fd);
        sb_free(&payload);
        fallback_java(argc, argv);
    }

    long long deadline = monotonic_ms() + FAST_TIMEOUT_MS;
    size_t sent = 0;
    while (sent < payload.len) {
        ssize_t w = send(fd, payload.data + sent, payload.len - sent, 0);
        if (w < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK || errno == ETIMEDOUT) {
                close(fd);
                sb_free(&payload);
                fprintf(stderr, "Global daemon request timed out after %d ms\n", FAST_TIMEOUT_MS);
                fflush(stderr);
                return 1;
            }
            close(fd);
            sb_free(&payload);
            fallback_java(argc, argv);
        }
        sent += (size_t)w;
    }
    sb_free(&payload);

    strbuf_t resp_buf = {0};
    char chunk[65536];
    for (;;) {
        long long rem = deadline - monotonic_ms();
        if (rem <= 0) {
            close(fd);
            sb_free(&resp_buf);
            fprintf(stderr, "Global daemon request timed out after %d ms\n", FAST_TIMEOUT_MS);
            fflush(stderr);
            return 1;
        }
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = POLLIN;
        pfd.revents = 0;
        int pr = poll(&pfd, 1, (int)rem);
        if (pr == 0) {
            close(fd);
            sb_free(&resp_buf);
            fprintf(stderr, "Global daemon request timed out after %d ms\n", FAST_TIMEOUT_MS);
            fflush(stderr);
            return 1;
        }
        if (pr < 0) {
            if (errno == EINTR) continue;
            close(fd);
            sb_free(&resp_buf);
            fallback_java(argc, argv);
        }
        ssize_t n = recv(fd, chunk, sizeof(chunk), 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK || errno == ETIMEDOUT) {
                close(fd);
                sb_free(&resp_buf);
                fprintf(stderr, "Global daemon request timed out after %d ms\n", FAST_TIMEOUT_MS);
                fflush(stderr);
                return 1;
            }
            close(fd);
            sb_free(&resp_buf);
            fallback_java(argc, argv);
        }
        if (n == 0) break;
        char *nl = memchr(chunk, '\n', (size_t)n);
        if (nl) {
            if (!sb_append_n(&resp_buf, chunk, (size_t)(nl - chunk))) {
                close(fd);
                sb_free(&resp_buf);
                fallback_java(argc, argv);
            }
            break;
        }
        if (!sb_append_n(&resp_buf, chunk, (size_t)n)) {
            close(fd);
            sb_free(&resp_buf);
            fallback_java(argc, argv);
        }
    }
    close(fd);

    if (!resp_buf.data) fallback_java(argc, argv);

    cli_fast_resp_t resp;
    if (!parse_cli_fast_response(resp_buf.data, &resp) ||
        resp.fallback || !resp.has_exit_code) {
        resp_free(&resp);
        sb_free(&resp_buf);
        fallback_java(argc, argv);
    }
    sb_free(&resp_buf);

    if (resp.stdout_str && resp.stdout_len > 0) {
        fwrite(resp.stdout_str, 1, resp.stdout_len, stdout);
        fflush(stdout);
    }
    if (resp.stderr_str && resp.stderr_len > 0) {
        fwrite(resp.stderr_str, 1, resp.stderr_len, stderr);
        fflush(stderr);
    } else if (resp.error_str) {
        if (resp.error_len > 0) {
            fwrite(resp.error_str, 1, resp.error_len, stderr);
        }
        fputc('\n', stderr);
        fflush(stderr);
    }

    int code = resp.exit_code;
    resp_free(&resp);
    return code;
}
