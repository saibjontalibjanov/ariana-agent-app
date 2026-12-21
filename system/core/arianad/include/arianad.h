/*
 * Copyright (C) 2024 Ariana OS Project
 *
 * arianad.h — Privileged native daemon for Ariana OS AI agent orchestration.
 * Provides input injection, intent routing, and system control over a
 * Unix-domain socket IPC channel consumed by ArianaLauncher.
 *
 * Target: Android 6.0 (API 23) / AOSP Marshmallow, bionic libc, C++11.
 */

#ifndef ARIANAD_H
#define ARIANAD_H

#include <stdint.h>
#include <sys/types.h>

/* ── Socket path ────────────────────────────────────────────────────── */
#define ARIANAD_SOCKET_PATH   "/dev/socket/arianad"
#define ARIANAD_MAX_CLIENTS   16
#define ARIANAD_RECV_BUF      (64 * 1024)   /* 64 KiB per message      */
#define ARIANAD_BACKLOG       8

/* ── Logging tag ────────────────────────────────────────────────────── */
#define ARIANAD_LOG_TAG       "arianad"

/* ── Input injection ────────────────────────────────────────────────── */
#define ARIANAD_INPUT_DEV     "/dev/input/event1"  /* touchscreen default */
#define ARIANAD_SWIPE_STEPS   50                   /* interpolation steps */

/* ── Privilege drop targets ─────────────────────────────────────────── */
#define ARIANAD_UID           1000   /* AID_SYSTEM  */
#define ARIANAD_GID           1000   /* AID_SYSTEM  */

/* ── Command identifiers ───────────────────────────────────────────── */
enum ArianaCmd {
    CMD_UNKNOWN          = 0,
    CMD_PING             = 1,
    CMD_INJECT_TOUCH     = 2,
    CMD_INJECT_SWIPE     = 3,
    CMD_INJECT_KEY       = 4,
    CMD_LAUNCH_INTENT    = 5,
    CMD_EXECUTE_SHELL    = 6,
    CMD_SET_SYSTEM_SETTING = 7,
    CMD_GET_SCREEN_STATE = 8,
};

/* ── Lightweight JSON key-value store ──────────────────────────────── */
#define JSON_MAX_KEYS  32
#define JSON_MAX_KEYLEN 64
#define JSON_MAX_VALLEN 1024

struct JsonValue {
    char key[JSON_MAX_KEYLEN];
    char val[JSON_MAX_VALLEN];
};

struct JsonObject {
    JsonValue entries[JSON_MAX_KEYS];
    int count;
};

/* ── Parsed command envelope ───────────────────────────────────────── */
struct ArianaCmdMsg {
    ArianaCmd   cmd;
    JsonObject  params;
};

/* ── Shell command allowlist ───────────────────────────────────────── */
static const char* const SHELL_ALLOWLIST[] = {
    "dumpsys",
    "getprop",
    "setprop",
    "pm list packages",
    "pm path",
    "am force-stop",
    "am broadcast",
    "wm size",
    "wm density",
    "input",
    "screencap",
    "cat /proc/meminfo",
    "cat /proc/cpuinfo",
    "df",
    "uptime",
    "date",
    "id",
    "logcat -d -t 50",
    nullptr
};

/* ── Function declarations ─────────────────────────────────────────── */

/* JSON helpers */
bool json_parse(const char* raw, JsonObject* out);
const char* json_get(const JsonObject* obj, const char* key);
bool json_parse_nested(const char* raw, const char* key, JsonObject* out);

/* Command dispatch */
ArianaCmd resolve_cmd(const char* name);
void dispatch(int client_fd, const ArianaCmdMsg* msg);

/* Handlers */
void handle_ping(int fd);
void handle_inject_touch(int fd, const JsonObject* p);
void handle_inject_swipe(int fd, const JsonObject* p);
void handle_inject_key(int fd, const JsonObject* p);
void handle_launch_intent(int fd, const JsonObject* p);
void handle_execute_shell(int fd, const JsonObject* p);
void handle_set_system_setting(int fd, const JsonObject* p);
void handle_get_screen_state(int fd);

/* IPC helpers */
void send_ok(int fd, const char* result_json = nullptr);
void send_error(int fd, const char* message);

/* Input device helpers */
int  open_input_device();
void write_event(int fd, uint16_t type, uint16_t code, int32_t value);
void inject_tap(int input_fd, int32_t x, int32_t y);
void inject_swipe(int input_fd, int32_t x1, int32_t y1,
                  int32_t x2, int32_t y2, int duration_ms);

/* Utilities */
bool is_shell_allowed(const char* cmd);
int  run_command(const char* cmd, char* out, size_t out_len);

#endif /* ARIANAD_H */
