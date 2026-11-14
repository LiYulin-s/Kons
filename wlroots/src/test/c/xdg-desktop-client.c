/*
 * Real Wayland client for the compositor's native portal-parent/activation tests.
 * Generate client-header + private-code for installed xdg-shell,
 * xdg-foreign-unstable-v2 and xdg-activation-v1 XMLs, then link this file and
 * those protocol C files with pkg-config --cflags --libs wayland-client.
 *
 * stdout: HANDLE <handle>, INPUT <serial>, TOKEN <mode> <token>, READY <app-id>,
 * ACTIVATED_ENV <token>, SUBSURFACE -24 24 48 32, POPUP <x> <y> <width> <height>,
 * FRAME <count>, FRAMES <count>, CURSOR <mode>, and DONE <command> after a real
 * wl_display roundtrip barrier.
 * KEY <key> <state> follows INPUT for each real keyboard key event.
 * stdin: export, unexport, token valid|no-seat|no-source|bad-serial,
 * activate <token>, unmap, map, destroy-source, sync, title <text>, color <8hexargb>, pattern,
 * subsurface on|off, popup on|off, animate on|off, frames,
 * cursor red|green|hidden, quit.
 * Run two clients to forward an A-issued token to B's activate command.
 * Nothing synthesizes a client input serial: valid/no-source require an actual
 * seat enter/key/button event delivered by the compositor first.
 * Optional --no-stdin keeps a frontend-launched GUI alive with /dev/null stdin.
 * XDG_ACTIVATION_TOKEN is removed from the environment and consumed once, after
 * the initial buffer has been mapped; ACTIVATED_ENV records its roundtrip.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <inttypes.h>
#include <poll.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "xdg-foreign-unstable-v2-client-protocol.h"
#include "xdg-activation-v1-client-protocol.h"

#define UNUSED __attribute__((unused))
#define WIDTH 160
#define HEIGHT 96
#define BUFFER_COUNT 3
#define CHILD_WIDTH 48
#define CHILD_HEIGHT 32
#define CURSOR_WIDTH 12
#define CURSOR_HEIGHT 8

struct client;

struct shm_buffer {
    struct client *client;
    struct wl_buffer *buffer;
    uint32_t *pixels;
    size_t bytes;
    int32_t width;
    int32_t height;
    bool busy;
};

enum cursor_mode {
    CURSOR_DEFAULT,
    CURSOR_RED,
    CURSOR_GREEN,
    CURSOR_HIDDEN,
};

struct client {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_compositor *compositor;
    struct wl_subcompositor *subcompositor;
    struct wl_shm *shm;
    struct wl_seat *seat;
    struct wl_keyboard *keyboard;
    struct wl_pointer *pointer;
    struct xdg_wm_base *wm;
    struct zxdg_exporter_v2 *exporter;
    struct xdg_activation_v1 *activation;
    struct wl_surface *surface;
    struct xdg_surface *xdg_surface;
    struct xdg_toplevel *toplevel;
    struct shm_buffer buffers[BUFFER_COUNT];
    struct wl_surface *subsurface_surface;
    struct wl_subsurface *subsurface;
    struct shm_buffer subsurface_buffer;
    struct wl_surface *popup_surface;
    struct xdg_surface *popup_xdg_surface;
    struct xdg_popup *popup;
    struct shm_buffer popup_buffers[BUFFER_COUNT];
    int32_t popup_width;
    int32_t popup_height;
    bool popup_configured;
    bool popup_redraw;
    bool popup_mapped;
    struct wl_surface *cursor_surface;
    struct shm_buffer cursor_buffers[BUFFER_COUNT];
    enum cursor_mode cursor_mode;
    bool cursor_set;
    bool cursor_redraw;
    struct wl_callback *frame_callback;
    uint64_t frame_count;
    uint32_t color;
    bool pattern;
    bool animating;
    bool redraw;
    struct zxdg_exported_v2 *exported;
    struct xdg_activation_token_v1 *pending_token;
    const char *pending_mode;
    const char *app_id;
    struct wl_surface *pointer_focus;
    uint32_t pointer_enter_serial;
    bool has_pointer_enter;
    uint32_t serial;
    bool has_serial;
    bool configured;
    bool want_mapped;
    bool running;
    int exit_code;
};

static void render_pending(struct client *client);
static void destroy_cursor(struct client *client);
static void destroy_popup(struct client *client);
static void destroy_subsurface(struct client *client);

static void fail(const char *message) {
    fprintf(stderr, "xdg-desktop-client: %s\n", message);
    exit(1);
}

static void input_serial(struct client *client, uint32_t serial) {
    client->serial = serial;
    client->has_serial = true;
    printf("INPUT %u\n", serial);
}

static void forget_pointer_surface(struct client *client, struct wl_surface *surface) {
    if (client->pointer_focus == surface) {
        client->pointer_focus = NULL;
        client->has_pointer_enter = false;
        client->cursor_redraw = false;
    }
}

static void keyboard_keymap(void *data UNUSED, struct wl_keyboard *keyboard UNUSED,
        uint32_t format UNUSED, int32_t fd, uint32_t size UNUSED) {
    close(fd);
}

static void keyboard_enter(void *data, struct wl_keyboard *keyboard UNUSED,
        uint32_t serial, struct wl_surface *surface UNUSED, struct wl_array *keys UNUSED) {
    input_serial(data, serial);
}

static void keyboard_leave(void *data UNUSED, struct wl_keyboard *keyboard UNUSED,
        uint32_t serial UNUSED, struct wl_surface *surface UNUSED) {}

static void keyboard_key(void *data, struct wl_keyboard *keyboard UNUSED,
        uint32_t serial, uint32_t time UNUSED, uint32_t key, uint32_t state) {
    input_serial(data, serial);
    printf("KEY %u %u\n", key, state);
}

static void keyboard_modifiers(void *data UNUSED, struct wl_keyboard *keyboard UNUSED,
        uint32_t serial UNUSED, uint32_t depressed UNUSED, uint32_t latched UNUSED,
        uint32_t locked UNUSED, uint32_t group UNUSED) {}

static void keyboard_repeat(void *data UNUSED, struct wl_keyboard *keyboard UNUSED,
        int32_t rate UNUSED, int32_t delay UNUSED) {}

static const struct wl_keyboard_listener keyboard_listener = {
    .keymap = keyboard_keymap,
    .enter = keyboard_enter,
    .leave = keyboard_leave,
    .key = keyboard_key,
    .modifiers = keyboard_modifiers,
    .repeat_info = keyboard_repeat,
};

static void pointer_enter(void *data, struct wl_pointer *pointer UNUSED,
        uint32_t serial, struct wl_surface *surface, wl_fixed_t x UNUSED, wl_fixed_t y UNUSED) {
    struct client *client = data;
    client->pointer_focus = surface;
    client->pointer_enter_serial = serial;
    client->has_pointer_enter = true;
    input_serial(client, serial);
    if (client->cursor_set) {
        client->cursor_redraw = true;
        render_pending(client);
    }
}

static void pointer_leave(void *data, struct wl_pointer *pointer UNUSED,
        uint32_t serial UNUSED, struct wl_surface *surface) {
    forget_pointer_surface(data, surface);
}

static void pointer_motion(void *data UNUSED, struct wl_pointer *pointer UNUSED,
        uint32_t time UNUSED, wl_fixed_t x UNUSED, wl_fixed_t y UNUSED) {}

static void pointer_button(void *data, struct wl_pointer *pointer UNUSED,
        uint32_t serial, uint32_t time UNUSED, uint32_t button, uint32_t state) {
    input_serial(data, serial);
    printf("BUTTON %u %u\n", button, state);
}

static void pointer_axis(void *data UNUSED, struct wl_pointer *pointer UNUSED,
        uint32_t time UNUSED, uint32_t axis UNUSED, wl_fixed_t value UNUSED) {}

static void pointer_frame(void *data UNUSED, struct wl_pointer *pointer UNUSED) {}
static void pointer_source(void *data UNUSED, struct wl_pointer *pointer UNUSED, uint32_t source UNUSED) {}
static void pointer_stop(void *data UNUSED, struct wl_pointer *pointer UNUSED,
        uint32_t time UNUSED, uint32_t axis UNUSED) {}
static void pointer_discrete(void *data UNUSED, struct wl_pointer *pointer UNUSED,
        uint32_t axis UNUSED, int32_t discrete UNUSED) {}

static const struct wl_pointer_listener pointer_listener = {
    .enter = pointer_enter,
    .leave = pointer_leave,
    .motion = pointer_motion,
    .button = pointer_button,
    .axis = pointer_axis,
    .frame = pointer_frame,
    .axis_source = pointer_source,
    .axis_stop = pointer_stop,
    .axis_discrete = pointer_discrete,
};

static void seat_capabilities(void *data, struct wl_seat *seat, uint32_t capabilities) {
    struct client *client = data;
    if ((capabilities & WL_SEAT_CAPABILITY_KEYBOARD) && !client->keyboard) {
        client->keyboard = wl_seat_get_keyboard(seat);
        wl_keyboard_add_listener(client->keyboard, &keyboard_listener, client);
    } else if (!(capabilities & WL_SEAT_CAPABILITY_KEYBOARD) && client->keyboard) {
        wl_keyboard_release(client->keyboard);
        client->keyboard = NULL;
    }
    if ((capabilities & WL_SEAT_CAPABILITY_POINTER) && !client->pointer) {
        client->pointer = wl_seat_get_pointer(seat);
        wl_pointer_add_listener(client->pointer, &pointer_listener, client);
    } else if (!(capabilities & WL_SEAT_CAPABILITY_POINTER) && client->pointer) {
        wl_pointer_release(client->pointer);
        client->pointer = NULL;
        client->pointer_focus = NULL;
        client->has_pointer_enter = false;
        client->cursor_redraw = false;
    }
}

static void seat_name(void *data UNUSED, struct wl_seat *seat UNUSED, const char *name UNUSED) {}
static const struct wl_seat_listener seat_listener = { .capabilities = seat_capabilities, .name = seat_name };

static void wm_ping(void *data UNUSED, struct xdg_wm_base *wm, uint32_t serial) {
    xdg_wm_base_pong(wm, serial);
}
static const struct xdg_wm_base_listener wm_listener = { .ping = wm_ping };

static void registry_global(void *data, struct wl_registry *registry, uint32_t name,
        const char *interface, uint32_t version) {
    struct client *client = data;
    if (!strcmp(interface, wl_compositor_interface.name)) {
        client->compositor = wl_registry_bind(registry, name, &wl_compositor_interface, 4);
    } else if (!strcmp(interface, wl_subcompositor_interface.name)) {
        client->subcompositor = wl_registry_bind(registry, name, &wl_subcompositor_interface, 1);
    } else if (!strcmp(interface, wl_shm_interface.name)) {
        client->shm = wl_registry_bind(registry, name, &wl_shm_interface, 1);
    } else if (!strcmp(interface, wl_seat_interface.name)) {
        if (version < 5) fail("seat version 5 is required");
        client->seat = wl_registry_bind(registry, name, &wl_seat_interface, 5);
        wl_seat_add_listener(client->seat, &seat_listener, client);
    } else if (!strcmp(interface, xdg_wm_base_interface.name)) {
        client->wm = wl_registry_bind(registry, name, &xdg_wm_base_interface, 1);
        xdg_wm_base_add_listener(client->wm, &wm_listener, client);
    } else if (!strcmp(interface, zxdg_exporter_v2_interface.name)) {
        client->exporter = wl_registry_bind(registry, name, &zxdg_exporter_v2_interface, 1);
    } else if (!strcmp(interface, xdg_activation_v1_interface.name)) {
        client->activation = wl_registry_bind(registry, name, &xdg_activation_v1_interface, 1);
    }
}

static void registry_remove(void *data UNUSED, struct wl_registry *registry UNUSED, uint32_t name UNUSED) {}
static const struct wl_registry_listener registry_listener = {
    .global = registry_global, .global_remove = registry_remove,
};

static void buffer_release(void *data, struct wl_buffer *buffer UNUSED) {
    struct shm_buffer *released = data;
    released->busy = false;
    render_pending(released->client);
}
static const struct wl_buffer_listener buffer_listener = { .release = buffer_release };

static void destroy_buffer(struct shm_buffer *buffer) {
    if (buffer->buffer) wl_buffer_destroy(buffer->buffer);
    if (buffer->pixels) munmap(buffer->pixels, buffer->bytes);
    *buffer = (struct shm_buffer){0};
}

static void destroy_buffers(struct shm_buffer *buffers, size_t count) {
    for (size_t i = 0; i < count; ++i) destroy_buffer(&buffers[i]);
}

static void create_buffer(struct client *client, struct shm_buffer *buffer,
        int32_t width, int32_t height) {
    if (width <= 0 || height <= 0 || width > INT32_MAX / 4 ||
            height > INT32_MAX / (width * 4)) fail("invalid SHM buffer size");
    size_t bytes = (size_t)width * height * 4;
    int fd = memfd_create("kons-portal-native-client", MFD_CLOEXEC);
    if (fd < 0) fail("cannot allocate SHM backing");
    if (ftruncate(fd, (off_t)bytes) < 0) {
        close(fd);
        fail("cannot size SHM backing");
    }
    uint32_t *pixels = mmap(NULL, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (pixels == MAP_FAILED) {
        close(fd);
        fail("cannot map SHM backing");
    }
    struct wl_shm_pool *pool = wl_shm_create_pool(client->shm, fd, (int32_t)bytes);
    if (!pool) {
        munmap(pixels, bytes);
        close(fd);
        fail("cannot create SHM pool");
    }
    struct wl_buffer *native_buffer = wl_shm_pool_create_buffer(
        pool, 0, width, height, width * 4, WL_SHM_FORMAT_ARGB8888);
    wl_shm_pool_destroy(pool);
    close(fd);
    if (!native_buffer) {
        munmap(pixels, bytes);
        fail("cannot create SHM buffer");
    }
    *buffer = (struct shm_buffer){
        .client = client,
        .buffer = native_buffer,
        .pixels = pixels,
        .bytes = bytes,
        .width = width,
        .height = height,
    };
    wl_buffer_add_listener(buffer->buffer, &buffer_listener, buffer);
}

static struct shm_buffer *available_buffer(struct client *client,
        struct shm_buffer *buffers, size_t count, int32_t width, int32_t height) {
    struct shm_buffer *available = NULL;
    for (size_t i = 0; i < count; ++i) {
        if (buffers[i].busy) continue;
        if (buffers[i].buffer && buffers[i].width == width && buffers[i].height == height) {
            return &buffers[i];
        }
        if (!available) available = &buffers[i];
    }
    if (available) {
        destroy_buffer(available);
        create_buffer(client, available, width, height);
    }
    return available;
}

static void fill_buffer(struct shm_buffer *buffer, uint32_t color) {
    size_t count = (size_t)buffer->width * buffer->height;
    for (size_t i = 0; i < count; ++i) buffer->pixels[i] = color;
}

static void commit_buffer(struct wl_surface *surface, struct shm_buffer *buffer) {
    buffer->busy = true;
    wl_surface_attach(surface, buffer->buffer, 0, 0);
    wl_surface_damage_buffer(surface, 0, 0, buffer->width, buffer->height);
    wl_surface_commit(surface);
}

static void cancel_frame(struct client *client) {
    if (client->frame_callback) wl_callback_destroy(client->frame_callback);
    client->frame_callback = NULL;
}

static void frame_done(void *data, struct wl_callback *callback, uint32_t time UNUSED) {
    struct client *client = data;
    client->frame_callback = NULL;
    wl_callback_destroy(callback);
    printf("FRAME %" PRIu64 "\n", ++client->frame_count);
    if (client->animating && client->running && client->want_mapped && client->configured) {
        client->redraw = true;
        render_pending(client);
    }
}
static const struct wl_callback_listener frame_listener = { .done = frame_done };

static void render_root(struct client *client) {
    if (!client->surface || !client->want_mapped || !client->configured || !client->redraw) return;
    struct shm_buffer *buffer = available_buffer(client, client->buffers, BUFFER_COUNT, WIDTH, HEIGHT);
    if (!buffer) return;
    if (client->pattern) {
        const uint32_t colors[] = { 0xffff0000, 0xff00ff00, 0xff0000ff, 0xffffffff };
        for (int y = 0; y < HEIGHT; ++y) {
            for (int x = 0; x < WIDTH; ++x) {
                buffer->pixels[y * WIDTH + x] = colors[(y >= HEIGHT / 2) * 2 + (x >= WIDTH / 2)];
            }
        }
    } else {
        fill_buffer(buffer, client->color);
    }
    if (client->animating) {
        /* Leave every quadrant center untouched; only this root pixel alternates. */
        buffer->pixels[0] = client->frame_count & 1 ? 0xffffffff : 0xff000000;
        if (!client->frame_callback) {
            client->frame_callback = wl_surface_frame(client->surface);
            wl_callback_add_listener(client->frame_callback, &frame_listener, client);
        }
    }
    commit_buffer(client->surface, buffer);
    client->redraw = false;
}

