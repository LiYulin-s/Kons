/* Independent libpipewire/libspa consumer. Build with the installed
 * libpipewire-0.3 pkg-config cflags/libs; no Kons producer code is linked.
 * stdout is JSONL. --output is the first PPM's exact path; later selected
 * frames use PATH.frame-INDEX.ppm. Save the first/last frame and every format
 * generation's first frame. The inherited frontend FD is the ONLY remote.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <getopt.h>
#include <inttypes.h>
#include <limits.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include <pipewire/pipewire.h>
#include <spa/buffer/meta.h>
#include <spa/param/buffers.h>
#include <spa/param/video/format-utils.h>
#include <spa/pod/builder.h>
#include <spa/utils/result.h>

struct consumer {
    struct pw_main_loop *main_loop;
    struct pw_loop *loop;
    struct pw_context *context;
    struct pw_core *core;
    struct pw_registry *registry;
    struct pw_stream *stream;
    struct spa_hook core_listener, registry_listener, stream_listener;
    struct spa_source *timeout_timer, *slow_timer, *sigint_source, *sigterm_source;
    struct pw_buffer *held;
    int fd, sync_seq, exit_code, termination_signal;
    uint32_t target_id, width, height, generation, last_saved_generation;
    uint64_t serial, wanted_frames, frames, slow_ms, timeout_ms;
    uint64_t first_sequence, last_sequence, sequence_gaps, first_observed, last_observed;
    int64_t first_pts, last_pts;
    bool source_found, format_valid, connected, stopping, shutting_down;
    const char *output;
    char *ppm_path;
    uint8_t *rgb_row;
    size_t rgb_capacity;
    const char *reason;
};

static void json_string(const char *text)
{
    const unsigned char *p = (const unsigned char *)(text ? text : "");
    putchar('"');
    for (; *p; p++) {
        switch (*p) {
        case '"': fputs("\\\"", stdout); break;
        case '\\': fputs("\\\\", stdout); break;
        case '\n': fputs("\\n", stdout); break;
        case '\r': fputs("\\r", stdout); break;
        case '\t': fputs("\\t", stdout); break;
        default:
            if (*p < 0x20) printf("\\u%04x", *p);
            else putchar(*p);
        }
    }
    putchar('"');
}

static uint64_t monotonic_ns(void)
{
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now) < 0) return 0;
    return (uint64_t)now.tv_sec * UINT64_C(1000000000) + (uint64_t)now.tv_nsec;
}

static void finish(struct consumer *c, int code, const char *reason, const char *detail)
{
    if (c->stopping || c->shutting_down) return;
    c->stopping = true;
    c->exit_code = code;
    c->reason = reason;
    if (code) {
        fputs("{\"event\":\"error\",\"reason\":", stdout);
        json_string(reason);
        fputs(",\"message\":", stdout);
        json_string(detail);
        printf(",\"frames\":%" PRIu64 ",\"observed_ns\":%" PRIu64 "}\n", c->frames, monotonic_ns());
    }
    if (c->main_loop) pw_main_loop_quit(c->main_loop);
}

static bool number(const char *text, uint64_t maximum, uint64_t *result)
{
    char *end;
    unsigned long long value;
    if (!text || !*text || strspn(text, "0123456789") != strlen(text)) return false;
    errno = 0;
    value = strtoull(text, &end, 10);
    if (errno || *end || value > maximum) return false;
    *result = (uint64_t)value;
    return true;
}

static void field(const struct spa_dict *props, const char *key)
{
    const char *value = props ? spa_dict_lookup(props, key) : NULL;
    json_string(key);
    putchar(':');
    if (value) json_string(value); else fputs("null", stdout);
}

static void on_global(void *data, uint32_t id, uint32_t permissions, const char *type,
                      uint32_t version, const struct spa_dict *props)
{
    struct consumer *c = data;
    const char *serial_text = props ? spa_dict_lookup(props, PW_KEY_OBJECT_SERIAL) : NULL;
    uint64_t serial = 0;
    bool node = strcmp(type, PW_TYPE_INTERFACE_Node) == 0;
    bool target = node && number(serial_text, UINT64_MAX, &serial) && serial == c->serial;
    printf("{\"event\":\"global\",\"id\":%u,\"permissions\":%u,\"version\":%u,\"type\":", id, permissions, version);
    json_string(type);
    fputs(",\"properties\":{", stdout);
    field(props, PW_KEY_OBJECT_SERIAL); putchar(',');
    field(props, PW_KEY_NODE_NAME); putchar(',');
    field(props, PW_KEY_NODE_DESCRIPTION); putchar(',');
    field(props, PW_KEY_MEDIA_CLASS);
    printf("},\"target\":%s}\n", target ? "true" : "false");
    if (target) {
        if (c->source_found && c->target_id != id) {
            finish(c, 2, "duplicate-serial", "Two visible nodes have the requested object.serial");
            return;
        }
        c->source_found = true;
        c->target_id = id;
        printf("{\"event\":\"source\",\"serial\":%" PRIu64 ",\"node_id\":%u}\n", c->serial, id);
    }
}

static void on_global_remove(void *data, uint32_t id)
{
    struct consumer *c = data;
    printf("{\"event\":\"global-removed\",\"id\":%u}\n", id);
    if (c->source_found && id == c->target_id) {
        printf("{\"event\":\"source-removed\",\"serial\":%" PRIu64 ",\"node_id\":%u}\n", c->serial, id);
        finish(c, 2, "source-removed", "The selected node was removed; serial targeting must not reconnect elsewhere");
    }
}

static const struct pw_registry_events registry_events = {
    PW_VERSION_REGISTRY_EVENTS,
    .global = on_global,
    .global_remove = on_global_remove,
};

static void on_state(void *data, enum pw_stream_state old, enum pw_stream_state state, const char *error)
{
    struct consumer *c = data;
    if (c->shutting_down) return;
    fputs("{\"event\":\"stream-state\",\"old\":", stdout);
    json_string(pw_stream_state_as_string(old));
    fputs(",\"state\":", stdout);
    json_string(pw_stream_state_as_string(state));
    fputs(",\"error\":", stdout);
    if (error) json_string(error); else fputs("null", stdout);
    printf(",\"observed_ns\":%" PRIu64 "}\n", monotonic_ns());
    if (state == PW_STREAM_STATE_ERROR) finish(c, 2, "stream-error", error);
    else if (state == PW_STREAM_STATE_UNCONNECTED && c->connected)
        finish(c, 2, "stream-disconnected", "The selected stream disconnected");
}

static void on_param(void *data, uint32_t id, const struct spa_pod *param)
{
    struct consumer *c = data;
    uint8_t storage[1024];
    struct spa_pod_builder builder = SPA_POD_BUILDER_INIT(storage, sizeof(storage));
    const struct spa_pod *params[2];
    struct spa_video_info parsed = {0};
    uint64_t stride, size;
    int result;
    if (c->stopping || id != SPA_PARAM_Format) return;
    if (!param) {
        c->format_valid = false;
        printf("{\"event\":\"format-cleared\",\"generation\":%u}\n", c->generation);
        return;
    }
    result = spa_format_video_parse(param, &parsed);
    if (result < 0 || parsed.media_type != SPA_MEDIA_TYPE_video ||
        parsed.media_subtype != SPA_MEDIA_SUBTYPE_raw || parsed.info.raw.format != SPA_VIDEO_FORMAT_BGRA ||
        parsed.info.raw.framerate.num != 30 || parsed.info.raw.framerate.denom != 1 ||
        parsed.info.raw.interlace_mode != SPA_VIDEO_INTERLACE_MODE_PROGRESSIVE ||
        parsed.info.raw.views > 1 || (parsed.info.raw.flags & SPA_VIDEO_FLAG_MODIFIER)) {
        finish(c, 2, "invalid-format", "libspa did not parse progressive, single-view video/raw BGRA at 30/1 without a modifier");
        return;
    }
    stride = (uint64_t)parsed.info.raw.size.width * 4;
    size = stride * parsed.info.raw.size.height;
    if (!stride || !parsed.info.raw.size.height || stride > INT32_MAX || size > INT32_MAX) {
        finish(c, 2, "invalid-dimensions", "Negotiated dimensions cannot be represented by ParamBuffers");
        return;
    }
    c->width = parsed.info.raw.size.width;
    c->height = parsed.info.raw.size.height;
    c->format_valid = true;
    c->generation++;
    printf("{\"event\":\"format\",\"generation\":%u,\"media_type\":\"video\",\"media_subtype\":\"raw\","
           "\"format\":\"BGRA\",\"format_id\":%u,\"width\":%u,\"height\":%u,\"framerate\":[30,1],"
           "\"minimum_stride\":%" PRIu64 ",\"minimum_bytes\":%" PRIu64 ",\"observed_ns\":%" PRIu64 "}\n",
           c->generation, parsed.info.raw.format, c->width, c->height, stride, size, monotonic_ns());
    params[0] = spa_pod_builder_add_object(&builder,
        SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
        SPA_PARAM_BUFFERS_buffers, SPA_POD_CHOICE_RANGE_Int(4, 2, 16),
        SPA_PARAM_BUFFERS_blocks, SPA_POD_Int(1),
        SPA_PARAM_BUFFERS_size, SPA_POD_Int((int32_t)size),
        SPA_PARAM_BUFFERS_stride, SPA_POD_Int((int32_t)stride),
        SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int((1 << SPA_DATA_MemPtr) | (1 << SPA_DATA_MemFd)));
    params[1] = spa_pod_builder_add_object(&builder,
        SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
        SPA_PARAM_META_type, SPA_POD_Id(SPA_META_Header),
        SPA_PARAM_META_size, SPA_POD_Int((int32_t)sizeof(struct spa_meta_header)));
    result = pw_stream_update_params(c->stream, params, 2);
    if (result < 0) finish(c, 2, "buffer-negotiation", spa_strerror(result));
}

static const char *save_ppm(struct consumer *c, const uint8_t *pixels, uint32_t stride)
{
    const char *path = c->output;
    size_t row_size = (size_t)c->width * 3;
    uint8_t *row;
    FILE *file = NULL;
    bool failed = false;
    if (c->frames != 1) {
        size_t path_capacity = strlen(c->output) + 64;
        if (!c->ppm_path && !(c->ppm_path = malloc(path_capacity))) goto error;
        snprintf(c->ppm_path, path_capacity, "%s.frame-%06" PRIu64 ".ppm", c->output, c->frames);
        path = c->ppm_path;
    }
    if (c->rgb_capacity < row_size) {
        row = realloc(c->rgb_row, row_size);
        if (!row) goto error;
        c->rgb_row = row;
        c->rgb_capacity = row_size;
    }
    row = c->rgb_row;
    file = fopen(path, "wb");
    if (!file) goto error;
    if (fprintf(file, "P6\n%u %u\n255\n", c->width, c->height) < 0) failed = true;
    for (uint32_t y = 0; y < c->height && !failed; y++) {
        const uint8_t *source = pixels + (size_t)y * stride;
        for (uint32_t x = 0; x < c->width; x++) {
            row[x * 3] = source[x * 4 + 2];
            row[x * 3 + 1] = source[x * 4 + 1];
            row[x * 3 + 2] = source[x * 4];
        }
        if (fwrite(row, (size_t)c->width * 3, 1, file) != 1) failed = true;
    }
    if (fclose(file) != 0) failed = true;
    file = NULL;
    if (failed) goto error;
    return path;
error:
    if (file) fclose(file);
    finish(c, 2, "ppm-write", "Could not write selected frame PPM");
    return NULL;
}

static void rgba(const uint8_t *pixel)
{
    printf("[%u,%u,%u,%u]", pixel[2], pixel[1], pixel[0], pixel[3]);
}

static bool consume_frame(struct consumer *c, struct pw_buffer *pw_buffer)
{
    struct spa_buffer *buffer = pw_buffer->buffer;
    struct spa_data *block;
    struct spa_chunk *chunk;
    const struct spa_meta_header *header;
    const uint8_t *pixels;
    uint64_t required, now, hash = UINT64_C(14695981039346656037), sequence_delta = 0;
    int64_t pts_delta = 0;
    uint32_t offset;
    const char *ppm = NULL;
    bool save;
    if (!c->format_valid || !buffer || buffer->n_datas != 1 || !buffer->datas || !buffer->metas) {
        finish(c, 2, "invalid-buffer", "Expected one raw BGRA data block after format negotiation");
        return false;
    }
    block = &buffer->datas[0];
    chunk = block->chunk;
    header = spa_buffer_find_meta_data(buffer, SPA_META_Header, sizeof(*header));
    if (!header || !chunk || !block->data || !block->maxsize ||
        !(block->flags & SPA_DATA_FLAG_READABLE) ||
        (block->type != SPA_DATA_MemPtr && block->type != SPA_DATA_MemFd)) {
        finish(c, 2, "unreadable-buffer", "Missing mapped readable MemPtr/MemFd, chunk, or complete SPA_META_Header");
        return false;
    }
    if (chunk->stride <= 0 || (uint64_t)chunk->stride < (uint64_t)c->width * 4 ||
        (chunk->flags & (SPA_CHUNK_FLAG_CORRUPTED | SPA_CHUNK_FLAG_EMPTY)) ||
        (header->flags & (SPA_META_HEADER_FLAG_CORRUPTED | SPA_META_HEADER_FLAG_HEADER | SPA_META_HEADER_FLAG_GAP))) {
        finish(c, 2, "invalid-chunk", "Corrupt/empty frame or stride smaller than a BGRA row");
        return false;
    }
    /* SPA permits an offset modulo maxsize. This consumer requires a contiguous
     * complete image: unlike an audio ring, a video plane may not wrap. */
    offset = chunk->offset % block->maxsize;
    required = (uint64_t)(c->height - 1) * (uint32_t)chunk->stride + (uint64_t)c->width * 4;
    if (chunk->size > block->maxsize || required > chunk->size ||
        required > (uint64_t)block->maxsize - offset || chunk->size > block->maxsize - offset) {
        finish(c, 2, "out-of-bounds", "Chunk offset, size, stride and dimensions exceed the mapped data plane");
        return false;
    }
    now = monotonic_ns();
    if (!now || header->pts == SPA_TIME_INVALID || header->pts < 0 ||
        (uint64_t)header->pts > now || now - (uint64_t)header->pts > c->timeout_ms * UINT64_C(1000000)) {
        finish(c, 2, "invalid-pts", "Header PTS is not a recent CLOCK_MONOTONIC timestamp in nanoseconds");
        return false;
    }
    if (c->frames) {
        if (header->seq <= c->last_sequence || header->pts <= c->last_pts) {
            finish(c, 2, "nonmonotonic-header", "Header sequence and PTS must both increase, including across resize");
            return false;
        }
        sequence_delta = header->seq - c->last_sequence;
        pts_delta = header->pts - c->last_pts;
        c->sequence_gaps += sequence_delta - 1;
    } else {
        c->first_sequence = header->seq;
        c->first_pts = header->pts;
        c->first_observed = now;
    }
    pixels = (const uint8_t *)block->data + offset;
    for (uint32_t y = 0; y < c->height; y++) {
        const uint8_t *row = pixels + (size_t)y * (uint32_t)chunk->stride;
        for (uint64_t x = 0; x < (uint64_t)c->width * 4; x++) {
            hash ^= row[x];
            hash *= UINT64_C(1099511628211);
        }
    }
    c->frames++;
    c->last_sequence = header->seq;
    c->last_pts = header->pts;
    c->last_observed = now;
    save = c->frames == 1 || c->frames == c->wanted_frames || c->last_saved_generation != c->generation;
    if (save) {
        ppm = save_ppm(c, pixels, (uint32_t)chunk->stride);
        if (!ppm) return false;
        c->last_saved_generation = c->generation;
    }
    printf("{\"event\":\"frame\",\"index\":%" PRIu64 ",\"serial\":%" PRIu64 ",\"generation\":%u,"
           "\"width\":%u,\"height\":%u,\"stride\":%d,\"data_type\":%u,\"data_flags\":%u,\"maxsize\":%u,"
           "\"mapoffset\":%u,\"chunk_offset\":%u,\"effective_offset\":%u,\"chunk_size\":%u,\"required_bytes\":%" PRIu64 ","
           "\"chunk_flags\":%d,\"header_flags\":%u,\"header_offset\":%u,\"dts_offset\":%" PRId64 ","
           "\"sequence\":%" PRIu64 ",\"sequence_delta\":%" PRIu64 ",\"pts_ns\":%" PRId64 ","
           "\"pts_delta_ns\":%" PRId64 ",\"observed_ns\":%" PRIu64 ",\"age_ns\":%" PRIu64 ","
           "\"bgra_fnv1a64\":\"%016" PRIx64 "\",\"rgba_samples\":[",
           c->frames, c->serial, c->generation, c->width, c->height, chunk->stride, block->type, block->flags,
           block->maxsize, block->mapoffset, chunk->offset, offset, chunk->size, required, chunk->flags,
           header->flags, header->offset, header->dts_offset, header->seq, sequence_delta, header->pts,
           pts_delta, now, now - (uint64_t)header->pts, hash);
    rgba(pixels); putchar(',');
    rgba(pixels + (size_t)(c->height / 2) * (uint32_t)chunk->stride + (size_t)(c->width / 2) * 4); putchar(',');
    rgba(pixels + (size_t)(c->height - 1) * (uint32_t)chunk->stride + (size_t)(c->width - 1) * 4);
    fputs("],\"ppm\":", stdout);
    if (ppm) json_string(ppm); else fputs("null", stdout);
    fputs("}\n", stdout);
    return true;
}

