#define _POSIX_C_SOURCE 200809L

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <GL/glcorearb.h>
#include <SDL3/SDL.h>

/* ---- Raw SDL event bridge (keeps Zig independent of SDL_Event union ABI) ---- */

enum {
    TERMA_RAW_NONE = 0,
    TERMA_RAW_QUIT = 1,
    TERMA_RAW_KEY_DOWN = 2,
    TERMA_RAW_TEXT = 3,
    TERMA_RAW_MOUSE_DOWN = 4,
    TERMA_RAW_MOUSE_UP = 5,
    TERMA_RAW_MOUSE_MOTION = 6,
    TERMA_RAW_MOUSE_WHEEL = 7,
    TERMA_RAW_RESIZE = 8,
    TERMA_RAW_FOCUS_GAINED = 9,
    TERMA_RAW_FOCUS_LOST = 10,
    TERMA_RAW_PTY_READABLE = 11,
};

typedef struct {
    uint32_t kind;
    uint32_t keycode;
    uint32_t scancode;
    uint32_t mods;
    uint8_t is_repeat;
    uint8_t button;
    uint8_t flipped;
    uint8_t reserved;
    uint32_t button_mask;
    float x;
    float y;
    int32_t w;
    int32_t h;
    const char *text;
} TermaRawSdlEvent;

static void terma_translate_sdl_event(
    const SDL_Event *ev,
    uint32_t user_event_type,
    TermaRawSdlEvent *out
) {
    memset(out, 0, sizeof(*out));
    if (user_event_type != 0 && ev->type == user_event_type) {
        out->kind = TERMA_RAW_PTY_READABLE;
        return;
    }

    switch (ev->type) {
    case SDL_EVENT_QUIT:
    case SDL_EVENT_WINDOW_CLOSE_REQUESTED:
        out->kind = TERMA_RAW_QUIT;
        break;
    case SDL_EVENT_KEY_DOWN:
        out->kind = TERMA_RAW_KEY_DOWN;
        out->keycode = (uint32_t)ev->key.key;
        out->scancode = (uint32_t)ev->key.scancode;
        out->mods = (uint32_t)ev->key.mod;
        out->is_repeat = ev->key.repeat ? 1u : 0u;
        break;
    case SDL_EVENT_TEXT_INPUT:
        out->kind = TERMA_RAW_TEXT;
        out->text = ev->text.text;
        break;
    case SDL_EVENT_MOUSE_BUTTON_DOWN:
        out->kind = TERMA_RAW_MOUSE_DOWN;
        out->x = ev->button.x;
        out->y = ev->button.y;
        out->button = ev->button.button;
        out->mods = (uint32_t)SDL_GetModState();
        break;
    case SDL_EVENT_MOUSE_BUTTON_UP:
        out->kind = TERMA_RAW_MOUSE_UP;
        out->x = ev->button.x;
        out->y = ev->button.y;
        out->button = ev->button.button;
        out->mods = (uint32_t)SDL_GetModState();
        break;
    case SDL_EVENT_MOUSE_MOTION:
        out->kind = TERMA_RAW_MOUSE_MOTION;
        out->x = ev->motion.x;
        out->y = ev->motion.y;
        out->button_mask = (uint32_t)ev->motion.state;
        out->mods = (uint32_t)SDL_GetModState();
        break;
    case SDL_EVENT_MOUSE_WHEEL:
        out->kind = TERMA_RAW_MOUSE_WHEEL;
        out->x = ev->wheel.x;
        out->y = ev->wheel.y;
        out->flipped = (ev->wheel.direction == SDL_MOUSEWHEEL_FLIPPED) ? 1u : 0u;
        out->mods = (uint32_t)SDL_GetModState();
        break;
    case SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED:
    case SDL_EVENT_WINDOW_RESIZED:
        out->kind = TERMA_RAW_RESIZE;
        out->w = ev->window.data1;
        out->h = ev->window.data2;
        break;
    case SDL_EVENT_WINDOW_FOCUS_GAINED:
        out->kind = TERMA_RAW_FOCUS_GAINED;
        break;
    case SDL_EVENT_WINDOW_FOCUS_LOST:
        out->kind = TERMA_RAW_FOCUS_LOST;
        break;
    default:
        out->kind = TERMA_RAW_NONE;
        break;
    }
}

static char g_terma_app_id[256] = "terma";

void terma_sdl_set_app_id(const char *app_id) {
    if (!app_id || app_id[0] == '\0') {
        snprintf(g_terma_app_id, sizeof(g_terma_app_id), "%s", "terma");
        return;
    }
    snprintf(g_terma_app_id, sizeof(g_terma_app_id), "%s", app_id);
}