static void render_popup(struct client *client) {
    if (!client->popup_surface || !client->popup_configured || !client->popup_redraw) return;
    struct shm_buffer *buffer = available_buffer(client, client->popup_buffers,
        BUFFER_COUNT, client->popup_width, client->popup_height);
    if (!buffer) return;
    fill_buffer(buffer, 0xffff00ff);
    xdg_surface_set_window_geometry(client->popup_xdg_surface, 0, 0,
        client->popup_width, client->popup_height);
    commit_buffer(client->popup_surface, buffer);
    client->popup_redraw = false;
    client->popup_mapped = true;
}

static void render_cursor(struct client *client) {
    if (!client->cursor_redraw || !client->pointer || !client->has_pointer_enter) return;
    if (client->cursor_mode == CURSOR_HIDDEN || client->cursor_mode == CURSOR_DEFAULT) {
        wl_pointer_set_cursor(client->pointer, client->pointer_enter_serial, NULL, 0, 0);
        if (client->cursor_surface) {
            wl_surface_attach(client->cursor_surface, NULL, 0, 0);
            wl_surface_commit(client->cursor_surface);
        }
    } else {
        struct shm_buffer *buffer = available_buffer(client, client->cursor_buffers,
            BUFFER_COUNT, CURSOR_WIDTH, CURSOR_HEIGHT);
        if (!buffer) return;
        fill_buffer(buffer, client->cursor_mode == CURSOR_RED ? 0xffff0000 : 0xff00ff00);
        if (!client->cursor_surface) {
            client->cursor_surface = wl_compositor_create_surface(client->compositor);
        }
        wl_pointer_set_cursor(client->pointer, client->pointer_enter_serial, client->cursor_surface, 3, 2);
        commit_buffer(client->cursor_surface, buffer);
    }
    client->cursor_redraw = false;
}