static void on_process(void *data);

static void return_held(struct consumer *c)
{
    struct pw_buffer *buffer = c->held;
    int result;
    if (!buffer) return;
    c->held = NULL;
    result = pw_stream_queue_buffer(c->stream, buffer);
    printf("{\"event\":\"buffer-returned\",\"after_frame\":%" PRIu64 ",\"observed_ns\":%" PRIu64 "}\n", c->frames, monotonic_ns());
    if (result < 0) finish(c, 2, "queue-error", spa_strerror(result));
    else if (c->frames >= c->wanted_frames) finish(c, 0, "frames-complete", NULL);
}

static void on_slow_timer(void *data, uint64_t expirations)
{
    struct consumer *c = data;
    (void)expirations;
    if (c->stopping) return;
    return_held(c);
    if (!c->stopping) on_process(c);
}

static void on_process(void *data)
{
    struct consumer *c = data;
    struct pw_buffer *buffer;
    struct timespec delay;
    if (c->stopping || c->held) return;
    buffer = pw_stream_dequeue_buffer(c->stream);
    if (!buffer) return;
    if (!consume_frame(c, buffer)) {
        pw_stream_queue_buffer(c->stream, buffer);
        return;
    }
    c->held = buffer;
    if (c->slow_ms) {
        delay.tv_sec = (time_t)(c->slow_ms / 1000);
        delay.tv_nsec = (long)(c->slow_ms % 1000) * 1000000;
        if (pw_loop_update_timer(c->loop, c->slow_timer, &delay, NULL, false) < 0)
            finish(c, 2, "slow-timer", "Could not arm the nonblocking slow-consumer timer");
        else printf("{\"event\":\"buffer-held\",\"after_frame\":%" PRIu64 ",\"slow_ms\":%" PRIu64 ",\"observed_ns\":%" PRIu64 "}\n",
                    c->frames, c->slow_ms, monotonic_ns());
    } else return_held(c);
}