static int terma_try_init_driver(
    const char *driver,
    int32_t win_w,
    int32_t win_h,
    SDL_Window **out_win,
    SDL_GLContext *out_ctx
) {
    SDL_SetHint(SDL_HINT_APP_ID, g_terma_app_id);
    if (driver != NULL) {
        SDL_SetHintWithPriority(SDL_HINT_VIDEO_DRIVER, driver, SDL_HINT_OVERRIDE);
    } else {
        SDL_ResetHint(SDL_HINT_VIDEO_DRIVER);
    }

    if (!SDL_InitSubSystem(SDL_INIT_VIDEO)) {
        return -1;
    }

    SDL_GL_SetAttribute(SDL_GL_CONTEXT_MAJOR_VERSION, 3);
    SDL_GL_SetAttribute(SDL_GL_CONTEXT_MINOR_VERSION, 3);
    SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, SDL_GL_CONTEXT_PROFILE_CORE);
    SDL_GL_SetAttribute(SDL_GL_RED_SIZE, 8);
    SDL_GL_SetAttribute(SDL_GL_GREEN_SIZE, 8);
    SDL_GL_SetAttribute(SDL_GL_BLUE_SIZE, 8);
    SDL_GL_SetAttribute(SDL_GL_ALPHA_SIZE, 8);
    SDL_GL_SetAttribute(SDL_GL_DEPTH_SIZE, 0);
    SDL_GL_SetAttribute(SDL_GL_STENCIL_SIZE, 0);
    SDL_GL_SetAttribute(SDL_GL_DOUBLEBUFFER, 1);

    const SDL_WindowFlags flags =
        SDL_WINDOW_TRANSPARENT |
        SDL_WINDOW_OPENGL |
        SDL_WINDOW_RESIZABLE |
        SDL_WINDOW_HIGH_PIXEL_DENSITY;

    SDL_Window *win = SDL_CreateWindow("Terma", (int)win_w, (int)win_h, flags);
    if (!win) {
        SDL_QuitSubSystem(SDL_INIT_VIDEO);
        return -1;
    }

    SDL_GLContext ctx = SDL_GL_CreateContext(win);
    if (!ctx) {
        SDL_DestroyWindow(win);
        SDL_QuitSubSystem(SDL_INIT_VIDEO);
        return -1;
    }

    if (!SDL_GL_MakeCurrent(win, ctx)) {
        SDL_GL_DestroyContext(ctx);
        SDL_DestroyWindow(win);
        SDL_QuitSubSystem(SDL_INIT_VIDEO);
        return -1;
    }

    (void)SDL_GL_SetSwapInterval(1);
    (void)SDL_StartTextInput(win);

    *out_win = win;
    *out_ctx = ctx;
    return 0;
}

int terma_sdl_create_window_and_gl(
    int32_t win_w,
    int32_t win_h,
    void **out_window,
    void **out_gl_ctx,
    uint32_t *out_user_event_type
) {
    if (!out_window || !out_gl_ctx || !out_user_event_type || win_w <= 0 || win_h <= 0) {
        return -1;
    }

    SDL_Window *win = NULL;
    SDL_GLContext ctx = NULL;
    int rc = -1;

    const char *env_driver = getenv("SDL_VIDEODRIVER");
    if (env_driver != NULL && env_driver[0] != '\0') {
        rc = terma_try_init_driver(env_driver, win_w, win_h, &win, &ctx);
    } else {
        rc = terma_try_init_driver("wayland", win_w, win_h, &win, &ctx);
        if (rc != 0) {
            rc = terma_try_init_driver("x11", win_w, win_h, &win, &ctx);
        }
        if (rc != 0) {
            rc = terma_try_init_driver(NULL, win_w, win_h, &win, &ctx);
        }
    }

    if (rc != 0) {
        return -1;
    }

    Uint32 user_ev = SDL_RegisterEvents(1);
    if (user_ev == (Uint32)-1) {
        SDL_StopTextInput(win);
        SDL_GL_DestroyContext(ctx);
        SDL_DestroyWindow(win);
        SDL_QuitSubSystem(SDL_INIT_VIDEO);
        return -1;
    }

    *out_window = win;
    *out_gl_ctx = ctx;
    *out_user_event_type = (uint32_t)user_ev;
    return 0;
}

void terma_sdl_destroy_window_and_gl(void *window, void *gl_ctx) {
    if (window) {
        SDL_StopTextInput((SDL_Window *)window);
    }
    if (gl_ctx) {
        SDL_GL_DestroyContext((SDL_GLContext)gl_ctx);
    }
    if (window) {
        SDL_DestroyWindow((SDL_Window *)window);
    }
    SDL_QuitSubSystem(SDL_INIT_VIDEO);
}

void terma_sdl_get_window_metrics(
    void *window,
    int32_t *out_log_w,
    int32_t *out_log_h,
    int32_t *out_px_w,
    int32_t *out_px_h,
    float *out_dpi_scale
) {
    int log_w = 0, log_h = 0, px_w = 0, px_h = 0;
    float scale = 1.0f;
    if (window) {
        SDL_Window *win = (SDL_Window *)window;
        (void)SDL_GetWindowSize(win, &log_w, &log_h);
        (void)SDL_GetWindowSizeInPixels(win, &px_w, &px_h);
        float disp_scale = SDL_GetWindowDisplayScale(win);
        float density = SDL_GetWindowPixelDensity(win);
        if (disp_scale > 0.0f) {
            scale = disp_scale;
        } else if (density > 0.0f) {
            scale = density;
        }
    }
    if (out_log_w) *out_log_w = (int32_t)log_w;
    if (out_log_h) *out_log_h = (int32_t)log_h;
    if (out_px_w) *out_px_w = (int32_t)px_w;
    if (out_px_h) *out_px_h = (int32_t)px_h;
    if (out_dpi_scale) *out_dpi_scale = scale;
}

void terma_sdl_swap_window(void *window) {
    if (window) {
        (void)SDL_GL_SwapWindow((SDL_Window *)window);
    }
}

void terma_sdl_set_window_title(void *window, const char *title) {
    if (window && title) {
        (void)SDL_SetWindowTitle((SDL_Window *)window, title);
    }
}

int32_t terma_sdl_clipboard_get(char *buf, size_t cap) {
    if (!buf || cap == 0) return -1;
    char *text = SDL_GetClipboardText();
    if (!text) {
        buf[0] = '\0';
        return -1;
    }
    size_t len = strlen(text);
    size_t max_copy = cap - 1u;
    if (len > max_copy) {
        len = max_copy;
        /* Avoid leaving a truncated trailing UTF-8 sequence. */
        while (len > 0 && ((unsigned char)text[len] & 0xC0u) == 0x80u) {
            len--;
        }
    }
    if (len > (size_t)INT32_MAX) {
        len = (size_t)INT32_MAX;
    }
    if (len > 0) {
        memcpy(buf, text, len);
    }
    buf[len] = '\0';
    SDL_free(text);
    return (int32_t)len;
}