static void render_pending(struct client *client) {
    if (!client->running) return;
    render_root(client);
    render_popup(client);
    render_cursor(client);
}

static void surface_configure(void *data, struct xdg_surface *surface, uint32_t serial) {
    struct client *client = data;
    xdg_surface_ack_configure(surface, serial);
    client->configured = client->want_mapped;
    if (client->configured) {
        client->redraw = true;
        render_pending(client);
    }
}
static const struct xdg_surface_listener surface_listener = { .configure = surface_configure };

static void popup_surface_configure(void *data, struct xdg_surface *surface, uint32_t serial) {
    struct client *client = data;
    xdg_surface_ack_configure(surface, serial);
    client->popup_configured = true;
    client->popup_redraw = true;
    render_pending(client);
}
static const struct xdg_surface_listener popup_surface_listener = { .configure = popup_surface_configure };

static void popup_configure(void *data, struct xdg_popup *popup UNUSED,
        int32_t x, int32_t y, int32_t width, int32_t height) {
    struct client *client = data;
    client->popup_width = width;
    client->popup_height = height;
    printf("POPUP %d %d %d %d\n", x, y, width, height);
}

static void popup_done(void *data, struct xdg_popup *popup UNUSED) {
    destroy_popup(data);
}
static const struct xdg_popup_listener popup_listener = {
    .configure = popup_configure, .popup_done = popup_done,
};

