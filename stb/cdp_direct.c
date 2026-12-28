/* cdp_direct: TCP -> Android WebView abstract DevTools Unix socket forwarder.
 * Runs root on Mi 17; resolves @webview_devtools_remote_<pid> per connection
 * from /proc/net/unix + /proc/<pid>/cmdline so WebView PID changes are handled
 * without ADB. Also exposes control HTTP endpoints (/__ctl/...) for
 * foreground/launch, replacing `adb shell dumpsys` / `am start`.
 *
 * Build: aarch64-linux-gnu-gcc -static -O2 -o cdp_direct cdp_direct.c
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define PORT 9239
#define PKG "com.fajar.catur"
#define LOG "/data/local/tmp/cdp_direct.log"

static void logline(const char *fmt, ...) {
    va_list ap;
    const char *path = getenv("CDP_DIRECT_LOG");
    if (!path || !*path) path = LOG;
    FILE *f = fopen(path, "a");
    if (!f) return;
    time_t t = time(NULL);
    struct tm tm;
    localtime_r(&t, &tm);
    fprintf(f, "%02d:%02d:%02d ", tm.tm_hour, tm.tm_min, tm.tm_sec);
    va_start(ap, fmt);
    vfprintf(f, fmt, ap);
    va_end(ap);
    fputc('\n', f);
    fclose(f);
}

static int cmdline_has_pkg(const char *pid) {
    char path[64], buf[4096];
    snprintf(path, sizeof path, "/proc/%s/cmdline", pid);
    int fd = open(path, O_RDONLY);
    if (fd < 0) return 0;
    ssize_t n = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (n <= 0) return 0;
    buf[n] = 0;
    for (ssize_t i = 0; i < n; i++) if (!buf[i]) buf[i] = ' ';
    return strstr(buf, PKG) != NULL;
}

/* Return abstract socket name (without leading @) or NULL. */
static char *find_devtools(void) {
    FILE *f = fopen("/proc/net/unix", "r");
    if (!f) return NULL;
    char line[1024], best[128] = {0};
    int best_pid = -1;
    while (fgets(line, sizeof line, f)) {
        char *at = strstr(line, "@webview_devtools_remote_");
        if (!at) continue;
        char name[128] = {0};
        size_t k = 0;
        for (char *p = at + 1; *p && *p != ' ' && *p != '\n' && k < sizeof(name) - 1; p++)
            name[k++] = *p;
        name[k] = 0;
        char *us = strrchr(name, '_');
        if (!us || !isdigit((unsigned char)us[1])) continue;
        int pid = atoi(us + 1);
        if (cmdline_has_pkg(us + 1)) {
            fclose(f);
            return strdup(name);
        }
        if (pid > best_pid) { best_pid = pid; strcpy(best, name); }
    }
    fclose(f);
    return best[0] ? strdup(best) : NULL;
}