int32_t terma_sdl_clipboard_set(const char *text) {
    if (!text) return -1;
    return SDL_SetClipboardText(text) ? 0 : -1;
}

int terma_sdl_wait_event(
    int32_t timeout_ms,
    uint32_t user_event_type,
    TermaRawSdlEvent *out_ev
) {
    if (!out_ev) return 0;
    SDL_Event ev;
    Sint32 wait_ms = (timeout_ms < 0) ? -1 : (Sint32)timeout_ms;
    if (!SDL_WaitEventTimeout(&ev, wait_ms)) {
        return 0;
    }
    terma_translate_sdl_event(&ev, user_event_type, out_ev);
    return 1;
}

int terma_sdl_poll_event(uint32_t user_event_type, TermaRawSdlEvent *out_ev) {
    if (!out_ev) return 0;
    SDL_Event ev;
    if (!SDL_PollEvent(&ev)) {
        return 0;
    }
    terma_translate_sdl_event(&ev, user_event_type, out_ev);
    return 1;
}

/* ---- Lightweight PTY poll() watcher thread with self-pipe ---- */

typedef struct {
    pthread_t thread;
    int thread_started;
    int wake_r;
    int wake_w;
    uint32_t user_event_type;
    pthread_mutex_t mu;
    pthread_cond_t cond;
    int stopping;
    int desired_fd;
    uint64_t desired_gen;
    uint64_t observed_gen;
    int notified;
    int awaiting_rearm;
    int eof_fd;
} TermaPtyWatcher;

static int terma_set_nonblock_cloexec(int fd) {
    int fd_flags = fcntl(fd, F_GETFD, 0);
    if (fd_flags < 0) return -1;
    if (fcntl(fd, F_SETFD, fd_flags | FD_CLOEXEC) < 0) return -1;
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl < 0) return -1;
    if (fcntl(fd, F_SETFL, fl | O_NONBLOCK) < 0) return -1;
    return 0;
}

static void terma_wake_write(int fd) {
    if (fd < 0) return;
    const uint8_t b = 1;
    ssize_t rc;
    do {
        rc = write(fd, &b, 1);
    } while (rc < 0 && errno == EINTR);
}

static void *terma_pty_watcher_main(void *arg) {
    TermaPtyWatcher *w = (TermaPtyWatcher *)arg;
    for (;;) {
        pthread_mutex_lock(&w->mu);
        w->observed_gen = w->desired_gen;
        int stopping = w->stopping;
        int fd = -1;
        if (!stopping && w->desired_fd >= 0 && !w->notified && w->desired_fd != w->eof_fd) {
            fd = w->desired_fd;
        }
        uint32_t ev_type = w->user_event_type;
        pthread_cond_broadcast(&w->cond);
        pthread_mutex_unlock(&w->mu);

        if (stopping) {
            break;
        }

        struct pollfd fds[2];
        nfds_t nfds = 1;
        fds[0].fd = w->wake_r;
        fds[0].events = POLLIN;
        fds[0].revents = 0;
        if (fd >= 0) {
            fds[1].fd = fd;
            fds[1].events = POLLIN | POLLHUP | POLLERR;
            fds[1].revents = 0;
            nfds = 2;
        }

        int rc = poll(fds, nfds, -1);
        if (rc < 0) {
            if (errno == EINTR) continue;
            if (fd >= 0) {
                pthread_mutex_lock(&w->mu);
                if (w->desired_fd == fd) {
                    w->eof_fd = fd;
                }
                pthread_mutex_unlock(&w->mu);
            }
            continue;
        }

        if (fds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
            uint8_t drain[64];
            while (read(w->wake_r, drain, sizeof(drain)) > 0) {}
        }

        int push_failed = 0;
        if (nfds == 2 && (fds[1].revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL))) {
            short rev = fds[1].revents;
            pthread_mutex_lock(&w->mu);
            if (!w->stopping && w->desired_fd == fd && !w->notified && w->desired_fd != w->eof_fd) {
                w->notified = 1;
                SDL_Event ev;
                SDL_zero(ev);
                ev.type = ev_type;
                if (SDL_PushEvent(&ev)) {
                    if (((rev & (POLLHUP | POLLERR | POLLNVAL)) != 0) && ((rev & POLLIN) == 0)) {
                        w->eof_fd = fd;
                    }
                } else {
                    w->notified = 0;
                    push_failed = 1;
                }
            }
            pthread_mutex_unlock(&w->mu);
        }

        if (push_failed) {
            struct pollfd wake_pfd;
            wake_pfd.fd = w->wake_r;
            wake_pfd.events = POLLIN;
            wake_pfd.revents = 0;
            (void)poll(&wake_pfd, 1, 10);
        }
    }
    return NULL;
}

