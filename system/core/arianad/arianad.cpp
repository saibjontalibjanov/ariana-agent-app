/*
 * Copyright (C) 2024 Ariana OS Project
 *
 * arianad.cpp — Privileged native daemon for Ariana OS.
 *
 * Runs as a system service started from init.rc.  Listens on a Unix-domain
 * socket for JSON commands from ArianaLauncher, dispatches input injection,
 * intent launches, shell helpers and system-setting mutations.
 *
 * Build target: Android 6.0 (API 23), bionic libc, C++11.
 */

#include "include/arianad.h"

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <csignal>
#include <unistd.h>
#include <fcntl.h>
#include <grp.h>
#include <sys/epoll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <sys/time.h>
#include <linux/input.h>

#include <android/log.h>

/* ── Logging macros ─────────────────────────────────────────────────── */
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO,  ARIANAD_LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, ARIANAD_LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN,  ARIANAD_LOG_TAG, __VA_ARGS__)
#define ALOGD(...) __android_log_print(ANDROID_LOG_DEBUG, ARIANAD_LOG_TAG, __VA_ARGS__)

/* ── Globals ────────────────────────────────────────────────────────── */
static volatile sig_atomic_t g_running = 1;
static int g_server_fd  = -1;
static int g_epoll_fd   = -1;
static int g_input_fd   = -1;

/* ═══════════════════════════════════════════════════════════════════════
   Signal handling
   ═══════════════════════════════════════════════════════════════════════ */

static void signal_handler(int sig) {
    ALOGI("Caught signal %d, shutting down", sig);
    g_running = 0;
}

static void install_signal_handlers() {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = signal_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;
    sigaction(SIGTERM, &sa, nullptr);
    sigaction(SIGINT,  &sa, nullptr);

    signal(SIGPIPE, SIG_IGN);
}

/* ═══════════════════════════════════════════════════════════════════════
   Lightweight JSON parser
   Handles flat objects: {"key":"value", "key2":"value2"}
   Also extracts a nested object by key for the "params" field.
   No allocations — writes into caller-supplied JsonObject.
   ═══════════════════════════════════════════════════════════════════════ */

