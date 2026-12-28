/*
 * appguardd — AppGuard 的极简 shell 身份守护进程。
 *
 * 设计目标：
 *   - 通过 `adb shell sh /data/local/tmp/appguardd.sh` 以 shell (uid 2000) 身份启动，
 *     拥有执行 `pm disable-user` / `pm enable` / `dumpsys` / `ps` / `appops` 的能力。
 *   - 监听回环 TCP 127.0.0.1:39345（Android 14 SELinux 禁止 shell 在 /data/local/tmp 下
 *     bind Unix domain socket），并通过共享随机 token 进行恒定时间鉴权。
 *   - 不依赖任何 Android framework，仅使用 bionic libc，体积小、内存低、不易被 LMK 回收。
 *
 * 启动参数：
 *   --foreground         不 daemonize，保留 stderr 输出（调试用）
 *   --port <port>        监听端口（默认 39345）
 *   --token <hex>        直接传入鉴权 token
 *   --token-file <path>  从文件读取鉴权 token（推荐，避免出现在进程参数中）
 *   --allow-no-auth      显式允许无鉴权启动（仅限本地调试）
 *
 * 通信协议（逐行文本，按 '\n' 分隔）：
 *   App -> daemon:  AUTH <token> CMD <base64(命令文本)>\n
 *                   AUTH <token> PING\n
 *   daemon -> App:  OK <base64(stdout+stderr)>\n     （命令退出码 0）
 *   daemon -> App:  ERR <base64(错误信息)>\n          （鉴权失败、退出码非 0 或执行失败）
 */

#define _GNU_SOURCE

#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

#define DEFAULT_LISTEN_PORT 39345

/* 协议安全上限 */
#define MAX_REQUEST_BYTES  (1024 * 1024)      /* 单条请求最大 1 MiB */
#define MAX_OUTPUT_BYTES   (4 * 1024 * 1024)  /* 单条命令输出最大 4 MiB */
#define MAX_TOKEN_LEN      256
#define CLIENT_TIMEOUT_SEC 15

static volatile sig_atomic_t g_running = 1;
static char g_token[MAX_TOKEN_LEN + 1];
static size_t g_token_len = 0;
static int g_require_auth = 1;

static void on_signal(int sig) {
    (void)sig;
    g_running = 0;
}

/* ---------- 动态字节缓冲 ---------- */

typedef struct {
    unsigned char *data;
    size_t len;
    size_t cap;
} dynbuf_t;

static void buf_init(dynbuf_t *b) {
    b->data = NULL;
    b->len = 0;
    b->cap = 0;
}

static void buf_free(dynbuf_t *b) {
    free(b->data);
    b->data = NULL;
    b->len = 0;
    b->cap = 0;
}

static int buf_reserve(dynbuf_t *b, size_t extra) {
    if (extra > SIZE_MAX - b->len - 1) return -1;
    size_t need = b->len + extra + 1;
    if (need <= b->cap) return 0;
    size_t new_cap = b->cap == 0 ? 4096 : b->cap;
    while (new_cap < need) {
        if (new_cap > SIZE_MAX / 2) {
            new_cap = need;
            break;
        }
        new_cap *= 2;
    }
    unsigned char *p = (unsigned char *)realloc(b->data, new_cap);
    if (!p) return -1;
    b->data = p;
    b->cap = new_cap;
    return 0;
}

static int buf_append(dynbuf_t *b, const void *src, size_t n) {
    if (n == 0) return 0;
    if (buf_reserve(b, n) != 0) return -1;
    memcpy(b->data + b->len, src, n);
    b->len += n;
    b->data[b->len] = '\0';
    return 0;
}

/* ---------- Base64 ---------- */

static size_t b64_encode(const unsigned char *in, size_t len, char *out) {
    static const char tbl[] =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    size_t i = 0, o = 0;
    while (i + 2 < len) {
        unsigned int v = ((unsigned int)in[i] << 16) |
                         ((unsigned int)in[i + 1] << 8) |
                         (unsigned int)in[i + 2];
        out[o++] = tbl[(v >> 18) & 0x3f];
        out[o++] = tbl[(v >> 12) & 0x3f];
        out[o++] = tbl[(v >> 6) & 0x3f];
        out[o++] = tbl[v & 0x3f];
        i += 3;
    }
    if (i < len) {
        unsigned int v = (unsigned int)in[i] << 16;
        if (i + 1 < len) v |= (unsigned int)in[i + 1] << 8;
        out[o++] = tbl[(v >> 18) & 0x3f];
        out[o++] = tbl[(v >> 12) & 0x3f];
        out[o++] = (i + 1 < len) ? tbl[(v >> 6) & 0x3f] : '=';
        out[o++] = '=';
    }
    out[o] = '\0';
    return o;
}