int terma_pty_watcher_create(uint32_t user_event_type, void **out_handle) {
    if (!out_handle || user_event_type == 0) return -1;

    int pipe_fds[2] = { -1, -1 };
    if (pipe(pipe_fds) != 0) {
        return -1;
    }
    if (terma_set_nonblock_cloexec(pipe_fds[0]) != 0 ||
        terma_set_nonblock_cloexec(pipe_fds[1]) != 0) {
        close(pipe_fds[0]);
        close(pipe_fds[1]);
        return -1;
    }

    TermaPtyWatcher *w = (TermaPtyWatcher *)calloc(1, sizeof(TermaPtyWatcher));
    if (!w) {
        close(pipe_fds[0]);
        close(pipe_fds[1]);
        return -1;
    }
    w->wake_r = pipe_fds[0];
    w->wake_w = pipe_fds[1];
    w->user_event_type = user_event_type;
    w->desired_fd = -1;
    w->eof_fd = -1;

    if (pthread_mutex_init(&w->mu, NULL) != 0) {
        close(pipe_fds[0]);
        close(pipe_fds[1]);
        free(w);
        return -1;
    }
    if (pthread_cond_init(&w->cond, NULL) != 0) {
        pthread_mutex_destroy(&w->mu);
        close(pipe_fds[0]);
        close(pipe_fds[1]);
        free(w);
        return -1;
    }

    if (pthread_create(&w->thread, NULL, terma_pty_watcher_main, w) != 0) {
        pthread_cond_destroy(&w->cond);
        pthread_mutex_destroy(&w->mu);
        close(pipe_fds[0]);
        close(pipe_fds[1]);
        free(w);
        return -1;
    }
    w->thread_started = 1;
    *out_handle = w;
    return 0;
}

void terma_pty_watcher_destroy(void *handle) {
    if (!handle) return;
    TermaPtyWatcher *w = (TermaPtyWatcher *)handle;
    pthread_mutex_lock(&w->mu);
    w->stopping = 1;
    w->desired_fd = -1;
    w->desired_gen++;
    terma_wake_write(w->wake_w);
    pthread_mutex_unlock(&w->mu);

    if (w->thread_started) {
        pthread_join(w->thread, NULL);
    }
    pthread_cond_destroy(&w->cond);
    pthread_mutex_destroy(&w->mu);
    if (w->wake_r >= 0) close(w->wake_r);
    if (w->wake_w >= 0) close(w->wake_w);
    free(w);
}

void terma_pty_watcher_set_fd(void *handle, int32_t fd) {
    if (!handle) return;
    TermaPtyWatcher *w = (TermaPtyWatcher *)handle;
    pthread_mutex_lock(&w->mu);
    w->desired_fd = (fd >= 0) ? (int)fd : -1;
    w->notified = 0;
    w->awaiting_rearm = 0;
    w->eof_fd = -1;
    w->desired_gen++;
    uint64_t target = w->desired_gen;
    terma_wake_write(w->wake_w);
    while (!w->stopping && w->observed_gen < target) {
        pthread_cond_wait(&w->cond, &w->mu);
    }
    pthread_mutex_unlock(&w->mu);
}

void terma_pty_watcher_on_event_consumed(void *handle) {
    if (!handle) return;
    TermaPtyWatcher *w = (TermaPtyWatcher *)handle;
    pthread_mutex_lock(&w->mu);
    w->notified = 0;
    if (w->desired_fd >= 0 && w->desired_fd != w->eof_fd) {
        w->awaiting_rearm = 1;
    }
    pthread_mutex_unlock(&w->mu);
}

void terma_pty_watcher_rearm(void *handle) {
    if (!handle) return;
    TermaPtyWatcher *w = (TermaPtyWatcher *)handle;
    pthread_mutex_lock(&w->mu);
    if (w->awaiting_rearm && w->desired_fd >= 0 && !w->notified && w->desired_fd != w->eof_fd) {
        w->awaiting_rearm = 0;
        terma_wake_write(w->wake_w);
    } else {
        w->awaiting_rearm = 0;
    }
    pthread_mutex_unlock(&w->mu);
}

void terma_pty_watcher_mark_eof(void *handle, int32_t fd) {
    if (!handle || fd < 0) return;
    TermaPtyWatcher *w = (TermaPtyWatcher *)handle;
    pthread_mutex_lock(&w->mu);
    if (w->desired_fd == (int)fd) {
        w->eof_fd = (int)fd;
        w->awaiting_rearm = 0;
    }
    pthread_mutex_unlock(&w->mu);
}

/* ---- OpenGL 3.3 Core Instanced Renderer ---- */

typedef struct {
    float x, y, w, h;
    float r, g, b, a;
} TermaQuadInstance;

typedef struct {
    float x, y, w, h;
    float u0, v0, u1, v1;
    float r, g, b, a;
} TermaGlyphInstance;

typedef struct {
    PFNGLCREATESHADERPROC create_shader;
    PFNGLSHADERSOURCEPROC shader_source;
    PFNGLCOMPILESHADERPROC compile_shader;
    PFNGLGETSHADERIVPROC get_shader_iv;
    PFNGLDELETESHADERPROC delete_shader;

    PFNGLCREATEPROGRAMPROC create_program;
    PFNGLATTACHSHADERPROC attach_shader;
    PFNGLLINKPROGRAMPROC link_program;
    PFNGLGETPROGRAMIVPROC get_program_iv;
    PFNGLDELETEPROGRAMPROC delete_program;
    PFNGLUSEPROGRAMPROC use_program;

    PFNGLGETUNIFORMLOCATIONPROC get_uniform_location;
    PFNGLUNIFORM1IPROC uniform_1i;
    PFNGLUNIFORM2FPROC uniform_2f;
    PFNGLUNIFORM4FPROC uniform_4f;

    PFNGLGENVERTEXARRAYSPROC gen_vertex_arrays;
    PFNGLDELETEVERTEXARRAYSPROC delete_vertex_arrays;
    PFNGLBINDVERTEXARRAYPROC bind_vertex_array;

    PFNGLGENBUFFERSPROC gen_buffers;
    PFNGLDELETEBUFFERSPROC delete_buffers;
    PFNGLBINDBUFFERPROC bind_buffer;
    PFNGLBUFFERDATAPROC buffer_data;

    PFNGLENABLEVERTEXATTRIBARRAYPROC enable_vertex_attrib_array;
    PFNGLVERTEXATTRIBPOINTERPROC vertex_attrib_pointer;
    PFNGLVERTEXATTRIBDIVISORPROC vertex_attrib_divisor;

    PFNGLDRAWARRAYSINSTANCEDPROC draw_arrays_instanced;
    PFNGLDRAWARRAYSPROC draw_arrays;

    PFNGLACTIVETEXTUREPROC active_texture;
    PFNGLBINDTEXTUREPROC bind_texture;
    PFNGLGENTEXTURESPROC gen_textures;
    PFNGLDELETETEXTURESPROC delete_textures;
    PFNGLTEXIMAGE2DPROC tex_image_2d;
    PFNGLTEXPARAMETERIPROC tex_parameter_i;
    PFNGLPIXELSTOREIPROC pixel_store_i;
    PFNGLGETINTEGERVPROC get_integer_v;
    PFNGLGETERRORPROC get_error;

    PFNGLVIEWPORTPROC viewport;
    PFNGLCLEARCOLORPROC clear_color;
    PFNGLCLEARPROC clear;
    PFNGLENABLEPROC enable;
    PFNGLDISABLEPROC disable;
    PFNGLBLENDFUNCSEPARATEPROC blend_func_separate;
} TermaGlFns;