static void skip_ws(const char*& p) {
    while (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r') ++p;
}

static bool parse_string(const char*& p, char* out, size_t max) {
    if (*p != '"') return false;
    ++p;
    size_t i = 0;
    while (*p && *p != '"' && i < max - 1) {
        if (*p == '\\' && *(p + 1)) {
            ++p;
            switch (*p) {
                case '"':  out[i++] = '"';  break;
                case '\\': out[i++] = '\\'; break;
                case '/':  out[i++] = '/';  break;
                case 'n':  out[i++] = '\n'; break;
                case 't':  out[i++] = '\t'; break;
                default:   out[i++] = *p;   break;
            }
        } else {
            out[i++] = *p;
        }
        ++p;
    }
    out[i] = '\0';
    if (*p == '"') { ++p; return true; }
    return false;
}

/* Parse a bare value (number, true, false, null) until delimiter */
static bool parse_bare(const char*& p, char* out, size_t max) {
    size_t i = 0;
    while (*p && *p != ',' && *p != '}' && *p != ']'
           && *p != ' ' && *p != '\t' && *p != '\n' && i < max - 1) {
        out[i++] = *p++;
    }
    out[i] = '\0';
    return i > 0;
}

/* Skip over a JSON value (string, number, object, array) */
static void skip_value(const char*& p) {
    skip_ws(p);
    if (*p == '"') {
        ++p;
        while (*p && *p != '"') { if (*p == '\\' && *(p+1)) ++p; ++p; }
        if (*p == '"') ++p;
    } else if (*p == '{') {
        int depth = 1; ++p;
        while (*p && depth > 0) {
            if (*p == '{') ++depth;
            else if (*p == '}') --depth;
            else if (*p == '"') { ++p; while (*p && *p != '"') { if (*p == '\\' && *(p+1)) ++p; ++p; } }
            if (*p) ++p;
        }
    } else if (*p == '[') {
        int depth = 1; ++p;
        while (*p && depth > 0) {
            if (*p == '[') ++depth;
            else if (*p == ']') --depth;
            else if (*p == '"') { ++p; while (*p && *p != '"') { if (*p == '\\' && *(p+1)) ++p; ++p; } }
            if (*p) ++p;
        }
    } else {
        while (*p && *p != ',' && *p != '}' && *p != ']') ++p;
    }
}

/* Extract the raw substring for a nested object value at `key` */
static bool extract_nested_raw(const char* raw, const char* key,
                               const char*& start, const char*& end) {
    const char* p = raw;
    skip_ws(p);
    if (*p != '{') return false;
    ++p;

    while (*p) {
        skip_ws(p);
        if (*p == '}') break;
        if (*p == ',') { ++p; continue; }

        char k[JSON_MAX_KEYLEN];
        if (!parse_string(p, k, sizeof(k))) return false;
        skip_ws(p);
        if (*p != ':') return false;
        ++p;
        skip_ws(p);

        if (strcmp(k, key) == 0 && *p == '{') {
            start = p;
            skip_value(p);
            end = p;
            return true;
        }
        skip_value(p);
    }
    return false;
}

bool json_parse(const char* raw, JsonObject* out) {
    if (!raw || !out) return false;
    out->count = 0;

    const char* p = raw;
    skip_ws(p);
    if (*p != '{') return false;
    ++p;

    while (*p && out->count < JSON_MAX_KEYS) {
        skip_ws(p);
        if (*p == '}') break;
        if (*p == ',') { ++p; continue; }

        char key[JSON_MAX_KEYLEN];
        if (!parse_string(p, key, sizeof(key))) return false;

        skip_ws(p);
        if (*p != ':') return false;
        ++p;
        skip_ws(p);

        char val[JSON_MAX_VALLEN];
        if (*p == '"') {
            if (!parse_string(p, val, sizeof(val))) return false;
        } else if (*p == '{' || *p == '[') {
            /* Store raw nested JSON as the value string */
            const char* vs = p;
            skip_value(p);
            size_t len = (size_t)(p - vs);
            if (len >= JSON_MAX_VALLEN) len = JSON_MAX_VALLEN - 1;
            memcpy(val, vs, len);
            val[len] = '\0';
        } else {
            if (!parse_bare(p, val, sizeof(val))) return false;
        }

        int idx = out->count++;
        strncpy(out->entries[idx].key, key, JSON_MAX_KEYLEN - 1);
        out->entries[idx].key[JSON_MAX_KEYLEN - 1] = '\0';
        strncpy(out->entries[idx].val, val, JSON_MAX_VALLEN - 1);
        out->entries[idx].val[JSON_MAX_VALLEN - 1] = '\0';
    }
    return true;
}

const char* json_get(const JsonObject* obj, const char* key) {
    if (!obj || !key) return nullptr;
    for (int i = 0; i < obj->count; ++i) {
        if (strcmp(obj->entries[i].key, key) == 0) {
            return obj->entries[i].val;
        }
    }
    return nullptr;
}

bool json_parse_nested(const char* raw, const char* key, JsonObject* out) {
    const char* start = nullptr;
    const char* end   = nullptr;
    if (!extract_nested_raw(raw, key, start, end)) return false;
    /* start..end is the raw {...} substring */
    char buf[ARIANAD_RECV_BUF];
    size_t len = (size_t)(end - start);
    if (len >= sizeof(buf)) return false;
    memcpy(buf, start, len);
    buf[len] = '\0';
    return json_parse(buf, out);
}

/* ═══════════════════════════════════════════════════════════════════════
   IPC response helpers
   ═══════════════════════════════════════════════════════════════════════ */

void send_ok(int fd, const char* result_json) {
    char buf[ARIANAD_RECV_BUF];
    int n;
    if (result_json) {
        n = snprintf(buf, sizeof(buf),
                     "{\"status\":\"ok\",\"result\":%s}\n", result_json);
    } else {
        n = snprintf(buf, sizeof(buf), "{\"status\":\"ok\"}\n");
    }
    if (n > 0) {
        /* Best-effort write; non-critical if truncated on a dead socket */
        ssize_t written = 0;
        while (written < n) {
            ssize_t w = write(fd, buf + written, (size_t)(n - written));
            if (w <= 0) break;
            written += w;
        }
    }
}

void send_error(int fd, const char* message) {
    char buf[2048];
    /* Escape double-quotes in message for valid JSON */
    char escaped[1024];
    size_t ei = 0;
    for (size_t i = 0; message[i] && ei < sizeof(escaped) - 2; ++i) {
        if (message[i] == '"' || message[i] == '\\') {
            escaped[ei++] = '\\';
        }
        escaped[ei++] = message[i];
    }
    escaped[ei] = '\0';

    int n = snprintf(buf, sizeof(buf),
                     "{\"status\":\"error\",\"message\":\"%s\"}\n", escaped);
    if (n > 0) {
        ssize_t written = 0;
        while (written < n) {
            ssize_t w = write(fd, buf + written, (size_t)(n - written));
            if (w <= 0) break;
            written += w;
        }
    }
}

/* ═══════════════════════════════════════════════════════════════════════
   Command resolution
   ═══════════════════════════════════════════════════════════════════════ */

ArianaCmd resolve_cmd(const char* name) {
    if (!name) return CMD_UNKNOWN;
    if (strcmp(name, "ping") == 0)               return CMD_PING;
    if (strcmp(name, "inject_touch") == 0)        return CMD_INJECT_TOUCH;
    if (strcmp(name, "inject_swipe") == 0)        return CMD_INJECT_SWIPE;
    if (strcmp(name, "inject_key") == 0)          return CMD_INJECT_KEY;
    if (strcmp(name, "launch_intent") == 0)       return CMD_LAUNCH_INTENT;
    if (strcmp(name, "execute_shell") == 0)       return CMD_EXECUTE_SHELL;
    if (strcmp(name, "set_system_setting") == 0)  return CMD_SET_SYSTEM_SETTING;
    if (strcmp(name, "get_screen_state") == 0)    return CMD_GET_SCREEN_STATE;
    return CMD_UNKNOWN;
}

/* ═══════════════════════════════════════════════════════════════════════
   Input injection via /dev/input
   ═══════════════════════════════════════════════════════════════════════ */

int open_input_device() {
    int fd = open(ARIANAD_INPUT_DEV, O_WRONLY | O_NONBLOCK);
    if (fd < 0) {
        /* Try common alternatives */
        const char* alternatives[] = {
            "/dev/input/event0",
            "/dev/input/event2",
            "/dev/input/event3",
            nullptr
        };
        for (int i = 0; alternatives[i]; ++i) {
            fd = open(alternatives[i], O_WRONLY | O_NONBLOCK);
            if (fd >= 0) {
                ALOGI("Opened input device: %s", alternatives[i]);
                return fd;
            }
        }
        ALOGE("Failed to open any input device: %s", strerror(errno));
    } else {
        ALOGI("Opened input device: %s", ARIANAD_INPUT_DEV);
    }
    return fd;
}

void write_event(int fd, uint16_t type, uint16_t code, int32_t value) {
    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    gettimeofday(&ev.time, nullptr);
    ev.type  = type;
    ev.code  = code;
    ev.value = value;
    if (write(fd, &ev, sizeof(ev)) != sizeof(ev)) {
        ALOGW("write_event failed: type=%u code=%u value=%d: %s",
              type, code, value, strerror(errno));
    }
}

void inject_tap(int input_fd, int32_t x, int32_t y) {
    /* ABS_MT_TRACKING_ID → slot assignment */
    write_event(input_fd, EV_ABS, ABS_MT_TRACKING_ID, 0);
    write_event(input_fd, EV_ABS, ABS_MT_POSITION_X, x);
    write_event(input_fd, EV_ABS, ABS_MT_POSITION_Y, y);
    write_event(input_fd, EV_ABS, ABS_MT_PRESSURE, 50);
    write_event(input_fd, EV_ABS, ABS_MT_TOUCH_MAJOR, 5);
    write_event(input_fd, EV_KEY, BTN_TOUCH, 1);
    write_event(input_fd, EV_SYN, SYN_REPORT, 0);

    usleep(80000); /* 80 ms hold */

    write_event(input_fd, EV_ABS, ABS_MT_TRACKING_ID, -1);
    write_event(input_fd, EV_KEY, BTN_TOUCH, 0);
    write_event(input_fd, EV_SYN, SYN_REPORT, 0);
}

void inject_swipe(int input_fd, int32_t x1, int32_t y1,
                  int32_t x2, int32_t y2, int duration_ms) {
    int steps = ARIANAD_SWIPE_STEPS;
    int step_us = (duration_ms * 1000) / steps;

    write_event(input_fd, EV_ABS, ABS_MT_TRACKING_ID, 0);
    write_event(input_fd, EV_KEY, BTN_TOUCH, 1);

    for (int i = 0; i <= steps; ++i) {
        int32_t cx = x1 + (x2 - x1) * i / steps;
        int32_t cy = y1 + (y2 - y1) * i / steps;
        write_event(input_fd, EV_ABS, ABS_MT_POSITION_X, cx);
        write_event(input_fd, EV_ABS, ABS_MT_POSITION_Y, cy);
        write_event(input_fd, EV_ABS, ABS_MT_PRESSURE, 50);
        write_event(input_fd, EV_SYN, SYN_REPORT, 0);
        usleep(step_us);
    }

    write_event(input_fd, EV_ABS, ABS_MT_TRACKING_ID, -1);
    write_event(input_fd, EV_KEY, BTN_TOUCH, 0);
    write_event(input_fd, EV_SYN, SYN_REPORT, 0);
}

/* ═══════════════════════════════════════════════════════════════════════
   Shell execution with allowlist
   ═══════════════════════════════════════════════════════════════════════ */

bool is_shell_allowed(const char* cmd) {
    if (!cmd) return false;
    for (int i = 0; SHELL_ALLOWLIST[i] != nullptr; ++i) {
        size_t len = strlen(SHELL_ALLOWLIST[i]);
        if (strncmp(cmd, SHELL_ALLOWLIST[i], len) == 0) {
            char next = cmd[len];
            if (next == '\0' || next == ' ' || next == '\t') {
                return true;
            }
        }
    }
    return false;
}

int run_command(const char* cmd, char* out, size_t out_len) {
    if (!cmd || !out || out_len == 0) return -1;
    out[0] = '\0';

    FILE* fp = popen(cmd, "r");
    if (!fp) return -1;

    size_t total = 0;
    char line[512];
    while (fgets(line, sizeof(line), fp)) {
        size_t ll = strlen(line);
        if (total + ll < out_len - 1) {
            memcpy(out + total, line, ll);
            total += ll;
        }
    }
    out[total] = '\0';
    int status = pclose(fp);
    return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
}

/* ═══════════════════════════════════════════════════════════════════════
   Command handlers
   ═══════════════════════════════════════════════════════════════════════ */

void handle_ping(int fd) {
    send_ok(fd, "{\"pong\":true}");
}

void handle_inject_touch(int fd, const JsonObject* p) {
    const char* sx = json_get(p, "x");
    const char* sy = json_get(p, "y");
    if (!sx || !sy) {
        send_error(fd, "inject_touch requires x and y");
        return;
    }

    int x = atoi(sx);
    int y = atoi(sy);

    if (g_input_fd < 0) {
        g_input_fd = open_input_device();
        if (g_input_fd < 0) {
            send_error(fd, "cannot open input device");
            return;
        }
    }

    inject_tap(g_input_fd, x, y);
    ALOGI("inject_touch: x=%d y=%d", x, y);

    char res[128];
    snprintf(res, sizeof(res), "{\"x\":%d,\"y\":%d}", x, y);
    send_ok(fd, res);
}

void handle_inject_swipe(int fd, const JsonObject* p) {
    const char* sx1 = json_get(p, "x1");
    const char* sy1 = json_get(p, "y1");
    const char* sx2 = json_get(p, "x2");
    const char* sy2 = json_get(p, "y2");
    const char* sd  = json_get(p, "duration_ms");

    if (!sx1 || !sy1 || !sx2 || !sy2) {
        send_error(fd, "inject_swipe requires x1, y1, x2, y2");
        return;
    }

    int x1 = atoi(sx1);
    int y1 = atoi(sy1);
    int x2 = atoi(sx2);
    int y2 = atoi(sy2);
    int dur = sd ? atoi(sd) : 300;

    if (g_input_fd < 0) {
        g_input_fd = open_input_device();
        if (g_input_fd < 0) {
            send_error(fd, "cannot open input device");
            return;
        }
    }

    inject_swipe(g_input_fd, x1, y1, x2, y2, dur);
    ALOGI("inject_swipe: (%d,%d)->(%d,%d) %dms", x1, y1, x2, y2, dur);
    send_ok(fd);
}

void handle_inject_key(int fd, const JsonObject* p) {
    const char* skc = json_get(p, "keycode");
    if (!skc) {
        send_error(fd, "inject_key requires keycode");
        return;
    }

    char cmd[256];
    snprintf(cmd, sizeof(cmd), "input keyevent %d", atoi(skc));

    char out[512];
    int rc = run_command(cmd, out, sizeof(out));
    if (rc != 0) {
        send_error(fd, "keyevent injection failed");
        return;
    }
    ALOGI("inject_key: keycode=%s", skc);
    send_ok(fd);
}

void handle_launch_intent(int fd, const JsonObject* p) {
    const char* pkg    = json_get(p, "package");
    const char* action = json_get(p, "action");
    const char* data   = json_get(p, "data");
    const char* extras = json_get(p, "extras");

    if (!pkg && !action) {
        send_error(fd, "launch_intent requires package or action");
        return;
    }

    char cmd[2048];
    int off = snprintf(cmd, sizeof(cmd), "am start");

    if (action) {
        off += snprintf(cmd + off, sizeof(cmd) - off, " -a '%s'", action);
    }
    if (pkg) {
        off += snprintf(cmd + off, sizeof(cmd) - off, " -n '%s'", pkg);
    }
    if (data) {
        off += snprintf(cmd + off, sizeof(cmd) - off, " -d '%s'", data);
    }
    if (extras) {
        off += snprintf(cmd + off, sizeof(cmd) - off, " %s", extras);
    }

    char out[1024];
    int rc = run_command(cmd, out, sizeof(out));
    ALOGI("launch_intent: %s → rc=%d", cmd, rc);

    if (rc != 0) {
        char msg[1200];
        snprintf(msg, sizeof(msg), "am start failed (rc=%d): %s", rc, out);
        send_error(fd, msg);
        return;
    }
    send_ok(fd);
}

void handle_execute_shell(int fd, const JsonObject* p) {
    const char* cmd = json_get(p, "command");
    if (!cmd) {
        send_error(fd, "execute_shell requires command");
        return;
    }

    if (!is_shell_allowed(cmd)) {
        ALOGW("Blocked disallowed shell command: %s", cmd);
        send_error(fd, "command not in allowlist");
        return;
    }

    char out[ARIANAD_RECV_BUF];
    int rc = run_command(cmd, out, sizeof(out));
    ALOGI("execute_shell: '%s' → rc=%d", cmd, rc);

    /* Escape output for JSON embedding */
    char escaped[ARIANAD_RECV_BUF];
    size_t ei = 0;
    for (size_t i = 0; out[i] && ei < sizeof(escaped) - 6; ++i) {
        switch (out[i]) {
            case '"':  escaped[ei++] = '\\'; escaped[ei++] = '"';  break;
            case '\\': escaped[ei++] = '\\'; escaped[ei++] = '\\'; break;
            case '\n': escaped[ei++] = '\\'; escaped[ei++] = 'n';  break;
            case '\r': escaped[ei++] = '\\'; escaped[ei++] = 'r';  break;
            case '\t': escaped[ei++] = '\\'; escaped[ei++] = 't';  break;
            default:   escaped[ei++] = out[i]; break;
        }
    }
    escaped[ei] = '\0';

    char result[ARIANAD_RECV_BUF];
    snprintf(result, sizeof(result),
             "{\"exit_code\":%d,\"output\":\"%s\"}", rc, escaped);
    send_ok(fd, result);
}

void handle_set_system_setting(int fd, const JsonObject* p) {
    const char* ns  = json_get(p, "namespace");
    const char* key = json_get(p, "key");
    const char* val = json_get(p, "value");

    if (!key || !val) {
        send_error(fd, "set_system_setting requires key and value");
        return;
    }

    const char* nsarg = (ns && (strcmp(ns, "global") == 0 ||
                                strcmp(ns, "secure") == 0 ||
                                strcmp(ns, "system") == 0))
                        ? ns : "system";

    char cmd[512];
    snprintf(cmd, sizeof(cmd), "settings put %s '%s' '%s'", nsarg, key, val);

    char out[256];
    int rc = run_command(cmd, out, sizeof(out));
    ALOGI("set_system_setting: %s %s=%s → rc=%d", nsarg, key, val, rc);

    if (rc != 0) {
        send_error(fd, "settings put failed");
        return;
    }
    send_ok(fd);
}

void handle_get_screen_state(int fd) {
    char power_state[256];
    run_command("dumpsys power | grep 'mWakefulness'", power_state, sizeof(power_state));

    char top_activity[512];
    run_command("dumpsys activity activities | grep 'mResumedActivity'",
                top_activity, sizeof(top_activity));

    /* Trim trailing whitespace */
    for (char* buf : {power_state, top_activity}) {
        size_t len = strlen(buf);
        while (len > 0 && (buf[len-1] == '\n' || buf[len-1] == '\r' || buf[len-1] == ' ')) {
            buf[--len] = '\0';
        }
    }

    bool screen_on = (strstr(power_state, "Awake") != nullptr);

    /* Escape for JSON */
    char esc_activity[1024];
    size_t ei = 0;
    for (size_t i = 0; top_activity[i] && ei < sizeof(esc_activity) - 4; ++i) {
        if (top_activity[i] == '"' || top_activity[i] == '\\') {
            esc_activity[ei++] = '\\';
        }
        esc_activity[ei++] = top_activity[i];
    }
    esc_activity[ei] = '\0';

    char result[2048];
    snprintf(result, sizeof(result),
             "{\"screen_on\":%s,\"top_activity\":\"%s\"}",
             screen_on ? "true" : "false", esc_activity);
    send_ok(fd, result);
}

/* ═══════════════════════════════════════════════════════════════════════
   Command dispatch
   ═══════════════════════════════════════════════════════════════════════ */

void dispatch(int client_fd, const ArianaCmdMsg* msg) {
    switch (msg->cmd) {
        case CMD_PING:
            handle_ping(client_fd);
            break;
        case CMD_INJECT_TOUCH:
            handle_inject_touch(client_fd, &msg->params);
            break;
        case CMD_INJECT_SWIPE:
            handle_inject_swipe(client_fd, &msg->params);
            break;
        case CMD_INJECT_KEY:
            handle_inject_key(client_fd, &msg->params);
            break;
        case CMD_LAUNCH_INTENT:
            handle_launch_intent(client_fd, &msg->params);
            break;
        case CMD_EXECUTE_SHELL:
            handle_execute_shell(client_fd, &msg->params);
            break;
        case CMD_SET_SYSTEM_SETTING:
            handle_set_system_setting(client_fd, &msg->params);
            break;
        case CMD_GET_SCREEN_STATE:
            handle_get_screen_state(client_fd);
            break;
        default:
            send_error(client_fd, "unknown command");
            break;
    }
}

/* ═══════════════════════════════════════════════════════════════════════
   Socket helpers
   ═══════════════════════════════════════════════════════════════════════ */

static int make_socket_nonblocking(int fd) {
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags == -1) return -1;
    return fcntl(fd, F_SETFL, flags | O_NONBLOCK);
}