static bool show_popup(struct client *client) {
    if (!client->surface || !client->want_mapped || !client->configured) return false;
    if (client->popup_surface) return true;
    client->popup_surface = wl_compositor_create_surface(client->compositor);
    client->popup_xdg_surface = xdg_wm_base_get_xdg_surface(client->wm, client->popup_surface);
    xdg_surface_add_listener(client->popup_xdg_surface, &popup_surface_listener, client);
    struct xdg_positioner *positioner = xdg_wm_base_create_positioner(client->wm);
    xdg_positioner_set_size(positioner, CHILD_WIDTH, CHILD_HEIGHT);
    xdg_positioner_set_anchor_rect(positioner, 0, 0, WIDTH, HEIGHT);
    xdg_positioner_set_anchor(positioner, XDG_POSITIONER_ANCHOR_BOTTOM_RIGHT);
    xdg_positioner_set_gravity(positioner, XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT);
    xdg_positioner_set_constraint_adjustment(positioner,
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_X | XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_Y |
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_FLIP_X | XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_FLIP_Y);
    client->popup = xdg_surface_get_popup(client->popup_xdg_surface, client->xdg_surface, positioner);
    xdg_popup_add_listener(client->popup, &popup_listener, client);
    xdg_positioner_destroy(positioner);
    wl_surface_commit(client->popup_surface);
    while (client->running && client->popup_surface && !client->popup_mapped) {
        if (wl_display_dispatch(client->display) < 0) fail("popup configure failed");
    }
    return client->popup_mapped;
}