static ssize_t b64_decode(const char *in, size_t len, unsigned char *out, size_t out_cap) {
    static signed char rev[256];
    static int rev_ready = 0;
    if (!rev_ready) {
        memset(rev, -1, sizeof(rev));
        const char *tbl =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        for (int i = 0; i < 64; i++) rev[(unsigned char)tbl[i]] = (signed char)i;
        rev_ready = 1;
    }
    size_t o = 0;
    unsigned int buf = 0;
    int bits = 0;
    for (size_t i = 0; i < len; i++) {
        char c = in[i];
        if (c == '=') break;
        if (c == '\r' || c == '\n' || c == ' ' || c == '\t') continue;
        int v = rev[(unsigned char)c];
        if (v < 0) return -1;
        buf = (buf << 6) | (unsigned int)v;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            if (o + 1 >= out_cap) return -1;
            out[o++] = (unsigned char)((buf >> bits) & 0xff);
        }
    }
    out[o] = '\0';
    return (ssize_t)o;
}

/* ---------- 恒定时间字符串比较 ---------- */

static int ct_equal(const char *a, size_t alen, const char *b, size_t blen) {
    unsigned char diff = (unsigned char)(alen != blen);
    size_t n = alen < blen ? alen : blen;
    for (size_t i = 0; i < n; i++) {
        diff |= (unsigned char)(a[i] ^ b[i]);
    }
    return diff == 0;
}

/* ---------- 网络 I/O ---------- */

static int write_all(int fd, const void *buf, size_t len) {
    const unsigned char *p = (const unsigned char *)buf;
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = write(fd, p + sent, len - sent);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        sent += (size_t)n;
    }
    return 0;
}

/* 读取一行（不含 '\n'），使用栈缓冲按块读取并支持动态扩容。返回 1=成功，0=EOF，-1=错误/超长 */
static int read_line_dyn(int fd, dynbuf_t *out, size_t max_bytes) {
    buf_init(out);
    char chunk[1024];
    for (;;) {
        ssize_t n = read(fd, chunk, sizeof(chunk));
        if (n < 0) {
            if (errno == EINTR) continue;
            buf_free(out);
            return -1;
        }
        if (n == 0) {
            if (out->len == 0) {
                buf_free(out);
                return 0;
            }
            return 1;
        }
        char *nl = (char *)memchr(chunk, '\n', (size_t)n);
        size_t take = nl ? (size_t)(nl - chunk) : (size_t)n;
        if (out->len + take > max_bytes) {
            buf_free(out);
            return -1;
        }
        if (buf_append(out, chunk, take) != 0) {
            buf_free(out);
            return -1;
        }
        if (nl) {
            if (out->len > 0 && out->data[out->len - 1] == '\r') {
                out->data[--out->len] = '\0';
            }
            return 1;
        }
    }
}

static void send_response(int fd, const char *prefix, const unsigned char *payload, size_t len) {
    size_t b64_cap = 4 * ((len + 2) / 3) + 1;
    char *b64 = (char *)malloc(b64_cap);
    if (!b64) return;
    size_t b64_len = b64_encode(payload, len, b64);
    size_t plen = strlen(prefix);
    (void)write_all(fd, prefix, plen);
    (void)write_all(fd, " ", 1);
    (void)write_all(fd, b64, b64_len);
    (void)write_all(fd, "\n", 1);
    free(b64);
}

static void send_err_text(int fd, const char *msg) {
    send_response(fd, "ERR", (const unsigned char *)msg, strlen(msg));
}

/* ---------- 命令执行（fork + pipe + execv，同时捕获 stdout/stderr） ---------- */