static int create_server_socket() {
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        ALOGE("socket() failed: %s", strerror(errno));
        return -1;
    }

    unlink(ARIANAD_SOCKET_PATH);

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, ARIANAD_SOCKET_PATH, sizeof(addr.sun_path) - 1);

    if (bind(fd, (struct sockaddr*)&addr, sizeof(addr)) < 0) {
        ALOGE("bind(%s) failed: %s", ARIANAD_SOCKET_PATH, strerror(errno));
        close(fd);
        return -1;
    }

    /* Allow system and shell group access */
    chmod(ARIANAD_SOCKET_PATH, 0660);
    chown(ARIANAD_SOCKET_PATH, ARIANAD_UID, ARIANAD_GID);

    if (listen(fd, ARIANAD_BACKLOG) < 0) {
        ALOGE("listen() failed: %s", strerror(errno));
        close(fd);
        return -1;
    }

    if (make_socket_nonblocking(fd) < 0) {
        ALOGE("fcntl(O_NONBLOCK) failed: %s", strerror(errno));
        close(fd);
        return -1;
    }

    ALOGI("Listening on %s", ARIANAD_SOCKET_PATH);
    return fd;
}

/* ═══════════════════════════════════════════════════════════════════════
   Client message processing
   ═══════════════════════════════════════════════════════════════════════ */