static void on_remove_buffer(void *data, struct pw_buffer *buffer)
{
    struct consumer *c = data;
    if (c->held == buffer) {
        struct timespec disabled = {0};
        c->held = NULL;
        pw_loop_update_timer(c->loop, c->slow_timer, &disabled, NULL, false);
        printf("{\"event\":\"held-buffer-removed\",\"after_frame\":%" PRIu64 "}\n", c->frames);
        if (c->frames >= c->wanted_frames) finish(c, 0, "frames-complete", NULL);
    }
}

static const struct pw_stream_events stream_events = {
    PW_VERSION_STREAM_EVENTS,
    .state_changed = on_state,
    .param_changed = on_param,
    .remove_buffer = on_remove_buffer,
    .process = on_process,
};

static void on_done(void *data, uint32_t id, int seq)
{
    struct consumer *c = data;
    uint8_t storage[1024];
    struct spa_pod_builder builder = SPA_POD_BUILDER_INIT(storage, sizeof(storage));
    struct spa_rectangle preferred = SPA_RECTANGLE(640, 480), minimum = SPA_RECTANGLE(1, 1), maximum = SPA_RECTANGLE(16384, 16384);
    struct spa_fraction rate = SPA_FRACTION(30, 1);
    const struct spa_pod *params[1];
    int result;
    if (id != PW_ID_CORE || seq != c->sync_seq || c->connected || c->stopping) return;
    printf("{\"event\":\"registry-ready\",\"serial\":%" PRIu64 ",\"source_visible\":%s}\n", c->serial, c->source_found ? "true" : "false");
    if (!c->source_found) {
        finish(c, 2, "source-not-visible", "Requested object.serial is not visible through the inherited frontend remote");
        return;
    }
    params[0] = spa_pod_builder_add_object(&builder,
        SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat,
        SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video),
        SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw),
        SPA_FORMAT_VIDEO_format, SPA_POD_Id(SPA_VIDEO_FORMAT_BGRA),
        SPA_FORMAT_VIDEO_size, SPA_POD_CHOICE_RANGE_Rectangle(&preferred, &minimum, &maximum),
        SPA_FORMAT_VIDEO_framerate, SPA_POD_Fraction(&rate));
    c->connected = true;
    result = pw_stream_connect(c->stream, PW_DIRECTION_INPUT, PW_ID_ANY,
        PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS | PW_STREAM_FLAG_NO_CONVERT | PW_STREAM_FLAG_DONT_RECONNECT,
        params, 1);
    if (result < 0) finish(c, 2, "stream-connect", spa_strerror(result));
}

