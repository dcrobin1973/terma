#ifndef TERMA_NATIVE_H
#define TERMA_NATIVE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ABI version */
#define TERMA_ABI_VERSION 1

/* TermaCell.flags bit constants */
#define TERMA_FLAG_BOLD      (1u << 0)
#define TERMA_FLAG_ITALIC    (1u << 1)
#define TERMA_FLAG_UNDERLINE (1u << 2)
#define TERMA_FLAG_STRIKE    (1u << 3)
#define TERMA_FLAG_INVERSE   (1u << 4)
#define TERMA_FLAG_WIDE_LEAD (1u << 5)
#define TERMA_FLAG_WIDE_TAIL (1u << 6)
#define TERMA_FLAG_SELECTED  (1u << 7)
#define TERMA_FLAG_DIM       (1u << 8)

/* TermaCursor.style values */
#define TERMA_CURSOR_BLOCK     0
#define TERMA_CURSOR_BAR       1
#define TERMA_CURSOR_UNDERLINE 2

/* TermaEvent.kind values */
#define TERMA_EVENT_NONE         0
#define TERMA_EVENT_QUIT         1
#define TERMA_EVENT_KEY          2
#define TERMA_EVENT_TEXT         3
#define TERMA_EVENT_MOUSE_DOWN   4
#define TERMA_EVENT_MOUSE_UP     5
#define TERMA_EVENT_MOUSE_MOVE   6
#define TERMA_EVENT_MOUSE_WHEEL  7
#define TERMA_EVENT_RESIZE       8
#define TERMA_EVENT_FOCUS        9
#define TERMA_EVENT_PTY_READABLE 10

typedef struct TermaCell {
    uint32_t codepoint;
    uint32_t fg_rgba;
    uint32_t bg_rgba;
    uint32_t flags;
} TermaCell;

typedef struct TermaCursor {
    int32_t row;
    int32_t col;
    uint32_t rgba;
    uint8_t style;   /* 0=block, 1=bar, 2=underline */
    uint8_t visible;
} TermaCursor;

typedef struct TermaDeckFrame {
    uint8_t visible;
    int32_t height_px;
    uint32_t bg_rgba;
    uint32_t border_rgba;
    const TermaCell* cells;
    int32_t rows;
    int32_t cols;
    uint32_t logo_tex_id;
    int32_t logo_x;
    int32_t logo_y;
    int32_t logo_w;
    int32_t logo_h;
} TermaDeckFrame;

typedef struct TermaTelemetry {
    float cpu_percent;
    uint64_t mem_used_bytes;
    uint64_t mem_total_bytes;
    float temp_celsius;
    uint64_t uptime_seconds;
} TermaTelemetry;

typedef struct TermaStaticSysInfo {
    char os_name[128];
    char host_name[128];
    char kernel[128];
    char wm_name[128];
    char shell_name[128];
} TermaStaticSysInfo;

typedef struct TermaEvent {
    uint8_t kind;    /* TERMA_EVENT_* */
    int32_t a;
    int32_t b;
    int32_t c;
    uint32_t mods;
    char text[32];
    uint8_t text_len;
} TermaEvent;

typedef struct TermaMetrics {
    int32_t cell_w;
    int32_t cell_h;
    int32_t win_w;
    int32_t win_h;
    float dpi_scale;
} TermaMetrics;

#if defined(__cplusplus)
static_assert(sizeof(TermaCell) == 16, "TermaCell must be 16 bytes");
static_assert(sizeof(TermaCursor) == 16, "TermaCursor must be 16 bytes");
static_assert(sizeof(TermaDeckFrame) == 56, "TermaDeckFrame must be 56 bytes");
static_assert(sizeof(TermaTelemetry) == 40, "TermaTelemetry must be 40 bytes");
static_assert(sizeof(TermaStaticSysInfo) == 640, "TermaStaticSysInfo must be 640 bytes");
static_assert(sizeof(TermaEvent) == 56, "TermaEvent must be 56 bytes");
static_assert(sizeof(TermaMetrics) == 20, "TermaMetrics must be 20 bytes");
#else
_Static_assert(sizeof(TermaCell) == 16, "TermaCell must be 16 bytes");
_Static_assert(sizeof(TermaCursor) == 16, "TermaCursor must be 16 bytes");
_Static_assert(sizeof(TermaDeckFrame) == 56, "TermaDeckFrame must be 56 bytes");
_Static_assert(sizeof(TermaTelemetry) == 40, "TermaTelemetry must be 40 bytes");
_Static_assert(sizeof(TermaStaticSysInfo) == 640, "TermaStaticSysInfo must be 640 bytes");
_Static_assert(sizeof(TermaEvent) == 56, "TermaEvent must be 56 bytes");
_Static_assert(sizeof(TermaMetrics) == 20, "TermaMetrics must be 20 bytes");
#endif

/* ABI introspection */
int32_t terma_abi_version(void);
int32_t terma_cell_sizeof(void);

/* Lifecycle */
void terma_set_app_id(const char* app_id);
int32_t terma_init(const char* font_family, float font_size, uint8_t ligatures, int32_t win_w, int32_t win_h);
void terma_shutdown(void);

/* PTY */
int32_t terma_pty_spawn(const char* shell, uint16_t cols, uint16_t rows);
int32_t terma_pty_spawn_argv(const char* const* argv, int32_t argc, uint16_t cols, uint16_t rows);
intptr_t terma_pty_read(uint8_t* buf, size_t cap);
intptr_t terma_pty_write(const uint8_t* buf, size_t len);
int32_t terma_pty_resize(uint16_t cols, uint16_t rows, uint16_t px_w, uint16_t px_h);
uint8_t terma_pty_is_alive(void);
void terma_pty_close(void);

/* Events & rendering */
int32_t terma_wait_events(int32_t timeout_ms, TermaEvent* out_events, int32_t cap);
void terma_render_frame(const TermaCell* shell_cells, int32_t rows, int32_t cols, uint32_t shell_bg_rgba, const TermaCursor* cursor, const TermaDeckFrame* deck_frame);
uint32_t terma_load_logo_image(const char* path);
void terma_unload_logo_image(uint32_t tex_id);
int32_t terma_reload_font(const char* font_family, float font_size, uint8_t ligatures);
void terma_set_padding(int32_t pad_x, int32_t pad_y);

/* Telemetry & OS integration */
int32_t terma_poll_telemetry(TermaTelemetry* out_stats);
int32_t terma_get_static_sysinfo(TermaStaticSysInfo* out_info);
int32_t terma_get_active_shell(char* buf, size_t cap);
int32_t terma_clipboard_get(char* buf, size_t cap);
int32_t terma_clipboard_set(const char* text);
void terma_set_window_title(const char* title);
int32_t terma_get_metrics(TermaMetrics* out_metrics);

#ifdef __cplusplus
}
#endif

#endif /* TERMA_NATIVE_H */