static int run_command(const char *cmd, dynbuf_t *out, int *truncated) {
    buf_init(out);
    if (truncated) *truncated = 0;

    int pfd[2];
    if (pipe(pfd) != 0) {
        char err[128];
        int n = snprintf(err, sizeof(err), "pipe failed: %s", strerror(errno));
        if (n > 0) (void)buf_append(out, err, (size_t)n);
        return -1;
    }

    pid_t pid = fork();
    if (pid < 0) {
        close(pfd[0]);
        close(pfd[1]);
        char err[128];
        int n = snprintf(err, sizeof(err), "fork failed: %s", strerror(errno));
        if (n > 0) (void)buf_append(out, err, (size_t)n);
        return -1;
    }

    if (pid == 0) {
        /* 子进程：stdout/stderr 重定向到管道写端 */
        close(pfd[0]);
        dup2(pfd[1], STDOUT_FILENO);
        dup2(pfd[1], STDERR_FILENO);
        if (pfd[1] > STDERR_FILENO) close(pfd[1]);

        int devnull = open("/dev/null", O_RDONLY);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            if (devnull > STDERR_FILENO) close(devnull);
        }

        char *const argv[] = {"sh", "-c", (char *)cmd, NULL};
        execv("/system/bin/sh", argv);
        _exit(127);
    }

    close(pfd[1]);
    unsigned char chunk[8192];
    for (;;) {
        ssize_t n = read(pfd[0], chunk, sizeof(chunk));
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (n == 0) break;
        if (out->len < MAX_OUTPUT_BYTES) {
            size_t avail = MAX_OUTPUT_BYTES - out->len;
            size_t take = (size_t)n <= avail ? (size_t)n : avail;
            if (buf_append(out, chunk, take) != 0) break;
            if ((size_t)n > avail && truncated) *truncated = 1;
        } else {
            if (truncated) *truncated = 1;
        }
    }
    close(pfd[0]);

    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return -1;
    }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    return -1;
}

/* ---------- 客户端处理 ---------- */

static void handle_client(int fd) {
    struct timeval tv;
    tv.tv_sec = CLIENT_TIMEOUT_SEC;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    dynbuf_t req;
    int r = read_line_dyn(fd, &req, MAX_REQUEST_BYTES);
    if (r <= 0) return;

    const char *p = (const char *)req.data;

    /* 解析并校验 AUTH <token> */
    if (strncmp(p, "AUTH ", 5) == 0) {
        p += 5;
        const char *sp = strchr(p, ' ');
        if (!sp) {
            buf_free(&req);
            send_err_text(fd, "invalid auth header");
            return;
        }
        size_t tlen = (size_t)(sp - p);
        if (g_require_auth && !ct_equal(p, tlen, g_token, g_token_len)) {
            buf_free(&req);
            send_err_text(fd, "unauthorized");
            return;
        }
        p = sp + 1;
    } else if (g_require_auth) {
        buf_free(&req);
        send_err_text(fd, "unauthorized");
        return;
    }

    if (strcmp(p, "PING") == 0) {
        buf_free(&req);
        const char *pong = "pong";
        send_response(fd, "OK", (const unsigned char *)pong, strlen(pong));
        return;
    }

    if (strncmp(p, "CMD ", 4) != 0) {
        buf_free(&req);
        send_err_text(fd, "invalid protocol");
        return;
    }

    const char *b64 = p + 4;
    size_t b64_len = strlen(b64);
    size_t cmd_cap = b64_len + 1;
    unsigned char *cmd = (unsigned char *)malloc(cmd_cap);
    if (!cmd) {
        buf_free(&req);
        send_err_text(fd, "oom");
        return;
    }
    ssize_t clen = b64_decode(b64, b64_len, cmd, cmd_cap);
    buf_free(&req);
    if (clen < 0) {
        free(cmd);
        send_err_text(fd, "base64 decode error");
        return;
    }

    dynbuf_t out;
    int truncated = 0;
    int code = run_command((const char *)cmd, &out, &truncated);
    free(cmd);

    if (code == 0) {
        send_response(fd, "OK", out.data ? out.data : (const unsigned char *)"", out.len);
    } else {
        if (out.len == 0) {
            char msg[64];
            int n = snprintf(msg, sizeof(msg), "exit code %d", code);
            if (n > 0) send_response(fd, "ERR", (const unsigned char *)msg, (size_t)n);
            else send_err_text(fd, "command failed");
        } else {
            send_response(fd, "ERR", out.data, out.len);
        }
    }
    (void)truncated;
    buf_free(&out);
}

/* ---------- Token 加载 ---------- */

static int load_token_from_file(const char *path) {
    FILE *fp = fopen(path, "r");
    if (!fp) {
        fprintf(stderr, "appguardd: 无法打开 token 文件 %s: %s\n", path, strerror(errno));
        return -1;
    }
    char buf[MAX_TOKEN_LEN + 16];
    if (!fgets(buf, sizeof(buf), fp)) {
        fclose(fp);
        fprintf(stderr, "appguardd: token 文件为空: %s\n", path);
        return -1;
    }
    fclose(fp);

    size_t len = strlen(buf);
    while (len > 0 && isspace((unsigned char)buf[len - 1])) {
        buf[--len] = '\0';
    }
    if (len < 16 || len > MAX_TOKEN_LEN) {
        fprintf(stderr, "appguardd: token 长度非法 (%zu)\n", len);
        return -1;
    }
    memcpy(g_token, buf, len + 1);
    g_token_len = len;
    return 0;
}