static void destroy_popup(struct client *client) {
    forget_pointer_surface(client, client->popup_surface);
    if (client->popup) xdg_popup_destroy(client->popup);
    client->popup = NULL;
    if (client->popup_xdg_surface) xdg_surface_destroy(client->popup_xdg_surface);
    client->popup_xdg_surface = NULL;
    if (client->popup_surface) wl_surface_destroy(client->popup_surface);
    client->popup_surface = NULL;
    destroy_buffers(client->popup_buffers, BUFFER_COUNT);
    client->popup_width = 0;
    client->popup_height = 0;
    client->popup_configured = false;
    client->popup_redraw = false;
    client->popup_mapped = false;
}

static bool show_subsurface(struct client *client) {
    if (!client->surface || !client->want_mapped || !client->configured || !client->subcompositor) return false;
    if (client->subsurface_surface) return true;
    create_buffer(client, &client->subsurface_buffer, CHILD_WIDTH, CHILD_HEIGHT);
    fill_buffer(&client->subsurface_buffer, 0xffffff00);
    client->subsurface_surface = wl_compositor_create_surface(client->compositor);
    client->subsurface = wl_subcompositor_get_subsurface(
        client->subcompositor, client->subsurface_surface, client->surface);
    wl_subsurface_set_position(client->subsurface, -24, 24);
    /* The initial synchronized child commit and its position latch together. */
    commit_buffer(client->subsurface_surface, &client->subsurface_buffer);
    wl_surface_commit(client->surface);
    wl_subsurface_set_desync(client->subsurface);
    return true;
}

static void destroy_subsurface(struct client *client) {
    forget_pointer_surface(client, client->subsurface_surface);
    if (client->subsurface) {
        wl_subsurface_set_sync(client->subsurface);
        wl_surface_attach(client->subsurface_surface, NULL, 0, 0);
        wl_surface_commit(client->subsurface_surface);
        if (client->surface) wl_surface_commit(client->surface);
        wl_subsurface_destroy(client->subsurface);
    }
    client->subsurface = NULL;
    if (client->subsurface_surface) wl_surface_destroy(client->subsurface_surface);
    client->subsurface_surface = NULL;
    destroy_buffer(&client->subsurface_buffer);
}

static void destroy_cursor(struct client *client) {
    if (client->pointer && client->has_pointer_enter && client->cursor_set) {
        wl_pointer_set_cursor(client->pointer, client->pointer_enter_serial, NULL, 0, 0);
    }
    if (client->cursor_surface) wl_surface_destroy(client->cursor_surface);
    client->cursor_surface = NULL;
    destroy_buffers(client->cursor_buffers, BUFFER_COUNT);
    client->cursor_set = false;
    client->cursor_redraw = false;
    client->cursor_mode = CURSOR_DEFAULT;
}