static int unix_connect(const char *name) {
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    a.sun_path[0] = '\0'; /* abstract namespace */
    strncpy(a.sun_path + 1, name, sizeof(a.sun_path) - 2);
    socklen_t len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name));
    if (connect(fd, (struct sockaddr *)&a, len) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void http_reply(int fd, int code, const char *body) {
    char head[256];
    snprintf(head, sizeof head,
             "HTTP/1.1 %d %s\r\nContent-Type: text/plain\r\nContent-Length: %zu\r\n"
             "Connection: close\r\n\r\n",
             code, code == 200 ? "OK" : "Not Found", strlen(body));
    (void)write(fd, head, strlen(head));
    (void)write(fd, body, strlen(body));
}

static char *run_cmd(const char *cmd) {
    FILE *p = popen(cmd, "r");
    if (!p) return NULL;
    static char out[4096];
    size_t n = fread(out, 1, sizeof out - 1, p);
    out[n] = 0;
    pclose(p);
    return out;
}

static int handle_ctl(int fd, const char *path) {
    if (!strncmp(path, "/__ctl/fg", 9)) {
        char *o = run_cmd("dumpsys window | grep mCurrentFocus");
        if (!o) return http_reply(fd, 500, "err"), 1;
        char *m = strstr(o, "u0 ");
        if (!m) return http_reply(fd, 200, "unknown"), 1;
        m += 3;
        size_t k = 0;
        while (m[k] && m[k] != '/' && m[k] != ' ' && m[k] != '\n' && k < 200) k++;
        char pkg[201];
        memcpy(pkg, m, k); pkg[k] = 0;
        return http_reply(fd, 200, pkg), 1;
    }
    if (!strncmp(path, "/__ctl/act_count", 16)) {
        char *o = run_cmd("dumpsys activity activities | grep -o "
                          "'ActivityRecord{[0-9]* u0 " PKG "/' | sort -u | wc -l");
        if (!o) return http_reply(fd, 500, "err"), 1;
        char buf[32];
        snprintf(buf, sizeof buf, "%d", atoi(o));
        return http_reply(fd, 200, buf), 1;
    }
    if (!strncmp(path, "/__ctl/launch", 13)) {
        const char *q = strchr(path, '?');
        int n = 0;
        if (q && strstr(q, "act=")) n = atoi(strstr(q, "act=") + 4);
        char cmd[512];
        if (q && strstr(q, "force=1")) {
            snprintf(cmd, sizeof cmd,
                     "am force-stop " PKG "; sleep 0.6; "
                     "am start --windowingMode 1 -n " PKG "/.MainActivity");
        } else if (n > 1) {
            snprintf(cmd, sizeof cmd,
                     "am force-stop " PKG "; sleep 0.6; "
                     "am start --windowingMode 1 -n " PKG "/.MainActivity");
        } else if (n == 1) {
            snprintf(cmd, sizeof cmd,
                     "am start --windowingMode 1 -f 0x00020000 -n " PKG "/.MainActivity");
        } else {
            snprintf(cmd, sizeof cmd,
                     "am start --windowingMode 1 -n " PKG "/.MainActivity");
        }
        logline("launch: %s", cmd);
        run_cmd(cmd);
        return http_reply(fd, 200, "ok"), 1;
    }
    if (!strncmp(path, "/__ctl/ping", 11)) {
        return http_reply(fd, 200, "ok"), 1;
    }
    return 0;
}

static int write_all(int fd, const char *buf, size_t n) {
    size_t off = 0;
    while (off < n) {
        ssize_t w = write(fd, buf + off, n - off);
        if (w < 0 && errno == EINTR) continue;
        if (w <= 0) return -1;
        off += (size_t)w;
    }
    return 0;
}

static void relay(int c, int u, const char *head, size_t hlen) {
    /* Kirim header request ke DevTools SEBELUM poll, kalau tidak poll akan
     * menunggu 30 dtk padahal u belum menerima apa-apa. */
    if (write_all(u, head, hlen) < 0) { close(c); close(u); return; }
    struct pollfd pfd[2];
    int open_c = 1, open_u = 1;
    char buf[16384];
    while (open_c || open_u) {
        pfd[0].fd = c; pfd[0].events = open_c ? POLLIN : 0; pfd[0].revents = 0;
        pfd[1].fd = u; pfd[1].events = open_u ? POLLIN : 0; pfd[1].revents = 0;
        if (poll(pfd, 2, 30000) < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pfd[0].revents & (POLLERR | POLLHUP | POLLNVAL)) {
            shutdown(u, SHUT_WR);
            open_c = 0;
        }
        if (pfd[1].revents & (POLLERR | POLLHUP | POLLNVAL)) {
            shutdown(c, SHUT_WR);
            open_u = 0;
        }
        if (open_c && (pfd[0].revents & POLLIN)) {
            ssize_t n = read(c, buf, sizeof buf);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) { shutdown(u, SHUT_WR); open_c = 0; }
            else if (write_all(u, buf, (size_t)n) < 0) { open_u = 0; open_c = 0; }
        }
        if (open_u && (pfd[1].revents & POLLIN)) {
            ssize_t n = read(u, buf, sizeof buf);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) { shutdown(c, SHUT_WR); open_u = 0; }
            else if (write_all(c, buf, (size_t)n) < 0) { open_c = 0; open_u = 0; }
        }
        if (!open_c && !open_u) break;
    }
    close(c); close(u);
}

static void serve_client(int c) {
    char head[8192];
    size_t hlen = 0;
    while (hlen < sizeof head - 1) {
        ssize_t n = recv(c, head + hlen, sizeof head - 1 - hlen, 0);
        if (n <= 0) { close(c); return; }
        hlen += n;
        head[hlen] = 0;
        if (strstr(head, "\r\n\r\n")) break;
    }
    head[hlen] = 0;
    char *nl = strstr(head, "\r\n");
    if (!nl) { close(c); return; }
    char method[16] = {0}, path[1024] = {0};
    sscanf(head, "%15s %1023s", method, path);
    if (!strncmp(path, "/__ctl/", 7)) {
        handle_ctl(c, path);
        close(c);
        return;
    }
    char *sock = find_devtools();
    if (!sock) {
        logline("no devtools socket");
        http_reply(c, 503, "no webview devtools socket");
        close(c);
        return;
    }
    int u = unix_connect(sock);
    if (u < 0) {
        logline("connect %s failed: %s", sock, strerror(errno));
        free(sock);
        http_reply(c, 502, "devtools connect failed");
        close(c);
        return;
    }
    logline("%s %s -> %s", method, path, sock);
    free(sock);
    relay(c, u, head, hlen);
}

int main(void) {
    signal(SIGCHLD, SIG_IGN);
    signal(SIGPIPE, SIG_IGN);
    int s = socket(AF_INET, SOCK_STREAM, 0);
    int yes = 1;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof yes);
    struct sockaddr_in a;
    memset(&a, 0, sizeof a);
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_ANY);
    a.sin_port = htons(PORT);
    if (bind(s, (struct sockaddr *)&a, sizeof a) < 0) {
        logline("bind failed: %s", strerror(errno));
        return 1;
    }
    listen(s, 32);
    logline("listening on 0.0.0.0:%d", PORT);
    for (;;) {
        int c = accept(s, NULL, NULL);
        if (c < 0) { if (errno == EINTR) continue; break; }
        pid_t pid = fork();
        if (pid == 0) {
            close(s);
            serve_client(c);
            _exit(0);
        }
        close(c);
    }
    return 0;
}