typedef struct {
    TermaGlFns gl;

    GLuint quad_prog;
    GLint quad_u_viewport;
    GLuint quad_vao;
    GLuint quad_inst_vbo;

    GLuint glyph_prog;
    GLint glyph_u_viewport;
    GLint glyph_u_atlas;
    GLuint glyph_vao;
    GLuint glyph_inst_vbo;

    GLuint logo_prog;
    GLint logo_u_viewport;
    GLint logo_u_rect;
    GLint logo_u_tex;
    GLuint logo_vao;

    GLuint corner_vbo;
} TermaGlRenderer;

static int load_proc(const char *name, void *dst, size_t dst_size) {
    SDL_FunctionPointer sym = SDL_GL_GetProcAddress(name);
    if (!sym || dst_size != sizeof(sym)) return 0;
    memcpy(dst, &sym, sizeof(sym));
    return 1;
}

#define LOAD_GL(field, symbol) \
    if (!load_proc(symbol, &(fns->field), sizeof(fns->field))) return -1

static int terma_gl_load_fns(TermaGlFns *fns) {
    memset(fns, 0, sizeof(*fns));
    LOAD_GL(create_shader, "glCreateShader");
    LOAD_GL(shader_source, "glShaderSource");
    LOAD_GL(compile_shader, "glCompileShader");
    LOAD_GL(get_shader_iv, "glGetShaderiv");
    LOAD_GL(delete_shader, "glDeleteShader");

    LOAD_GL(create_program, "glCreateProgram");
    LOAD_GL(attach_shader, "glAttachShader");
    LOAD_GL(link_program, "glLinkProgram");
    LOAD_GL(get_program_iv, "glGetProgramiv");
    LOAD_GL(delete_program, "glDeleteProgram");
    LOAD_GL(use_program, "glUseProgram");

    LOAD_GL(get_uniform_location, "glGetUniformLocation");
    LOAD_GL(uniform_1i, "glUniform1i");
    LOAD_GL(uniform_2f, "glUniform2f");
    LOAD_GL(uniform_4f, "glUniform4f");

    LOAD_GL(gen_vertex_arrays, "glGenVertexArrays");
    LOAD_GL(delete_vertex_arrays, "glDeleteVertexArrays");
    LOAD_GL(bind_vertex_array, "glBindVertexArray");

    LOAD_GL(gen_buffers, "glGenBuffers");
    LOAD_GL(delete_buffers, "glDeleteBuffers");
    LOAD_GL(bind_buffer, "glBindBuffer");
    LOAD_GL(buffer_data, "glBufferData");

    LOAD_GL(enable_vertex_attrib_array, "glEnableVertexAttribArray");
    LOAD_GL(vertex_attrib_pointer, "glVertexAttribPointer");
    LOAD_GL(vertex_attrib_divisor, "glVertexAttribDivisor");

    LOAD_GL(draw_arrays_instanced, "glDrawArraysInstanced");
    LOAD_GL(draw_arrays, "glDrawArrays");

    LOAD_GL(active_texture, "glActiveTexture");
    LOAD_GL(bind_texture, "glBindTexture");
    LOAD_GL(gen_textures, "glGenTextures");
    LOAD_GL(delete_textures, "glDeleteTextures");
    LOAD_GL(tex_image_2d, "glTexImage2D");
    LOAD_GL(tex_parameter_i, "glTexParameteri");
    LOAD_GL(pixel_store_i, "glPixelStorei");
    LOAD_GL(get_integer_v, "glGetIntegerv");
    LOAD_GL(get_error, "glGetError");

    LOAD_GL(viewport, "glViewport");
    LOAD_GL(clear_color, "glClearColor");
    LOAD_GL(clear, "glClear");
    LOAD_GL(enable, "glEnable");
    LOAD_GL(disable, "glDisable");
    LOAD_GL(blend_func_separate, "glBlendFuncSeparate");
    return 0;
}

#undef LOAD_GL

static GLuint terma_compile_shader(const TermaGlFns *gl, GLenum type, const char *src) {
    GLuint sh = gl->create_shader(type);
    if (!sh) return 0;
    gl->shader_source(sh, 1, &src, NULL);
    gl->compile_shader(sh);
    GLint ok = 0;
    gl->get_shader_iv(sh, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        gl->delete_shader(sh);
        return 0;
    }
    return sh;
}

