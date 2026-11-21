/*
 * Real Wayland client for the compositor's native portal-parent/activation tests.
 * Generate client-header + private-code for installed xdg-shell,
 * xdg-foreign-unstable-v2, xdg-activation-v1 and text-input-unstable-v3 XMLs,
 * then link these files with pkg-config --cflags --libs wayland-client xkbcommon.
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
 * --text-input opts into two independent real v3 editors (object 0=A, 1=B).
 * IM records are JSON after the "IM " prefix; all offsets are UTF-8 bytes.
 * im-enable <object> deliberately does not disable the other object, allowing
 * conflicting-enable assertions. im-switch <object> disables before enabling.
 * im-disable/im-destroy/im-create/im-state <object> control/query its lifecycle.
 * im-surrounding <object> <cursor> <anchor> <UTF-8 hex or -> initializes actual
 * editor contents/selection; im-selection <object> <cursor> <anchor> moves it.
 * im-cursor <object> <x> <y> <width> <height> and
 * im-content <object> <hints> <purpose> send the corresponding v1 state.
 * im-surrounding-none/im-cursor-none <object> test unsupported optional state.
 * IM mode applies real raw xkb keyboard input as well as v3 edit transactions;
 * it never generates candidate text or interprets a key as an IM commit.
 * DONE remains a display roundtrip barrier, not an asynchronous IM completion.
 * XDG_ACTIVATION_TOKEN is removed from the environment and consumed once, after
 * the initial buffer has been mapped; ACTIVATED_ENV records its roundtrip.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <inttypes.h>
#include <poll.h>
#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>
#include <xkbcommon/xkbcommon.h>
#include <xkbcommon/xkbcommon-keysyms.h>
#include "xdg-shell-client-protocol.h"
#include "xdg-foreign-unstable-v2-client-protocol.h"
#include "xdg-activation-v1-client-protocol.h"
#include "text-input-unstable-v3-client-protocol.h"

#define UNUSED __attribute__((unused))
#define WIDTH 160
#define HEIGHT 96
#define BUFFER_COUNT 3
#define CHILD_WIDTH 48
#define CHILD_HEIGHT 32
#define CURSOR_WIDTH 12
#define CURSOR_HEIGHT 8
#define IM_OBJECT_COUNT 2
#define IM_TEXT_CAPACITY 65536
#define IM_SURROUNDING_LIMIT 4000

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

struct editor {
    char value[IM_TEXT_CAPACITY];
    size_t length;
    size_t cursor;
    size_t anchor;
    char preedit[IM_TEXT_CAPACITY];
    int32_t preedit_cursor_begin;
    int32_t preedit_cursor_end;
    bool surrounding_supported;
    bool cursor_supported;
    int32_t rect_x;
    int32_t rect_y;
    int32_t rect_width;
    int32_t rect_height;
    uint32_t hints;
    uint32_t purpose;
    uint64_t revision;
};

struct text_input {
    struct client *client;
    struct zwp_text_input_v3 *handle;
    unsigned index;
    struct wl_surface *surface;
    bool enabled;
    bool state_dirty;
    bool surrounding_sent;
    bool cursor_sent;
    uint32_t commits;
    uint32_t change_cause;
    struct editor editor;
    struct {
        char preedit[IM_TEXT_CAPACITY];
        char commit[IM_TEXT_CAPACITY];
        int32_t cursor_begin;
        int32_t cursor_end;
        uint32_t before;
        uint32_t after;
        bool has_preedit;
        bool has_commit;
        bool has_delete;
    } pending;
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
    struct wl_surface *keyboard_focus;
    bool text_input_mode;
    struct zwp_text_input_manager_v3 *text_input_manager;
    struct text_input text_inputs[IM_OBJECT_COUNT];
    struct text_input *raw_editor;
    struct xkb_context *xkb_context;
    struct xkb_keymap *xkb_keymap;
    struct xkb_state *xkb_state;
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

static bool utf8_valid(const char *text, size_t length) {
    for (size_t i = 0; i < length;) {
        unsigned char first = (unsigned char)text[i++];
        if (first < 0x80) {
            if (first == 0) return false;
            continue;
        }
        unsigned continuation;
        uint32_t scalar;
        uint32_t minimum;
        if (first >= 0xc2 && first <= 0xdf) {
            continuation = 1; scalar = first & 0x1f; minimum = 0x80;
        } else if (first >= 0xe0 && first <= 0xef) {
            continuation = 2; scalar = first & 0x0f; minimum = 0x800;
        } else if (first >= 0xf0 && first <= 0xf4) {
            continuation = 3; scalar = first & 0x07; minimum = 0x10000;
        } else {
            return false;
        }
        if (continuation > length - i) return false;
        for (unsigned j = 0; j < continuation; ++j) {
            unsigned char next = (unsigned char)text[i++];
            if ((next & 0xc0) != 0x80) return false;
            scalar = (scalar << 6) | (next & 0x3f);
        }
        if (scalar < minimum || scalar > 0x10ffff || (scalar >= 0xd800 && scalar <= 0xdfff)) return false;
    }
    return true;
}

static bool utf8_boundary(const char *text, size_t length, size_t offset) {
    return offset <= length && (offset == length || ((unsigned char)text[offset] & 0xc0) != 0x80);
}

static size_t previous_scalar(const char *text, size_t offset) {
    if (offset == 0) return 0;
    do { --offset; } while (((unsigned char)text[offset] & 0xc0) == 0x80);
    return offset;
}

static size_t next_scalar(const char *text, size_t length, size_t offset) {
    if (offset == length) return length;
    do { ++offset; } while (offset < length && ((unsigned char)text[offset] & 0xc0) == 0x80);
    return offset;
}

static void copy_im_text(char *destination, const char *text) {
    if (!text) text = "";
    size_t length = strlen(text);
    if (length >= IM_TEXT_CAPACITY || !utf8_valid(text, length)) fail("invalid UTF-8 or oversized text-input event");
    memcpy(destination, text, length + 1);
}

static void json_string_part(const char *text, size_t length) {
    for (size_t i = 0; i < length; ++i) {
        unsigned char byte = (unsigned char)text[i];
        if (byte == '"' || byte == '\\') {
            putchar('\\'); putchar(byte);
        } else if (byte < 0x20) {
            printf("\\u%04x", (unsigned)byte);
        } else {
            putchar(byte);
        }
    }
}

static void json_string(const char *text) {
    putchar('"');
    json_string_part(text, strlen(text));
    putchar('"');
}

static void im_log_header(const struct text_input *input, const char *event) {
    printf("IM {\"event\":\"%s\",\"object\":%u,\"editor\":\"%c\"", event, input->index, 'A' + (int)input->index);
}

static void im_log_state(const struct text_input *input, const char *reason) {
    const struct editor *editor = &input->editor;
    size_t preedit_length = strlen(editor->preedit);
    int64_t display_cursor = editor->cursor;
    int64_t display_anchor = editor->anchor;
    if (preedit_length) {
        display_cursor = editor->preedit_cursor_begin < 0 ? -1 : (int64_t)editor->cursor + editor->preedit_cursor_begin;
        display_anchor = editor->preedit_cursor_end < 0 ? -1 : (int64_t)editor->cursor + editor->preedit_cursor_end;
    }
    im_log_header(input, "state");
    printf(",\"reason\":\"%s\",\"value\":", reason);
    json_string(editor->value);
    printf(",\"text\":\"");
    json_string_part(editor->value, editor->cursor);
    json_string_part(editor->preedit, preedit_length);
    json_string_part(editor->value + editor->cursor, editor->length - editor->cursor);
    printf("\",\"cursorBytes\":%zu,\"anchorBytes\":%zu,\"displayCursorBytes\":%" PRId64
        ",\"displayAnchorBytes\":%" PRId64 ",\"preedit\":",
        editor->cursor, editor->anchor, display_cursor, display_anchor);
    json_string(editor->preedit);
    printf(",\"preeditCursorBeginBytes\":%" PRId32 ",\"preeditCursorEndBytes\":%" PRId32
        ",\"revision\":%" PRIu64 ",\"commits\":%" PRIu32 ",\"enabled\":%s,\"entered\":%s"
        ",\"surroundingSupported\":%s,\"cursorSupported\":%s",
        editor->preedit_cursor_begin, editor->preedit_cursor_end, editor->revision, input->commits,
        input->enabled ? "true" : "false", input->surface ? "true" : "false",
        editor->surrounding_supported ? "true" : "false", editor->cursor_supported ? "true" : "false");
    printf(",\"hints\":%" PRIu32 ",\"purpose\":%" PRIu32
        ",\"cursorRect\":{\"x\":%" PRId32 ",\"y\":%" PRId32 ",\"width\":%" PRId32 ",\"height\":%" PRId32 "}}\n",
        editor->hints, editor->purpose, editor->rect_x, editor->rect_y, editor->rect_width, editor->rect_height);
}

static void im_clear_pending(struct text_input *input) {
    input->pending.preedit[0] = '\0';
    input->pending.commit[0] = '\0';
    input->pending.cursor_begin = 0;
    input->pending.cursor_end = 0;
    input->pending.before = 0;
    input->pending.after = 0;
    input->pending.has_preedit = false;
    input->pending.has_commit = false;
    input->pending.has_delete = false;
}

static void im_clear_preedit(struct text_input *input) {
    input->editor.preedit[0] = '\0';
    input->editor.preedit_cursor_begin = 0;
    input->editor.preedit_cursor_end = 0;
    im_clear_pending(input);
}

static void im_replace(struct text_input *input, size_t start, size_t end, const char *text) {
    struct editor *editor = &input->editor;
    size_t inserted = strlen(text);
    if (start > end || !utf8_boundary(editor->value, editor->length, start) ||
            !utf8_boundary(editor->value, editor->length, end) ||
            inserted >= IM_TEXT_CAPACITY - (editor->length - (end - start))) {
        fail("text-input edit exceeds editor or splits UTF-8");
    }
    if (start == end && inserted == 0) return;
    memmove(editor->value + start + inserted, editor->value + end, editor->length - end + 1);
    memcpy(editor->value + start, text, inserted);
    editor->length = editor->length - (end - start) + inserted;
    editor->cursor = start + inserted;
    editor->anchor = editor->cursor;
    ++editor->revision;
    input->state_dirty = true;
}

static void im_replace_selection(struct text_input *input, const char *text) {
    size_t start = input->editor.cursor < input->editor.anchor ? input->editor.cursor : input->editor.anchor;
    size_t end = input->editor.cursor > input->editor.anchor ? input->editor.cursor : input->editor.anchor;
    im_replace(input, start, end, text);
}

static bool im_surrounding_window(const struct editor *editor, size_t *start, size_t *end) {
    if (!editor->surrounding_supported) return false;
    size_t low = editor->cursor < editor->anchor ? editor->cursor : editor->anchor;
    size_t high = editor->cursor > editor->anchor ? editor->cursor : editor->anchor;
    if (high - low > IM_SURROUNDING_LIMIT) return false;
    size_t before = (IM_SURROUNDING_LIMIT - (high - low)) / 2;
    *start = low > before ? low - before : 0;
    while (!utf8_boundary(editor->value, editor->length, *start)) ++*start;
    *end = editor->length - *start > IM_SURROUNDING_LIMIT ? *start + IM_SURROUNDING_LIMIT : editor->length;
    while (!utf8_boundary(editor->value, editor->length, *end)) --*end;
    return true;
}

static void im_commit_state(struct text_input *input, bool enable) {
    struct editor *editor = &input->editor;
    size_t start = 0, end = 0;
    bool surrounding = im_surrounding_window(editor, &start, &end);
    bool reset = enable || (input->enabled &&
        (surrounding != input->surrounding_sent || editor->cursor_supported != input->cursor_sent));
    if (reset) {
        im_clear_preedit(input);
        zwp_text_input_v3_enable(input->handle);
        im_log_header(input, "enable"); puts("}");
        input->enabled = true;
        if (!input->client->raw_editor || input->client->raw_editor == input) input->client->raw_editor = input;
    }
    if (surrounding) {
        char text[IM_SURROUNDING_LIMIT + 1];
        memcpy(text, editor->value + start, end - start);
        text[end - start] = '\0';
        zwp_text_input_v3_set_surrounding_text(input->handle, text, editor->cursor - start, editor->anchor - start);
    }
    zwp_text_input_v3_set_text_change_cause(input->handle, input->change_cause);
    zwp_text_input_v3_set_content_type(input->handle, editor->hints, editor->purpose);
    if (editor->cursor_supported) {
        zwp_text_input_v3_set_cursor_rectangle(input->handle, editor->rect_x, editor->rect_y,
            editor->rect_width, editor->rect_height);
    }
    input->surrounding_sent = surrounding;
    input->cursor_sent = editor->cursor_supported;
    zwp_text_input_v3_commit(input->handle);
    ++input->commits;
    im_log_header(input, "client-commit");
    printf(",\"serial\":%" PRIu32 ",\"cause\":%" PRIu32 ",\"surrounding\":",
        input->commits, input->change_cause);
    if (surrounding) {
        putchar('"'); json_string_part(editor->value + start, end - start); putchar('"');
        printf(",\"cursorBytes\":%zu,\"anchorBytes\":%zu,\"windowStartBytes\":%zu",
            editor->cursor - start, editor->anchor - start, start);
    } else {
        printf("null");
    }
    puts("}");
    input->state_dirty = false;
    input->change_cause = ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD;
}

static void im_disable(struct text_input *input) {
    zwp_text_input_v3_disable(input->handle);
    zwp_text_input_v3_commit(input->handle);
    ++input->commits;
    input->enabled = false;
    if (input->client->raw_editor == input) input->client->raw_editor = NULL;
    im_clear_preedit(input);
    im_log_header(input, "disable");
    printf(",\"serial\":%" PRIu32 "}\n", input->commits);
}

static void text_input_enter(void *data, struct zwp_text_input_v3 *handle UNUSED, struct wl_surface *surface) {
    struct text_input *input = data;
    input->surface = surface;
    im_log_header(input, "enter");
    printf(",\"surface\":\"%s\"}\n", surface == input->client->surface ? "root" :
        surface == input->client->popup_surface ? "popup" : "other");
}

static void text_input_leave(void *data, struct zwp_text_input_v3 *handle UNUSED, struct wl_surface *surface UNUSED) {
    struct text_input *input = data;
    input->surface = NULL;
    input->enabled = false;
    if (input->client->raw_editor == input) input->client->raw_editor = NULL;
    im_clear_preedit(input);
    im_log_header(input, "leave"); puts("}");
    im_log_state(input, "leave");
}

static void text_input_preedit(void *data, struct zwp_text_input_v3 *handle UNUSED,
        const char *text, int32_t cursor_begin, int32_t cursor_end) {
    struct text_input *input = data;
    copy_im_text(input->pending.preedit, text);
    size_t length = strlen(input->pending.preedit);
    bool hidden = cursor_begin == -1 && cursor_end == -1;
    if (!hidden && (cursor_begin < 0 || cursor_end < 0 ||
            !utf8_boundary(input->pending.preedit, length, cursor_begin) ||
            !utf8_boundary(input->pending.preedit, length, cursor_end))) fail("preedit cursor splits UTF-8 or exceeds text");
    input->pending.cursor_begin = cursor_begin;
    input->pending.cursor_end = cursor_end;
    input->pending.has_preedit = true;
    im_log_header(input, "preedit");
    printf(",\"text\":"); json_string(input->pending.preedit);
    printf(",\"cursorBeginBytes\":%" PRId32 ",\"cursorEndBytes\":%" PRId32 "}\n", cursor_begin, cursor_end);
}

static void text_input_commit(void *data, struct zwp_text_input_v3 *handle UNUSED, const char *text) {
    struct text_input *input = data;
    copy_im_text(input->pending.commit, text);
    input->pending.has_commit = true;
    im_log_header(input, "commit");
    printf(",\"text\":"); json_string(input->pending.commit); puts("}");
}

static void text_input_delete(void *data, struct zwp_text_input_v3 *handle UNUSED, uint32_t before, uint32_t after) {
    struct text_input *input = data;
    input->pending.before = before;
    input->pending.after = after;
    input->pending.has_delete = true;
    im_log_header(input, "delete");
    printf(",\"beforeBytes\":%" PRIu32 ",\"afterBytes\":%" PRIu32 "}\n", before, after);
}

static void text_input_done(void *data, struct zwp_text_input_v3 *handle UNUSED, uint32_t serial) {
    struct text_input *input = data;
    struct editor *editor = &input->editor;
    editor->preedit[0] = '\0';
    editor->preedit_cursor_begin = 0;
    editor->preedit_cursor_end = 0;
    if (input->pending.has_delete) {
        size_t low = editor->cursor < editor->anchor ? editor->cursor : editor->anchor;
        size_t high = editor->cursor > editor->anchor ? editor->cursor : editor->anchor;
        size_t before = input->pending.before, after = input->pending.after;
        if (before > low || after > editor->length - high ||
                !utf8_boundary(editor->value, editor->length, low - before) ||
                !utf8_boundary(editor->value, editor->length, high + after)) fail("invalid text-input surrounding deletion");
        size_t cursor = editor->cursor, anchor = editor->anchor;
        if (after) im_replace(input, high, high + after, "");
        if (before) im_replace(input, low - before, low, "");
        editor->cursor = cursor - before;
        editor->anchor = anchor - before;
    }
    if (input->pending.has_commit) im_replace_selection(input, input->pending.commit);
    if (input->pending.has_preedit) {
        if (editor->cursor != editor->anchor) im_replace_selection(input, "");
        copy_im_text(editor->preedit, input->pending.preedit);
        editor->preedit_cursor_begin = input->pending.cursor_begin;
        editor->preedit_cursor_end = input->pending.cursor_end;
    }
    im_log_header(input, "done");
    printf(",\"serial\":%" PRIu32 ",\"expectedSerial\":%" PRIu32
        ",\"serialMatches\":%s,\"hadPreedit\":%s,\"hadCommit\":%s,\"hadDelete\":%s}\n",
        serial, input->commits, serial == input->commits ? "true" : "false",
        input->pending.has_preedit ? "true" : "false", input->pending.has_commit ? "true" : "false",
        input->pending.has_delete ? "true" : "false");
    im_clear_pending(input);
    im_log_state(input, "done");
    if (serial == input->commits && input->state_dirty && input->enabled && input->surface) {
        im_commit_state(input, false);
    }
}

static const struct zwp_text_input_v3_listener text_input_listener = {
    .enter = text_input_enter,
    .leave = text_input_leave,
    .preedit_string = text_input_preedit,
    .commit_string = text_input_commit,
    .delete_surrounding_text = text_input_delete,
    .done = text_input_done,
};

static void im_create(struct text_input *input) {
    input->handle = zwp_text_input_manager_v3_get_text_input(input->client->text_input_manager, input->client->seat);
    if (!input->handle) fail("cannot create text-input-v3 object");
    input->commits = 0;
    zwp_text_input_v3_add_listener(input->handle, &text_input_listener, input);
    im_log_header(input, "create"); puts("}");
}

static void im_destroy(struct text_input *input) {
    if (!input->handle) return;
    zwp_text_input_v3_destroy(input->handle);
    input->handle = NULL;
    input->surface = NULL;
    input->enabled = false;
    if (input->client->raw_editor == input) input->client->raw_editor = NULL;
    im_clear_preedit(input);
    im_log_header(input, "destroy"); puts("}");
}

static void im_raw_key(struct client *client, uint32_t key, uint32_t state) {
    struct text_input *input = client->raw_editor;
    if (!input || !client->xkb_state || !input->surface || input->surface != client->keyboard_focus) return;
    if (key > UINT32_MAX - 8) fail("raw keycode exceeds XKB range");
    xkb_keysym_t symbol = xkb_state_key_get_one_sym(client->xkb_state, key + 8);
    bool pressed = state == WL_KEYBOARD_KEY_STATE_PRESSED;
    uint64_t revision = input->editor.revision;
    struct editor *editor = &input->editor;
    bool shift = xkb_state_mod_name_is_active(client->xkb_state, XKB_MOD_NAME_SHIFT, XKB_STATE_MODS_EFFECTIVE) > 0;
    bool control = xkb_state_mod_name_is_active(client->xkb_state, XKB_MOD_NAME_CTRL, XKB_STATE_MODS_EFFECTIVE) > 0;
    bool alt = xkb_state_mod_name_is_active(client->xkb_state, XKB_MOD_NAME_ALT, XKB_STATE_MODS_EFFECTIVE) > 0;
    bool logo = xkb_state_mod_name_is_active(client->xkb_state, XKB_MOD_NAME_LOGO, XKB_STATE_MODS_EFFECTIVE) > 0;
    if (pressed && control && !alt && !logo && (symbol == XKB_KEY_a || symbol == XKB_KEY_A)) {
        im_clear_preedit(input);
        editor->cursor = editor->length;
        editor->anchor = 0;
        ++editor->revision;
        input->state_dirty = true;
    } else if (pressed && !control && !alt && !logo) {
        if (symbol == XKB_KEY_BackSpace || symbol == XKB_KEY_Delete || symbol == XKB_KEY_KP_Delete) {
            im_clear_preedit(input);
            if (editor->cursor != editor->anchor) {
                im_replace_selection(input, "");
            } else if (symbol == XKB_KEY_BackSpace && editor->cursor) {
                im_replace(input, previous_scalar(editor->value, editor->cursor), editor->cursor, "");
            } else if (symbol != XKB_KEY_BackSpace && editor->cursor < editor->length) {
                im_replace(input, editor->cursor, next_scalar(editor->value, editor->length, editor->cursor), "");
            }
        } else if (symbol == XKB_KEY_Left || symbol == XKB_KEY_Right || symbol == XKB_KEY_Home || symbol == XKB_KEY_End ||
                symbol == XKB_KEY_KP_Left || symbol == XKB_KEY_KP_Right || symbol == XKB_KEY_KP_Home || symbol == XKB_KEY_KP_End) {
            im_clear_preedit(input);
            size_t cursor = editor->cursor;
            if (symbol == XKB_KEY_Home || symbol == XKB_KEY_KP_Home) cursor = 0;
            else if (symbol == XKB_KEY_End || symbol == XKB_KEY_KP_End) cursor = editor->length;
            else if (symbol == XKB_KEY_Left || symbol == XKB_KEY_KP_Left) {
                cursor = !shift && cursor > editor->anchor ? editor->anchor : previous_scalar(editor->value, cursor);
            } else {
                cursor = !shift && cursor < editor->anchor ? editor->anchor : next_scalar(editor->value, editor->length, cursor);
            }
            if (editor->cursor != cursor || (!shift && editor->anchor != cursor)) {
                editor->cursor = cursor;
                if (!shift) editor->anchor = cursor;
                ++editor->revision;
                input->state_dirty = true;
            }
        } else {
            char text[128];
            int length = xkb_state_key_get_utf8(client->xkb_state, key + 8, text, sizeof(text));
            if (length >= (int)sizeof(text)) fail("raw XKB text exceeds buffer");
            if (symbol == XKB_KEY_Return || symbol == XKB_KEY_KP_Enter) {
                text[0] = '\n'; text[1] = '\0'; length = 1;
            }
            if (length > 0 && ((unsigned char)text[0] >= 0x20 || text[0] == '\n' || text[0] == '\t')) {
                if (!utf8_valid(text, length)) fail("XKB produced invalid UTF-8");
                im_clear_preedit(input);
                im_replace_selection(input, text);
            }
        }
    }
    im_log_header(input, "raw-key");
    printf(",\"evdevCode\":%" PRIu32 ",\"keysym\":%" PRIu32 ",\"pressed\":%s,\"applied\":%s}\n",
        key, symbol, pressed ? "true" : "false", revision != editor->revision ? "true" : "false");
    if (revision != editor->revision) {
        input->change_cause = ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER;
        im_log_state(input, "raw");
        if (input->enabled) im_commit_state(input, false);
    }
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

static void keyboard_keymap(void *data, struct wl_keyboard *keyboard UNUSED,
        uint32_t format, int32_t fd, uint32_t size) {
    struct client *client = data;
    if (!client->text_input_mode) {
        close(fd);
        return;
    }
    if (format != WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1 || size == 0) {
        close(fd);
        fail("text-input fixture requires a real XKB keymap");
    }
    char *text = mmap(NULL, size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (text == MAP_FAILED) fail("cannot map keyboard keymap");
    if (text[size - 1] != '\0') fail("keyboard keymap is not terminated");
    struct xkb_keymap *keymap = xkb_keymap_new_from_buffer(client->xkb_context, text, size - 1,
        XKB_KEYMAP_FORMAT_TEXT_V1, XKB_KEYMAP_COMPILE_NO_FLAGS);
    munmap(text, size);
    if (!keymap) fail("cannot parse real keyboard keymap");
    struct xkb_state *state = xkb_state_new(keymap);
    if (!state) fail("cannot create keyboard XKB state");
    xkb_state_unref(client->xkb_state);
    xkb_keymap_unref(client->xkb_keymap);
    client->xkb_keymap = keymap;
    client->xkb_state = state;
}

static void keyboard_enter(void *data, struct wl_keyboard *keyboard UNUSED,
        uint32_t serial, struct wl_surface *surface, struct wl_array *keys UNUSED) {
    struct client *client = data;
    client->keyboard_focus = surface;
    input_serial(client, serial);
}

static void keyboard_leave(void *data, struct wl_keyboard *keyboard UNUSED,
        uint32_t serial UNUSED, struct wl_surface *surface) {
    struct client *client = data;
    if (client->keyboard_focus == surface) client->keyboard_focus = NULL;
}

static void keyboard_key(void *data, struct wl_keyboard *keyboard UNUSED,
        uint32_t serial, uint32_t time UNUSED, uint32_t key, uint32_t state) {
    input_serial(data, serial);
    printf("KEY %u %u\n", key, state);
    if (((struct client *)data)->text_input_mode) im_raw_key(data, key, state);
}

static void keyboard_modifiers(void *data, struct wl_keyboard *keyboard UNUSED,
        uint32_t serial UNUSED, uint32_t depressed, uint32_t latched,
        uint32_t locked, uint32_t group) {
    struct client *client = data;
    if (client->xkb_state) xkb_state_update_mask(client->xkb_state, depressed, latched, locked, 0, 0, group);
}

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
        client->keyboard_focus = NULL;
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
    } else if (client->text_input_mode && !strcmp(interface, zwp_text_input_manager_v3_interface.name)) {
        client->text_input_manager = wl_registry_bind(registry, name, &zwp_text_input_manager_v3_interface, 1);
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

static const char *im_skip_spaces(const char *text) {
    while (*text == ' ' || *text == '\t') ++text;
    return text;
}

static bool im_parse_u32(const char **arguments, uint32_t *value) {
    const char *text = im_skip_spaces(*arguments);
    if (*text < '0' || *text > '9') return false;
    char *end;
    errno = 0;
    unsigned long parsed = strtoul(text, &end, 10);
    if (errno || parsed > UINT32_MAX || (*end && *end != ' ' && *end != '\t')) return false;
    *value = parsed;
    *arguments = im_skip_spaces(end);
    return true;
}

static bool im_parse_i32(const char **arguments, int32_t *value) {
    const char *text = im_skip_spaces(*arguments);
    if ((*text < '0' || *text > '9') && !(*text == '-' && text[1] >= '0' && text[1] <= '9')) return false;
    char *end;
    errno = 0;
    long parsed = strtol(text, &end, 10);
    if (errno || parsed < INT32_MIN || parsed > INT32_MAX || (*end && *end != ' ' && *end != '\t')) return false;
    *value = parsed;
    *arguments = im_skip_spaces(end);
    return true;
}

static int im_hex_digit(char byte) {
    if (byte >= '0' && byte <= '9') return byte - '0';
    if (byte >= 'a' && byte <= 'f') return byte - 'a' + 10;
    if (byte >= 'A' && byte <= 'F') return byte - 'A' + 10;
    return -1;
}

static bool im_set_surrounding(struct text_input *input, const char *arguments) {
    uint32_t cursor, anchor;
    if (!im_parse_u32(&arguments, &cursor) || !im_parse_u32(&arguments, &anchor)) return false;
    char text[IM_TEXT_CAPACITY];
    size_t hex_length = strlen(arguments);
    size_t length = !strcmp(arguments, "-") ? 0 : hex_length / 2;
    if (length >= sizeof(text) || (length && hex_length % 2) || (!length && strcmp(arguments, "-"))) return false;
    for (size_t i = 0; i < length; ++i) {
        int high = im_hex_digit(arguments[i * 2]), low = im_hex_digit(arguments[i * 2 + 1]);
        if (high < 0 || low < 0) return false;
        text[i] = (high << 4) | low;
    }
    text[length] = '\0';
    if (!utf8_valid(text, length) || !utf8_boundary(text, length, cursor) || !utf8_boundary(text, length, anchor)) return false;
    struct editor *editor = &input->editor;
    memcpy(editor->value, text, length + 1);
    editor->length = length;
    editor->cursor = cursor;
    editor->anchor = anchor;
    editor->surrounding_supported = true;
    ++editor->revision;
    im_clear_preedit(input);
    input->state_dirty = true;
    input->change_cause = ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER;
    return true;
}

static bool im_command(struct client *client, const char *line, struct text_input **report) {
    if (!client->text_input_mode) return false;
    const char *space = strchr(line, ' ');
    if (!space || space - line >= 32) return false;
    char operation[32];
    memcpy(operation, line, space - line);
    operation[space - line] = '\0';
    const char *arguments = im_skip_spaces(space);
    uint32_t index;
    if (!im_parse_u32(&arguments, &index) || index >= IM_OBJECT_COUNT) return false;
    struct text_input *input = &client->text_inputs[index];
    struct editor *editor = &input->editor;
    *report = input;
    if (!strcmp(operation, "im-state")) return !*arguments;
    if (!strcmp(operation, "im-create")) {
        if (*arguments || input->handle) return false;
        im_create(input);
        return true;
    }
    if (!input->handle) return false;
    if (!strcmp(operation, "im-enable") || !strcmp(operation, "im-switch")) {
        if (*arguments || !input->surface) return false;
        if (!strcmp(operation, "im-switch")) {
            for (unsigned i = 0; i < IM_OBJECT_COUNT; ++i) {
                struct text_input *other = &client->text_inputs[i];
                if (other->handle && other->enabled) im_disable(other);
            }
        }
        im_commit_state(input, true);
        return true;
    }
    if (!strcmp(operation, "im-disable")) {
        if (*arguments) return false;
        im_disable(input);
        return true;
    }
    if (!strcmp(operation, "im-destroy")) {
        if (*arguments) return false;
        im_destroy(input);
        return true;
    }
    bool reset = false;
    if (!strcmp(operation, "im-surrounding")) {
        if (!im_set_surrounding(input, arguments)) return false;
    } else if (!strcmp(operation, "im-selection")) {
        uint32_t cursor, anchor;
        if (!im_parse_u32(&arguments, &cursor) || !im_parse_u32(&arguments, &anchor) || *arguments ||
                !utf8_boundary(editor->value, editor->length, cursor) ||
                !utf8_boundary(editor->value, editor->length, anchor)) return false;
        im_clear_preedit(input);
        editor->cursor = cursor;
        editor->anchor = anchor;
        ++editor->revision;
        input->state_dirty = true;
        input->change_cause = ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER;
    } else if (!strcmp(operation, "im-cursor")) {
        int32_t x, y, width, height;
        if (!im_parse_i32(&arguments, &x) || !im_parse_i32(&arguments, &y) ||
                !im_parse_i32(&arguments, &width) || !im_parse_i32(&arguments, &height) ||
                *arguments || width < 0 || height < 0) return false;
        editor->rect_x = x;
        editor->rect_y = y;
        editor->rect_width = width;
        editor->rect_height = height;
        editor->cursor_supported = true;
        input->state_dirty = true;
    } else if (!strcmp(operation, "im-content")) {
        uint32_t hints, purpose;
        if (!im_parse_u32(&arguments, &hints) || !im_parse_u32(&arguments, &purpose) ||
                *arguments || hints > 0x3ff || purpose > ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_TERMINAL) return false;
        editor->hints = hints;
        editor->purpose = purpose;
        input->state_dirty = true;
        reset = true;
    } else if (!strcmp(operation, "im-surrounding-none") || !strcmp(operation, "im-cursor-none")) {
        if (*arguments) return false;
        if (!strcmp(operation, "im-surrounding-none")) editor->surrounding_supported = false;
        else editor->cursor_supported = false;
        input->state_dirty = true;
        reset = true;
    } else {
        return false;
    }
    if (input->enabled && input->surface) im_commit_state(input, reset);
    return true;
}

static void command(struct client *client, const char *line) {
    bool valid = true;
    bool report_subsurface = false;
    bool report_frames = false;
    const char *report_cursor = NULL;
    struct text_input *report_input = NULL;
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
    } else if (!strncmp(line, "im-", 3)) {
        valid = im_command(client, line, &report_input);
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
    if (client->text_input_mode && wl_display_roundtrip(client->display) < 0) fail("text-input acknowledgement roundtrip failed");
    if (report_input) im_log_state(report_input, !strncmp(line, "im-state ", 9) ? "query" : "command");
    if (report_subsurface) printf("SUBSURFACE -24 24 48 32\n");
    if (report_frames) printf("FRAMES %" PRIu64 "\n", client->frame_count);
    if (report_cursor) printf("CURSOR %s\n", report_cursor);
    printf("DONE %s\n", line);
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IOLBF, 0);
    const char *app_id = "uk.yurin.kons.PortalNativeFixture";
    bool no_stdin = false;
    bool text_input_mode = false;
    bool have_app_id = false;
    for (int i = 1; i < argc; ++i) {
        if (!strcmp(argv[i], "--no-stdin")) {
            no_stdin = true;
        } else if (!strcmp(argv[i], "--text-input")) {
            text_input_mode = true;
        } else if (!have_app_id && argv[i][0] != '-') {
            app_id = argv[i];
            have_app_id = true;
        } else {
            fail("usage: xdg-desktop-client [app-id] [--no-stdin] [--text-input]");
        }
    }
    const char *inherited_token = getenv("XDG_ACTIVATION_TOKEN");
    char *startup_token = inherited_token && inherited_token[0] ? strdup(inherited_token) : NULL;
    if (inherited_token && inherited_token[0] && !startup_token) fail("cannot copy activation token");
    unsetenv("XDG_ACTIVATION_TOKEN");
    unsetenv("DESKTOP_STARTUP_ID");
    struct client client = {
        .app_id = app_id,
        .text_input_mode = text_input_mode,
        .running = true,
        .want_mapped = true,
        .color = 0xff3765a8,
    };
    if (text_input_mode) {
        client.xkb_context = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
        if (!client.xkb_context) fail("cannot create XKB context");
    }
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
    if (text_input_mode) {
        if (!client.text_input_manager) fail("required text-input-v3 manager global missing");
        for (unsigned i = 0; i < IM_OBJECT_COUNT; ++i) {
            struct text_input *input = &client.text_inputs[i];
            input->client = &client;
            input->index = i;
            input->editor.surrounding_supported = true;
            input->editor.cursor_supported = true;
            input->editor.rect_x = 16;
            input->editor.rect_y = 20 + (int32_t)i * 36;
            input->editor.rect_width = 1;
            input->editor.rect_height = 20;
            im_create(input);
        }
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

    char line[IM_TEXT_CAPACITY * 2 + 128];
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
                    if (used + 1 >= (text_input_mode ? sizeof(line) : 1024)) fail("command too long");
                    line[used++] = input[i];
                }
            }
        }
    }

    if (client.pending_token) xdg_activation_token_v1_destroy(client.pending_token);
    if (text_input_mode) {
        for (unsigned i = 0; i < IM_OBJECT_COUNT; ++i) {
            im_log_state(&client.text_inputs[i], "final");
            im_destroy(&client.text_inputs[i]);
        }
    }
    destroy_surface(&client);
    destroy_buffers(client.buffers, BUFFER_COUNT);
    if (client.keyboard) wl_keyboard_release(client.keyboard);
    if (client.pointer) wl_pointer_release(client.pointer);
    if (client.text_input_manager) zwp_text_input_manager_v3_destroy(client.text_input_manager);
    xkb_state_unref(client.xkb_state);
    xkb_keymap_unref(client.xkb_keymap);
    xkb_context_unref(client.xkb_context);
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