static void on_core_error(void *data, uint32_t id, int seq, int res, const char *message)
{
    struct consumer *c = data;
    printf("{\"event\":\"core-error\",\"id\":%u,\"sequence\":%d,\"result\":%d,\"message\":", id, seq, res);
    json_string(message);
    fputs("}\n", stdout);
    finish(c, 2, "core-error", message);
}

static void on_core_info(void *data, const struct pw_core_info *info)
{
    (void)data;
    printf("{\"event\":\"core-info\",\"id\":%u,\"cookie\":%u,\"name\":", info->id, info->cookie);
    json_string(info->name);
    fputs(",\"version\":", stdout);
    json_string(info->version);
    printf(",\"observed_ns\":%" PRIu64 "}\n", monotonic_ns());
}

static const struct pw_core_events core_events = {
    PW_VERSION_CORE_EVENTS,
    .info = on_core_info,
    .done = on_done,
    .error = on_core_error,
};

static void on_timeout(void *data, uint64_t expirations)
{
    (void)expirations;
    finish(data, 2, "timeout", "Bounded consumer deadline elapsed before all requested frames arrived");
}

static void on_signal(void *data, int signal_number)
{
    struct consumer *c = data;
    if (c->stopping || c->shutting_down) return;
    c->termination_signal = signal_number;
    finish(c, 2, "interrupted", "Consumer received a termination signal");
}