static void toplevel_configure(void *data UNUSED, struct xdg_toplevel *toplevel UNUSED,
        int32_t width UNUSED, int32_t height UNUSED, struct wl_array *states UNUSED) {}
static void toplevel_close(void *data, struct xdg_toplevel *toplevel UNUSED) {
    ((struct client *)data)->running = false;
}
static const struct xdg_toplevel_listener toplevel_listener = {
    .configure = toplevel_configure, .close = toplevel_close,
};

static void exported_handle(void *data UNUSED, struct zxdg_exported_v2 *exported UNUSED,
        const char *handle) {
    printf("HANDLE %s\n", handle);
}
static const struct zxdg_exported_v2_listener exported_listener = { .handle = exported_handle };

static void export_surface(struct client *client) {
    if (client->exported) zxdg_exported_v2_destroy(client->exported);
    client->exported = zxdg_exporter_v2_export_toplevel(client->exporter, client->surface);
    zxdg_exported_v2_add_listener(client->exported, &exported_listener, client);
}

static void token_done(void *data, struct xdg_activation_token_v1 *token, const char *name) {
    struct client *client = data;
    printf("TOKEN %s %s\n", client->pending_mode, name);
    xdg_activation_token_v1_destroy(token);
    client->pending_token = NULL;
    client->pending_mode = NULL;
}
static const struct xdg_activation_token_v1_listener token_listener = { .done = token_done };

static bool request_token(struct client *client, const char *mode) {
    bool no_seat = !strcmp(mode, "no-seat");
    bool no_source = !strcmp(mode, "no-source");
    bool bad_serial = !strcmp(mode, "bad-serial");
    if (!no_seat && !no_source && !bad_serial && strcmp(mode, "valid")) return false;
    if (!client->surface || client->pending_token || (!no_seat && !bad_serial && !client->has_serial)) {
        fprintf(stderr, "token requires a live source, no pending token, and a real input/focus serial\n");
        return false;
    }
    client->pending_mode = no_seat ? "no-seat" : no_source ? "no-source" : bad_serial ? "bad-serial" : "valid";
    client->pending_token = xdg_activation_v1_get_activation_token(client->activation);
    xdg_activation_token_v1_add_listener(client->pending_token, &token_listener, client);
    if (!no_seat) {
        xdg_activation_token_v1_set_serial(client->pending_token,
            bad_serial ? UINT32_MAX : client->serial, client->seat);
    }
    if (!no_source) xdg_activation_token_v1_set_surface(client->pending_token, client->surface);
    xdg_activation_token_v1_set_app_id(client->pending_token, client->app_id);
    xdg_activation_token_v1_commit(client->pending_token);
    return true;
}

static void destroy_surface(struct client *client) {
    client->want_mapped = false;
    client->configured = false;
    client->redraw = false;
    client->animating = false;
    cancel_frame(client);
    destroy_popup(client);
    destroy_subsurface(client);
    destroy_cursor(client);
    forget_pointer_surface(client, client->surface);
    if (client->exported) zxdg_exported_v2_destroy(client->exported);
    client->exported = NULL;
    if (client->toplevel) xdg_toplevel_destroy(client->toplevel);
    client->toplevel = NULL;
    if (client->xdg_surface) xdg_surface_destroy(client->xdg_surface);
    client->xdg_surface = NULL;
    if (client->surface) wl_surface_destroy(client->surface);
    client->surface = NULL;
}

static bool parse_color(const char *text, uint32_t *color) {
    if (strlen(text) != 8) return false;
    uint32_t value = 0;
    for (size_t i = 0; i < 8; ++i) {
        unsigned digit;
        if (text[i] >= '0' && text[i] <= '9') digit = text[i] - '0';
        else if (text[i] >= 'a' && text[i] <= 'f') digit = text[i] - 'a' + 10;
        else if (text[i] >= 'A' && text[i] <= 'F') digit = text[i] - 'A' + 10;
        else return false;
        value = (value << 4) | digit;
    }
    *color = value;
    return true;
}

static bool set_cursor(struct client *client, const char *mode) {
    if (!client->pointer || !client->has_pointer_enter) {
        fprintf(stderr, "cursor requires a current real pointer-enter serial\n");
        return false;
    }
    if (!strcmp(mode, "red")) client->cursor_mode = CURSOR_RED;
    else if (!strcmp(mode, "green")) client->cursor_mode = CURSOR_GREEN;
    else if (!strcmp(mode, "hidden")) client->cursor_mode = CURSOR_HIDDEN;
    else return false;
    client->cursor_set = true;
    client->cursor_redraw = true;
    return true;
}