static void process_message(int client_fd, const char* raw, size_t len) {
    (void)len;
    ALOGD("Received: %.128s%s", raw, (len > 128 ? "..." : ""));

    /* Parse top-level envelope */
    JsonObject envelope;
    if (!json_parse(raw, &envelope)) {
        send_error(client_fd, "malformed JSON");
        return;
    }

    const char* cmd_name = json_get(&envelope, "cmd");
    if (!cmd_name) {
        send_error(client_fd, "missing cmd field");
        return;
    }

    ArianaCmdMsg msg;
    memset(&msg, 0, sizeof(msg));
    msg.cmd = resolve_cmd(cmd_name);

    /* Parse "params" sub-object if present */
    if (!json_parse_nested(raw, "params", &msg.params)) {
        msg.params.count = 0;
    }

    dispatch(client_fd, &msg);
}

/* ═══════════════════════════════════════════════════════════════════════
   Main event loop
   ═══════════════════════════════════════════════════════════════════════ */

static void drop_privileges() {
    if (getuid() == 0) {
        /* Supplementary groups: shell (2000), input (1004) */
        gid_t groups[] = { 2000, 1004 };
        setgroups(sizeof(groups) / sizeof(groups[0]), groups);

        if (setgid(ARIANAD_GID) != 0) {
            ALOGW("setgid(%d) failed: %s", ARIANAD_GID, strerror(errno));
        }
        if (setuid(ARIANAD_UID) != 0) {
            ALOGW("setuid(%d) failed: %s", ARIANAD_UID, strerror(errno));
        }
        ALOGI("Dropped privileges to uid=%d gid=%d", ARIANAD_UID, ARIANAD_GID);
    }
}