static GLuint terma_link_program(const TermaGlFns *gl, const char *vs_src, const char *fs_src) {
    GLuint vs = terma_compile_shader(gl, GL_VERTEX_SHADER, vs_src);
    if (!vs) return 0;
    GLuint fs = terma_compile_shader(gl, GL_FRAGMENT_SHADER, fs_src);
    if (!fs) {
        gl->delete_shader(vs);
        return 0;
    }
    GLuint prog = gl->create_program();
    if (!prog) {
        gl->delete_shader(vs);
        gl->delete_shader(fs);
        return 0;
    }
    gl->attach_shader(prog, vs);
    gl->attach_shader(prog, fs);
    gl->link_program(prog);
    gl->delete_shader(vs);
    gl->delete_shader(fs);
    GLint ok = 0;
    gl->get_program_iv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        gl->delete_program(prog);
        return 0;
    }
    return prog;
}

static const char *QUAD_VS =
    "#version 330 core\n"
    "layout(location = 0) in vec2 aCorner;\n"
    "layout(location = 1) in vec4 aPosSize;\n"
    "layout(location = 2) in vec4 aColor;\n"
    "uniform vec2 uViewport;\n"
    "out vec4 vColor;\n"
    "void main() {\n"
    "    vec2 px = aPosSize.xy + aCorner * aPosSize.zw;\n"
    "    vec2 ndc = (px / uViewport) * 2.0 - 1.0;\n"
    "    gl_Position = vec4(ndc.x, -ndc.y, 0.0, 1.0);\n"
    "    vColor = aColor;\n"
    "}\n";

static const char *QUAD_FS =
    "#version 330 core\n"
    "in vec4 vColor;\n"
    "out vec4 FragColor;\n"
    "void main() {\n"
    "    FragColor = vColor;\n"
    "}\n";

static const char *GLYPH_VS =
    "#version 330 core\n"
    "layout(location = 0) in vec2 aCorner;\n"
    "layout(location = 1) in vec4 aPosSize;\n"
    "layout(location = 2) in vec4 aUvRect;\n"
    "layout(location = 3) in vec4 aColor;\n"
    "uniform vec2 uViewport;\n"
    "out vec2 vUv;\n"
    "out vec4 vColor;\n"
    "void main() {\n"
    "    vec2 px = aPosSize.xy + aCorner * aPosSize.zw;\n"
    "    vec2 ndc = (px / uViewport) * 2.0 - 1.0;\n"
    "    gl_Position = vec4(ndc.x, -ndc.y, 0.0, 1.0);\n"
    "    vUv = mix(aUvRect.xy, aUvRect.zw, aCorner);\n"
    "    vColor = aColor;\n"
    "}\n";

static const char *GLYPH_FS =
    "#version 330 core\n"
    "in vec2 vUv;\n"
    "in vec4 vColor;\n"
    "uniform sampler2D uAtlas;\n"
    "out vec4 FragColor;\n"
    "void main() {\n"
    "    float cov = texture(uAtlas, vUv).r;\n"
    "    FragColor = vec4(vColor.rgb, vColor.a * cov);\n"
    "}\n";

static const char *LOGO_VS =
    "#version 330 core\n"
    "layout(location = 0) in vec2 aCorner;\n"
    "uniform vec2 uViewport;\n"
    "uniform vec4 uRect;\n"
    "out vec2 vUv;\n"
    "void main() {\n"
    "    vec2 px = uRect.xy + aCorner * uRect.zw;\n"
    "    vec2 ndc = (px / uViewport) * 2.0 - 1.0;\n"
    "    gl_Position = vec4(ndc.x, -ndc.y, 0.0, 1.0);\n"
    "    vUv = aCorner;\n"
    "}\n";

static const char *LOGO_FS =
    "#version 330 core\n"
    "in vec2 vUv;\n"
    "uniform sampler2D uTex;\n"
    "out vec4 FragColor;\n"
    "void main() {\n"
    "    FragColor = texture(uTex, vUv);\n"
    "}\n";

void terma_gl_renderer_destroy(void *handle) {
    if (!handle) return;
    TermaGlRenderer *r = (TermaGlRenderer *)handle;
    if (SDL_GL_GetCurrentContext() != NULL) {
        if (r->quad_vao) r->gl.delete_vertex_arrays(1, &r->quad_vao);
        if (r->glyph_vao) r->gl.delete_vertex_arrays(1, &r->glyph_vao);
        if (r->logo_vao) r->gl.delete_vertex_arrays(1, &r->logo_vao);
        if (r->quad_inst_vbo) r->gl.delete_buffers(1, &r->quad_inst_vbo);
        if (r->glyph_inst_vbo) r->gl.delete_buffers(1, &r->glyph_inst_vbo);
        if (r->corner_vbo) r->gl.delete_buffers(1, &r->corner_vbo);
        if (r->quad_prog) r->gl.delete_program(r->quad_prog);
        if (r->glyph_prog) r->gl.delete_program(r->glyph_prog);
        if (r->logo_prog) r->gl.delete_program(r->logo_prog);
    }
    free(r);
}