static void command(struct client *client, const char *line) {
    bool valid = true;
    bool report_subsurface = false;
    bool report_frames = false;
    const char *report_cursor = NULL;
    if (!strcmp(line, "quit")) {
        client->running = false;
    } else if (!strcmp(line, "export") && client->surface) {
        export_surface(client);
    } else if (!strcmp(line, "unexport")) {
        if (client->exported) zxdg_exported_v2_destroy(client->exported);
        client->exported = NULL;
    } else if (!strncmp(line, "token ", 6)) {
        valid = request_token(client, line + 6);
    } else if (!strncmp(line, "activate ", 9) && line[9] && client->surface) {
        xdg_activation_v1_activate(client->activation, line + 9, client->surface);
    } else if (!strcmp(line, "unmap") && client->surface) {
        client->want_mapped = false;
        client->configured = false;
        client->redraw = false;
        cancel_frame(client);
        destroy_popup(client);
        destroy_subsurface(client);
        destroy_cursor(client);
        forget_pointer_surface(client, client->surface);
        wl_surface_attach(client->surface, NULL, 0, 0);
        wl_surface_commit(client->surface);
    } else if (!strcmp(line, "map") && client->surface && !client->want_mapped) {
        client->want_mapped = true;
        xdg_toplevel_set_app_id(client->toplevel, client->app_id);
        xdg_toplevel_set_title(client->toplevel, client->app_id);
        xdg_surface_set_window_geometry(client->xdg_surface, 0, 0, WIDTH, HEIGHT);
        wl_surface_commit(client->surface);
    } else if (!strcmp(line, "destroy-source")) {
        destroy_surface(client);
    } else if (!strncmp(line, "color ", 6) && client->surface) {
        uint32_t color;
        valid = parse_color(line + 6, &color);
        if (valid) {
            client->color = color;
            client->pattern = false;
            client->redraw = true;
        }
    } else if (!strncmp(line, "title ", 6) && client->toplevel) {
        xdg_toplevel_set_title(client->toplevel, line + 6);
    } else if (!strcmp(line, "pattern") && client->surface) {
        client->pattern = true;
        client->redraw = true;
    } else if (!strcmp(line, "input-hole on") && client->surface) {
        struct wl_region *region = wl_compositor_create_region(client->compositor);
        wl_region_add(region, 0, 0, WIDTH, HEIGHT);
        wl_region_subtract(region, 32, 64, 16, 16);
        wl_surface_set_input_region(client->surface, region);
        wl_region_destroy(region);
        wl_surface_commit(client->surface);
    } else if (!strcmp(line, "input-hole off") && client->surface) {
        wl_surface_set_input_region(client->surface, NULL);
        wl_surface_commit(client->surface);
    } else if (!strcmp(line, "subsurface on")) {
        valid = show_subsurface(client);
        report_subsurface = valid;
    } else if (!strcmp(line, "subsurface off")) {
        destroy_subsurface(client);
    } else if (!strcmp(line, "popup on")) {
        valid = show_popup(client);
    } else if (!strcmp(line, "popup off")) {
        destroy_popup(client);
    } else if ((!strcmp(line, "animate on") || !strcmp(line, "animate off")) && client->surface) {
        client->animating = !strcmp(line, "animate on");
        if (!client->animating) cancel_frame(client);
        client->redraw = true;
    } else if (!strcmp(line, "frames")) {
        report_frames = true;
    } else if (!strncmp(line, "cursor ", 7)) {
        valid = set_cursor(client, line + 7);
        if (valid) report_cursor = line + 7;
    } else if (strcmp(line, "sync")) {
        valid = false;
    }
    if (valid) {
        render_pending(client);
        while (client->running &&
                ((client->redraw && client->configured && client->want_mapped) ||
                 (client->popup_redraw && client->popup_configured) || client->cursor_redraw)) {
            if (wl_display_dispatch(client->display) < 0) fail("buffer release dispatch failed");
        }
        if (report_cursor && !client->has_pointer_enter) {
            fprintf(stderr, "pointer left before cursor command could commit\n");
            valid = false;
        }
    }
    if (!valid) {
        fprintf(stderr, "invalid fixture command or state: %s\n", line);
        client->exit_code = 1;
        client->running = false;
        return;
    }
    if (wl_display_roundtrip(client->display) < 0) fail("command roundtrip failed");
    if (report_subsurface) printf("SUBSURFACE -24 24 48 32\n");
    if (report_frames) printf("FRAMES %" PRIu64 "\n", client->frame_count);
    if (report_cursor) printf("CURSOR %s\n", report_cursor);
    printf("DONE %s\n", line);
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IOLBF, 0);
    const char *app_id = "uk.yurin.kons.PortalNativeFixture";
    bool no_stdin = false;
    bool have_app_id = false;
    for (int i = 1; i < argc; ++i) {
        if (!strcmp(argv[i], "--no-stdin")) {
            no_stdin = true;
        } else if (!have_app_id && argv[i][0] != '-') {
            app_id = argv[i];
            have_app_id = true;
        } else {
            fail("usage: xdg-desktop-client [app-id] [--no-stdin]");
        }
    }
    const char *inherited_token = getenv("XDG_ACTIVATION_TOKEN");
    char *startup_token = inherited_token && inherited_token[0] ? strdup(inherited_token) : NULL;
    if (inherited_token && inherited_token[0] && !startup_token) fail("cannot copy activation token");
    unsetenv("XDG_ACTIVATION_TOKEN");
    unsetenv("DESKTOP_STARTUP_ID");
    struct client client = {
        .app_id = app_id,
        .running = true,
        .want_mapped = true,
        .color = 0xff3765a8,
    };
    client.display = wl_display_connect(NULL);
    if (!client.display) fail("cannot connect to WAYLAND_DISPLAY");
    client.registry = wl_display_get_registry(client.display);
    wl_registry_add_listener(client.registry, &registry_listener, &client);
    if (wl_display_roundtrip(client.display) < 0 || wl_display_roundtrip(client.display) < 0) {
        fail("registry roundtrip failed");
    }
    if (!client.compositor || !client.shm || !client.seat || !client.wm || !client.exporter || !client.activation) {
        fail("required compositor/shm/seat/xdg-shell/foreign-v2/activation-v1 global missing");
    }
    client.surface = wl_compositor_create_surface(client.compositor);
    client.xdg_surface = xdg_wm_base_get_xdg_surface(client.wm, client.surface);
    xdg_surface_add_listener(client.xdg_surface, &surface_listener, &client);
    client.toplevel = xdg_surface_get_toplevel(client.xdg_surface);
    xdg_toplevel_add_listener(client.toplevel, &toplevel_listener, &client);
    xdg_surface_set_window_geometry(client.xdg_surface, 0, 0, WIDTH, HEIGHT);
    xdg_toplevel_set_app_id(client.toplevel, client.app_id);
    xdg_toplevel_set_title(client.toplevel, client.app_id);
    wl_surface_commit(client.surface);
    export_surface(&client);
    while (!client.configured) {
        if (wl_display_dispatch(client.display) < 0) fail("initial configure failed");
    }
    if (wl_display_roundtrip(client.display) < 0) fail("initial map failed");
    if (startup_token) {
        xdg_activation_v1_activate(client.activation, startup_token, client.surface);
        if (wl_display_roundtrip(client.display) < 0) fail("environment activation roundtrip failed");
        printf("ACTIVATED_ENV %s\n", startup_token);
        free(startup_token);
    }
    printf("READY %s\n", client.app_id);

    char line[1024];
    size_t used = 0;
    while (client.running) {
        while (wl_display_prepare_read(client.display) != 0) {
            if (wl_display_dispatch_pending(client.display) < 0) fail("pending dispatch failed");
        }
        int flushed = wl_display_flush(client.display);
        if (flushed < 0 && errno != EAGAIN) {
            wl_display_cancel_read(client.display);
            fail("display flush failed");
        }
        struct pollfd fds[] = {
            { .fd = wl_display_get_fd(client.display), .events = POLLIN | (flushed < 0 ? POLLOUT : 0) },
            { .fd = STDIN_FILENO, .events = POLLIN },
        };
        int result = poll(fds, no_stdin ? 1 : 2, -1);
        if (result < 0) {
            wl_display_cancel_read(client.display);
            if (errno == EINTR) continue;
            fail("poll failed");
        }
        if (fds[0].revents & POLLIN) {
            if (wl_display_read_events(client.display) < 0) fail("display read failed");
        } else {
            wl_display_cancel_read(client.display);
        }
        if (fds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) fail("display disconnected");
        if (wl_display_dispatch_pending(client.display) < 0) fail("display dispatch failed");
        if (!no_stdin && (fds[1].revents & (POLLIN | POLLHUP))) {
            char input[256];
            ssize_t count = read(STDIN_FILENO, input, sizeof(input));
            if (count < 0) {
                if (errno == EINTR) continue;
                fail("stdin read failed");
            }
            if (count == 0) client.running = false;
            for (ssize_t i = 0; i < count && client.running; ++i) {
                if (input[i] == '\n') {
                    line[used] = '\0';
                    command(&client, line);
                    used = 0;
                } else {
                    if (used + 1 >= sizeof(line)) fail("command too long");
                    line[used++] = input[i];
                }
            }
        }
    }

    if (client.pending_token) xdg_activation_token_v1_destroy(client.pending_token);
    destroy_surface(&client);
    destroy_buffers(client.buffers, BUFFER_COUNT);
    if (client.keyboard) wl_keyboard_release(client.keyboard);
    if (client.pointer) wl_pointer_release(client.pointer);
    wl_seat_release(client.seat);
    xdg_activation_v1_destroy(client.activation);
    zxdg_exporter_v2_destroy(client.exporter);
    xdg_wm_base_destroy(client.wm);
    wl_shm_destroy(client.shm);
    if (client.subcompositor) wl_subcompositor_destroy(client.subcompositor);
    wl_compositor_destroy(client.compositor);
    wl_registry_destroy(client.registry);
    wl_display_flush(client.display);
    wl_display_disconnect(client.display);
    return client.exit_code;
}