int main(int argc, char **argv)
{
    struct consumer c = {.fd = -1, .target_id = PW_ID_ANY, .exit_code = 2, .timeout_ms = 30000, .reason = "setup-error"};
    static const struct option options[] = {
        {"fd", required_argument, NULL, 'f'}, {"serial", required_argument, NULL, 's'},
        {"frames", required_argument, NULL, 'n'}, {"output", required_argument, NULL, 'o'},
        {"slow-ms", required_argument, NULL, 'l'}, {"timeout-ms", required_argument, NULL, 't'},
        {"help", no_argument, NULL, 'h'}, {0}
    };
    uint64_t value;
    int option, result;
    char serial_text[32];
    struct timespec timeout;
    sigset_t termination_signals;
    struct sockaddr_storage address;
    socklen_t address_size = sizeof(address);
    bool initialized = false;
    setvbuf(stdout, NULL, _IOLBF, 0);
    opterr = 0;
    while ((option = getopt_long(argc, argv, "", options, NULL)) != -1) {
        switch (option) {
        case 'f': if (!number(optarg, INT_MAX, &value)) goto usage; c.fd = (int)value; break;
        case 's': if (!number(optarg, UINT64_MAX, &c.serial) || !c.serial) goto usage; break;
        case 'n': if (!number(optarg, UINT64_MAX, &c.wanted_frames) || !c.wanted_frames) goto usage; break;
        case 'o': c.output = optarg; break;
        case 'l': if (!number(optarg, 60000, &c.slow_ms)) goto usage; break;
        case 't': if (!number(optarg, 3600000, &c.timeout_ms) || !c.timeout_ms) goto usage; break;
        case 'h':
            fputs("pipewire-consumer --fd=FD --serial=UINT64 --frames=N --output=PATH [--slow-ms=N] [--timeout-ms=N]\n", stdout);
            return 0;
        default: goto usage;
        }
    }
    if (optind != argc || c.fd < 0 || !c.serial || !c.wanted_frames || !c.output || !*c.output) goto usage;
    /* SPA's signalfd registration blocks only the registering thread. Mask
     * before PipeWire can create workers so they inherit it too; otherwise a
     * process-directed SIGTERM can bypass the loop and skip resource cleanup. */
    sigemptyset(&termination_signals);
    sigaddset(&termination_signals, SIGINT);
    sigaddset(&termination_signals, SIGTERM);
    if (sigprocmask(SIG_BLOCK, &termination_signals, NULL) < 0) {
        finish(&c, 2, "signal-mask", strerror(errno));
        goto cleanup;
    }
    if (fcntl(c.fd, F_GETFD) < 0 || getsockname(c.fd, (struct sockaddr *)&address, &address_size) < 0 || address.ss_family != AF_UNIX) {
        finish(&c, 2, "invalid-remote-fd", "--fd must name the inherited OpenPipeWireRemote Unix socket, not a socket path");
        goto cleanup;
    }
    printf("{\"event\":\"connecting\",\"fd\":%d,\"serial\":%" PRIu64 ",\"frames\":%" PRIu64 ","
           "\"slow_ms\":%" PRIu64 ",\"timeout_ms\":%" PRIu64 ",\"remote\":\"inherited-frontend-fd\",\"ordinary_socket_fallback\":false}\n",
           c.fd, c.serial, c.wanted_frames, c.slow_ms, c.timeout_ms);
    pw_init(NULL, NULL);
    initialized = true;
    c.main_loop = pw_main_loop_new(NULL);
    if (!c.main_loop) { finish(&c, 2, "main-loop", strerror(errno)); goto cleanup; }
    c.loop = pw_main_loop_get_loop(c.main_loop);
    c.context = pw_context_new(c.loop, pw_properties_new(PW_KEY_APP_NAME, "Kons independent portal media fixture", NULL), 0);
    if (!c.context) { finish(&c, 2, "context", strerror(errno)); goto cleanup; }
    c.core = pw_context_connect_fd(c.context, c.fd, NULL, 0);
    c.fd = -1; /* connect_fd owns it, including on connection failure. */
    if (!c.core) { finish(&c, 2, "connect-fd", strerror(errno)); goto cleanup; }
    pw_core_add_listener(c.core, &c.core_listener, &core_events, &c);
    c.registry = pw_core_get_registry(c.core, PW_VERSION_REGISTRY, 0);
    if (!c.registry) { finish(&c, 2, "registry", strerror(errno)); goto cleanup; }
    pw_registry_add_listener(c.registry, &c.registry_listener, &registry_events, &c);
    snprintf(serial_text, sizeof(serial_text), "%" PRIu64, c.serial);
    c.stream = pw_stream_new(c.core, "Kons restricted portal consumer",
        pw_properties_new(PW_KEY_MEDIA_TYPE, "Video", PW_KEY_MEDIA_CATEGORY, "Capture", PW_KEY_MEDIA_ROLE, "Screen",
                          PW_KEY_TARGET_OBJECT, serial_text, NULL));
    if (!c.stream) { finish(&c, 2, "stream", strerror(errno)); goto cleanup; }
    pw_stream_add_listener(c.stream, &c.stream_listener, &stream_events, &c);
    c.timeout_timer = pw_loop_add_timer(c.loop, on_timeout, &c);
    c.slow_timer = pw_loop_add_timer(c.loop, on_slow_timer, &c);
    c.sigint_source = pw_loop_add_signal(c.loop, SIGINT, on_signal, &c);
    c.sigterm_source = pw_loop_add_signal(c.loop, SIGTERM, on_signal, &c);
    if (!c.timeout_timer || !c.slow_timer || !c.sigint_source || !c.sigterm_source) {
        finish(&c, 2, "loop-source", "Could not install timeout, buffer-return and termination sources");
        goto cleanup;
    }
    timeout.tv_sec = (time_t)(c.timeout_ms / 1000);
    timeout.tv_nsec = (long)(c.timeout_ms % 1000) * 1000000;
    result = pw_loop_update_timer(c.loop, c.timeout_timer, &timeout, NULL, false);
    if (result < 0) { finish(&c, 2, "deadline", spa_strerror(result)); goto cleanup; }
    c.sync_seq = pw_core_sync(c.core, PW_ID_CORE, 0);
    if (c.sync_seq < 0) { finish(&c, 2, "registry-sync", spa_strerror(c.sync_seq)); goto cleanup; }
    result = pw_main_loop_run(c.main_loop);
    if (result < 0) finish(&c, 2, "loop-error", spa_strerror(result));
cleanup:
    c.shutting_down = true;
    if (c.stream) {
        if (c.held) { pw_stream_queue_buffer(c.stream, c.held); c.held = NULL; }
        pw_stream_disconnect(c.stream);
        spa_hook_remove(&c.stream_listener);
        pw_stream_destroy(c.stream);
    }
    if (c.registry) { spa_hook_remove(&c.registry_listener); pw_proxy_destroy((struct pw_proxy *)c.registry); }
    if (c.core) { spa_hook_remove(&c.core_listener); pw_core_disconnect(c.core); }
    if (c.loop) {
        if (c.timeout_timer) pw_loop_destroy_source(c.loop, c.timeout_timer);
        if (c.slow_timer) pw_loop_destroy_source(c.loop, c.slow_timer);
        if (c.sigint_source) pw_loop_destroy_source(c.loop, c.sigint_source);
        if (c.sigterm_source) pw_loop_destroy_source(c.loop, c.sigterm_source);
    }
    if (c.context) pw_context_destroy(c.context);
    if (c.main_loop) pw_main_loop_destroy(c.main_loop);
    if (c.fd >= 0) close(c.fd);
    free(c.ppm_path);
    free(c.rgb_row);
    if (initialized) pw_deinit();
    printf("{\"event\":\"summary\",\"ok\":%s,\"reason\":", c.exit_code == 0 ? "true" : "false");
    json_string(c.reason);
    printf(",\"serial\":%" PRIu64 ",\"source_node_id\":%u,\"frames\":%" PRIu64 ",\"requested_frames\":%" PRIu64 ","
           "\"format_generations\":%u,\"first_sequence\":%" PRIu64 ",\"last_sequence\":%" PRIu64 ","
           "\"sequence_gaps\":%" PRIu64 ",\"first_pts_ns\":%" PRId64 ",\"last_pts_ns\":%" PRId64 ","
           "\"first_observed_ns\":%" PRIu64 ",\"last_observed_ns\":%" PRIu64 ","
           "\"termination_signal\":%d,\"ordinary_socket_fallback\":false}\n",
           c.serial, c.target_id, c.frames, c.wanted_frames, c.generation, c.first_sequence, c.last_sequence,
           c.sequence_gaps, c.first_pts, c.last_pts, c.first_observed, c.last_observed, c.termination_signal);
    return c.exit_code;
usage:
    fputs("{\"event\":\"error\",\"reason\":\"arguments\",\"message\":\"Required: --fd=FD --serial=UINT64 --frames=N --output=PATH; optional --slow-ms=N --timeout-ms=N\"}\n", stdout);
    return 64;
}