int terma_gl_renderer_create(void **out_handle) {
    if (!out_handle || SDL_GL_GetCurrentContext() == NULL) return -1;

    TermaGlRenderer *r = (TermaGlRenderer *)calloc(1, sizeof(TermaGlRenderer));
    if (!r) return -1;

    if (terma_gl_load_fns(&r->gl) != 0) {
        free(r);
        return -1;
    }

    r->quad_prog = terma_link_program(&r->gl, QUAD_VS, QUAD_FS);
    r->glyph_prog = terma_link_program(&r->gl, GLYPH_VS, GLYPH_FS);
    r->logo_prog = terma_link_program(&r->gl, LOGO_VS, LOGO_FS);
    if (!r->quad_prog || !r->glyph_prog || !r->logo_prog) {
        terma_gl_renderer_destroy(r);
        return -1;
    }

    r->quad_u_viewport = r->gl.get_uniform_location(r->quad_prog, "uViewport");
    r->glyph_u_viewport = r->gl.get_uniform_location(r->glyph_prog, "uViewport");
    r->glyph_u_atlas = r->gl.get_uniform_location(r->glyph_prog, "uAtlas");
    r->logo_u_viewport = r->gl.get_uniform_location(r->logo_prog, "uViewport");
    r->logo_u_rect = r->gl.get_uniform_location(r->logo_prog, "uRect");
    r->logo_u_tex = r->gl.get_uniform_location(r->logo_prog, "uTex");

    static const float corners[12] = {
        0.0f, 0.0f,
        1.0f, 0.0f,
        1.0f, 1.0f,
        0.0f, 0.0f,
        1.0f, 1.0f,
        0.0f, 1.0f,
    };

    r->gl.gen_buffers(1, &r->corner_vbo);
    r->gl.bind_buffer(GL_ARRAY_BUFFER, r->corner_vbo);
    r->gl.buffer_data(GL_ARRAY_BUFFER, (GLsizeiptr)sizeof(corners), corners, GL_STATIC_DRAW);

    /* Quad VAO */
    r->gl.gen_vertex_arrays(1, &r->quad_vao);
    r->gl.bind_vertex_array(r->quad_vao);
    r->gl.bind_buffer(GL_ARRAY_BUFFER, r->corner_vbo);
    r->gl.enable_vertex_attrib_array(0);
    r->gl.vertex_attrib_pointer(0, 2, GL_FLOAT, GL_FALSE, 2 * sizeof(float), (const void *)0);

    r->gl.gen_buffers(1, &r->quad_inst_vbo);
    r->gl.bind_buffer(GL_ARRAY_BUFFER, r->quad_inst_vbo);
    r->gl.enable_vertex_attrib_array(1);
    r->gl.vertex_attrib_pointer(
        1, 4, GL_FLOAT, GL_FALSE, (GLsizei)sizeof(TermaQuadInstance),
        (const void *)offsetof(TermaQuadInstance, x)
    );
    r->gl.vertex_attrib_divisor(1, 1);
    r->gl.enable_vertex_attrib_array(2);
    r->gl.vertex_attrib_pointer(
        2, 4, GL_FLOAT, GL_FALSE, (GLsizei)sizeof(TermaQuadInstance),
        (const void *)offsetof(TermaQuadInstance, r)
    );
    r->gl.vertex_attrib_divisor(2, 1);

    /* Glyph VAO */
    r->gl.gen_vertex_arrays(1, &r->glyph_vao);
    r->gl.bind_vertex_array(r->glyph_vao);
    r->gl.bind_buffer(GL_ARRAY_BUFFER, r->corner_vbo);
    r->gl.enable_vertex_attrib_array(0);
    r->gl.vertex_attrib_pointer(0, 2, GL_FLOAT, GL_FALSE, 2 * sizeof(float), (const void *)0);

    r->gl.gen_buffers(1, &r->glyph_inst_vbo);
    r->gl.bind_buffer(GL_ARRAY_BUFFER, r->glyph_inst_vbo);
    r->gl.enable_vertex_attrib_array(1);
    r->gl.vertex_attrib_pointer(
        1, 4, GL_FLOAT, GL_FALSE, (GLsizei)sizeof(TermaGlyphInstance),
        (const void *)offsetof(TermaGlyphInstance, x)
    );
    r->gl.vertex_attrib_divisor(1, 1);
    r->gl.enable_vertex_attrib_array(2);
    r->gl.vertex_attrib_pointer(
        2, 4, GL_FLOAT, GL_FALSE, (GLsizei)sizeof(TermaGlyphInstance),
        (const void *)offsetof(TermaGlyphInstance, u0)
    );
    r->gl.vertex_attrib_divisor(2, 1);
    r->gl.enable_vertex_attrib_array(3);
    r->gl.vertex_attrib_pointer(
        3, 4, GL_FLOAT, GL_FALSE, (GLsizei)sizeof(TermaGlyphInstance),
        (const void *)offsetof(TermaGlyphInstance, r)
    );
    r->gl.vertex_attrib_divisor(3, 1);

    /* Logo VAO */
    r->gl.gen_vertex_arrays(1, &r->logo_vao);
    r->gl.bind_vertex_array(r->logo_vao);
    r->gl.bind_buffer(GL_ARRAY_BUFFER, r->corner_vbo);
    r->gl.enable_vertex_attrib_array(0);
    r->gl.vertex_attrib_pointer(0, 2, GL_FLOAT, GL_FALSE, 2 * sizeof(float), (const void *)0);

    r->gl.bind_vertex_array(0);
    r->gl.bind_buffer(GL_ARRAY_BUFFER, 0);

    *out_handle = r;
    return 0;
}

void terma_gl_begin_frame(void *handle, int32_t win_w, int32_t win_h) {
    if (!handle || win_w <= 0 || win_h <= 0) return;
    TermaGlRenderer *r = (TermaGlRenderer *)handle;
    r->gl.viewport(0, 0, (GLsizei)win_w, (GLsizei)win_h);
    r->gl.disable(GL_DEPTH_TEST);
    r->gl.enable(GL_BLEND);
    r->gl.blend_func_separate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
    r->gl.clear_color(0.0f, 0.0f, 0.0f, 0.0f);
    r->gl.clear(GL_COLOR_BUFFER_BIT);
}