static void daemonize(void) {
    pid_t pid = fork();
    if (pid < 0) _exit(1);
    if (pid > 0) _exit(0);
    setsid();
    signal(SIGHUP, SIG_IGN);

    /* 关闭标准输入输出，避免 adb shell 等待管道 EOF 而卡住 */
    int devnull = open("/dev/null", O_RDWR);
    if (devnull >= 0) {
        dup2(devnull, STDIN_FILENO);
        dup2(devnull, STDOUT_FILENO);
        dup2(devnull, STDERR_FILENO);
        if (devnull > STDERR_FILENO) close(devnull);
    }
}

int main(int argc, char **argv) {
    int foreground = 0;
    int port = DEFAULT_LISTEN_PORT;
    const char *token_arg = NULL;
    const char *token_file = NULL;
    int allow_no_auth = 0;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--foreground") == 0) {
            foreground = 1;
        } else if (strcmp(argv[i], "--allow-no-auth") == 0) {
            allow_no_auth = 1;
        } else if (strcmp(argv[i], "--port") == 0 && i + 1 < argc) {
            port = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--token") == 0 && i + 1 < argc) {
            token_arg = argv[++i];
        } else if (strcmp(argv[i], "--token-file") == 0 && i + 1 < argc) {
            token_file = argv[++i];
        }
    }

    if (port <= 0 || port > 65535) {
        fprintf(stderr, "appguardd: 端口非法: %d\n", port);
        return 1;
    }

    if (token_file) {
        if (load_token_from_file(token_file) != 0) return 1;
    } else if (token_arg) {
        size_t len = strlen(token_arg);
        if (len < 16 || len > MAX_TOKEN_LEN) {
            fprintf(stderr, "appguardd: token 长度非法 (%zu)\n", len);
            return 1;
        }
        memcpy(g_token, token_arg, len + 1);
        g_token_len = len;
    } else {
        const char *env_tok = getenv("APPGUARD_TOKEN");
        if (env_tok && env_tok[0] != '\0') {
            size_t len = strlen(env_tok);
            if (len < 16 || len > MAX_TOKEN_LEN) {
                fprintf(stderr, "appguardd: APPGUARD_TOKEN 长度非法 (%zu)\n", len);
                return 1;
            }
            memcpy(g_token, env_tok, len + 1);
            g_token_len = len;
        } else if (allow_no_auth) {
            g_require_auth = 0;
            fprintf(stderr, "appguardd: 警告：当前以 --allow-no-auth 无鉴权模式运行！\n");
        } else {
            fprintf(stderr, "appguardd: 缺少鉴权 token，请通过 --token-file / --token 提供\n");
            return 1;
        }
    }

    /* 关键：忽略 SIGPIPE，防止客户端提前断开时 write() 杀死守护进程 */
    signal(SIGPIPE, SIG_IGN);
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);

    /*
     * 先完成 bind/listen，再后台化。
     *
     * ADB 启动命令会等待 daemonize() 的父进程退出。若在 bind() 前后台化，
     * 父进程会报告启动成功，而子进程随后可能因旧实例仍占用端口而静默退出；
     * App 于是连到旧 token 的实例并收到 unauthorized。先占住端口后再 fork，
     * 电脑 adb 与应用内无线 ADB 都能直接得到真实的启动失败信息。
     */
    int srv = socket(AF_INET, SOCK_STREAM, 0);
    if (srv < 0) {
        fprintf(stderr, "appguardd: socket() 失败: %s\n", strerror(errno));
        return 1;
    }

    int one = 1;
    setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons((uint16_t)port);

    if (bind(srv, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        fprintf(stderr, "appguardd: bind(127.0.0.1:%d) 失败: %s\n", port, strerror(errno));
        close(srv);
        return 1;
    }
    if (listen(srv, 16) < 0) {
        fprintf(stderr, "appguardd: listen() 失败: %s\n", strerror(errno));
        close(srv);
        return 1;
    }
    if (!foreground) {
        daemonize();
    }
    if (foreground) {
        fprintf(stderr, "appguardd: 已监听 127.0.0.1:%d (auth=%s)\n",
                port, g_require_auth ? "on" : "off");
    }

    while (g_running) {
        int cli = accept(srv, NULL, NULL);
        if (cli < 0) {
            if (errno == EINTR) continue;
            break;
        }
        handle_client(cli);
        close(cli);
    }

    close(srv);
    return 0;
}