int main(int /*argc*/, char** /*argv*/) {
    ALOGI("arianad starting (pid=%d)", getpid());

    install_signal_handlers();

    g_server_fd = create_server_socket();
    if (g_server_fd < 0) {
        ALOGE("Failed to create server socket, exiting");
        return 1;
    }

    drop_privileges();

    /* Pre-open input device */
    g_input_fd = open_input_device();
    if (g_input_fd < 0) {
        ALOGW("Input device not available at startup; will retry on demand");
    }

    /* Create epoll instance */
    g_epoll_fd = epoll_create1(EPOLL_CLOEXEC);
    if (g_epoll_fd < 0) {
        ALOGE("epoll_create1 failed: %s", strerror(errno));
        close(g_server_fd);
        return 1;
    }

    struct epoll_event ev;
    ev.events  = EPOLLIN;
    ev.data.fd = g_server_fd;
    if (epoll_ctl(g_epoll_fd, EPOLL_CTL_ADD, g_server_fd, &ev) < 0) {
        ALOGE("epoll_ctl(server) failed: %s", strerror(errno));
        close(g_server_fd);
        close(g_epoll_fd);
        return 1;
    }

    struct epoll_event events[ARIANAD_MAX_CLIENTS + 1];
    char recv_buf[ARIANAD_RECV_BUF];

    ALOGI("arianad ready, entering event loop");

    while (g_running) {
        int nfds = epoll_wait(g_epoll_fd, events,
                              ARIANAD_MAX_CLIENTS + 1, 1000 /* 1s timeout */);
        if (nfds < 0) {
            if (errno == EINTR) continue;
            ALOGE("epoll_wait failed: %s", strerror(errno));
            break;
        }

        for (int i = 0; i < nfds; ++i) {
            int fd = events[i].data.fd;

            if (fd == g_server_fd) {
                /* Accept new connection */
                struct sockaddr_un client_addr;
                socklen_t client_len = sizeof(client_addr);
                int client_fd = accept(g_server_fd,
                                       (struct sockaddr*)&client_addr,
                                       &client_len);
                if (client_fd < 0) {
                    if (errno != EAGAIN && errno != EWOULDBLOCK) {
                        ALOGE("accept() failed: %s", strerror(errno));
                    }
                    continue;
                }

                make_socket_nonblocking(client_fd);

                struct epoll_event cev;
                cev.events  = EPOLLIN | EPOLLET;
                cev.data.fd = client_fd;
                if (epoll_ctl(g_epoll_fd, EPOLL_CTL_ADD, client_fd, &cev) < 0) {
                    ALOGE("epoll_ctl(client) failed: %s", strerror(errno));
                    close(client_fd);
                    continue;
                }
                ALOGD("Client connected: fd=%d", client_fd);

            } else {
                /* Data from connected client */
                if (events[i].events & (EPOLLHUP | EPOLLERR)) {
                    ALOGD("Client disconnected: fd=%d", fd);
                    epoll_ctl(g_epoll_fd, EPOLL_CTL_DEL, fd, nullptr);
                    close(fd);
                    continue;
                }

                ssize_t nread = read(fd, recv_buf, sizeof(recv_buf) - 1);
                if (nread <= 0) {
                    if (nread == 0 || (errno != EAGAIN && errno != EWOULDBLOCK)) {
                        ALOGD("Client closed: fd=%d", fd);
                        epoll_ctl(g_epoll_fd, EPOLL_CTL_DEL, fd, nullptr);
                        close(fd);
                    }
                    continue;
                }
                recv_buf[nread] = '\0';

                /* Handle newline-delimited messages */
                char* line = recv_buf;
                char* nl;
                while ((nl = strchr(line, '\n')) != nullptr) {
                    *nl = '\0';
                    if (line[0] != '\0') {
                        process_message(fd, line, (size_t)(nl - line));
                    }
                    line = nl + 1;
                }
                /* Handle message without trailing newline */
                if (*line != '\0') {
                    process_message(fd, line, strlen(line));
                }
            }
        }
    }

    /* ── Cleanup ──────────────────────────────────────────────────── */
    ALOGI("arianad shutting down");

    if (g_input_fd >= 0) close(g_input_fd);
    if (g_epoll_fd >= 0) close(g_epoll_fd);
    if (g_server_fd >= 0) close(g_server_fd);
    unlink(ARIANAD_SOCKET_PATH);

    ALOGI("arianad exited cleanly");
    return 0;
}