void terma_gl_draw_quads(
    void *handle,
    int32_t win_w,
    int32_t win_h,
    const TermaQuadInstance *quads,
    size_t count
) {
    if (!handle || !quads || count == 0 || win_w <= 0 || win_h <= 0) return;
    TermaGlRenderer *r = (TermaGlRenderer *)handle;
    r->gl.use_program(r->quad_prog);
    r->gl.uniform_2f(r->quad_u_viewport, (float)win_w, (float)win_h);
    r->gl.bind_vertex_array(r->quad_vao);
    r->gl.bind_buffer(GL_ARRAY_BUFFER, r->quad_inst_vbo);
    r->gl.buffer_data(
        GL_ARRAY_BUFFER,
        (GLsizeiptr)(count * sizeof(TermaQuadInstance)),
        quads,
        GL_STREAM_DRAW
    );
    r->gl.draw_arrays_instanced(GL_TRIANGLES, 0, 6, (GLsizei)count);
}

void terma_gl_draw_glyphs(
    void *handle,
    int32_t win_w,
    int32_t win_h,
    uint32_t atlas_tex_id,
    const TermaGlyphInstance *glyphs,
    size_t count
) {
    if (!handle || !glyphs || count == 0 || atlas_tex_id == 0 || win_w <= 0 || win_h <= 0) return;
    TermaGlRenderer *r = (TermaGlRenderer *)handle;
    r->gl.use_program(r->glyph_prog);
    r->gl.uniform_2f(r->glyph_u_viewport, (float)win_w, (float)win_h);
    r->gl.uniform_1i(r->glyph_u_atlas, 0);
    r->gl.active_texture(GL_TEXTURE0);
    r->gl.bind_texture(GL_TEXTURE_2D, (GLuint)atlas_tex_id);
    r->gl.bind_vertex_array(r->glyph_vao);
    r->gl.bind_buffer(GL_ARRAY_BUFFER, r->glyph_inst_vbo);
    r->gl.buffer_data(
        GL_ARRAY_BUFFER,
        (GLsizeiptr)(count * sizeof(TermaGlyphInstance)),
        glyphs,
        GL_STREAM_DRAW
    );
    r->gl.draw_arrays_instanced(GL_TRIANGLES, 0, 6, (GLsizei)count);
}

void terma_gl_draw_logo(
    void *handle,
    int32_t win_w,
    int32_t win_h,
    uint32_t logo_tex_id,
    float x,
    float y,
    float w,
    float h
) {
    if (!handle || logo_tex_id == 0 || win_w <= 0 || win_h <= 0 || w <= 0.0f || h <= 0.0f) return;
    TermaGlRenderer *r = (TermaGlRenderer *)handle;
    r->gl.use_program(r->logo_prog);
    r->gl.uniform_2f(r->logo_u_viewport, (float)win_w, (float)win_h);
    r->gl.uniform_4f(r->logo_u_rect, x, y, w, h);
    r->gl.uniform_1i(r->logo_u_tex, 0);
    r->gl.active_texture(GL_TEXTURE0);
    r->gl.bind_texture(GL_TEXTURE_2D, (GLuint)logo_tex_id);
    r->gl.bind_vertex_array(r->logo_vao);
    r->gl.draw_arrays(GL_TRIANGLES, 0, 6);
}

uint32_t terma_gl_upload_rgba_texture(
    void *handle,
    uint32_t width,
    uint32_t height,
    const uint8_t *rgba
) {
    if (!handle || !rgba || width == 0 || height == 0 || SDL_GL_GetCurrentContext() == NULL) {
        return 0u;
    }
    TermaGlRenderer *r = (TermaGlRenderer *)handle;
    while (r->gl.get_error() != GL_NO_ERROR) {}

    GLuint tex = 0;
    r->gl.gen_textures(1, &tex);
    if (tex == 0) return 0u;

    GLint prev_tex = 0;
    GLint prev_align = 4;
    GLint prev_row_len = 0;
    r->gl.get_integer_v(GL_TEXTURE_BINDING_2D, &prev_tex);
    r->gl.get_integer_v(GL_UNPACK_ALIGNMENT, &prev_align);
    r->gl.get_integer_v(GL_UNPACK_ROW_LENGTH, &prev_row_len);

    r->gl.bind_texture(GL_TEXTURE_2D, tex);
    r->gl.pixel_store_i(GL_UNPACK_ALIGNMENT, 1);
    r->gl.pixel_store_i(GL_UNPACK_ROW_LENGTH, 0);
    r->gl.tex_parameter_i(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    r->gl.tex_parameter_i(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    r->gl.tex_parameter_i(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    r->gl.tex_parameter_i(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    r->gl.tex_image_2d(
        GL_TEXTURE_2D,
        0,
        GL_RGBA8,
        (GLsizei)width,
        (GLsizei)height,
        0,
        GL_RGBA,
        GL_UNSIGNED_BYTE,
        rgba
    );
    GLenum err = r->gl.get_error();

    r->gl.pixel_store_i(GL_UNPACK_ALIGNMENT, prev_align);
    r->gl.pixel_store_i(GL_UNPACK_ROW_LENGTH, prev_row_len);
    r->gl.bind_texture(GL_TEXTURE_2D, (GLuint)prev_tex);

    if (err != GL_NO_ERROR) {
        r->gl.delete_textures(1, &tex);
        return 0u;
    }
    return (uint32_t)tex;
}

void terma_gl_delete_texture(void *handle, uint32_t tex_id) {
    if (!handle || tex_id == 0 || SDL_GL_GetCurrentContext() == NULL) return;
    TermaGlRenderer *r = (TermaGlRenderer *)handle;
    GLuint tex = (GLuint)tex_id;
    r->gl.delete_textures(1, &tex);
}
