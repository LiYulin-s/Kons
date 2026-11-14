/* Independent sandbox-side libspa reader. Its sole remote is the frontend FD.
 * Registry visibility is audited against the selected node and this client's
 * own input node, while a second live host-authorized capture is kept running.
 * stdout is JSONL; the parent exports saved PPMs without a filesystem grant.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <getopt.h>
#include <inttypes.h>
#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
#include <gio/gio.h>
#include <pipewire/pipewire.h>
#include <spa/buffer/meta.h>
#include <spa/param/buffers.h>
#include <spa/param/video/format-utils.h>
#include <spa/pod/builder.h>

struct visible_node { uint32_t id; uint64_t serial; };
struct reader {
    struct pw_main_loop *main;
    struct pw_context *context;
    struct pw_core *core;
    struct pw_registry *registry;
    struct pw_stream *stream;
    struct spa_hook core_hook, registry_hook, stream_hook;
    struct spa_source *deadline;
    struct visible_node nodes[512];
    size_t node_count;
    uint32_t node, forbidden_node, width, height, format_count, rgb;
    uint64_t serial, forbidden_serial, wanted, frames, first_seq, last_seq;
    int64_t first_pts, last_pts;
    int fd, sync_seq, result;
    bool found, connected, format_valid, stopped, closing, audit_ok;
    const char *output;
    gchar *first_hash, *last_hash;
    guint8 *row;
    size_t row_capacity;
};

static void string(const char *value)
{
    putchar('"');
    for (const unsigned char *p = (const unsigned char *)(value ? value : ""); *p; p++) {
        if (*p == '"' || *p == '\\') { putchar('\\'); putchar(*p); }
        else if (*p < 0x20) printf("\\u%04x", *p);
        else putchar(*p);
    }
    putchar('"');
}

static void fail(struct reader *r, const char *message)
{
    if (r->stopped || r->closing) return;
    r->stopped = true;
    r->result = 2;
    fputs("{\"event\":\"error\",\"component\":\"restricted-consumer\",\"message\":", stdout);
    string(message);
    fputs("}\n", stdout);
    if (r->main) pw_main_loop_quit(r->main);
}

static bool integer(const char *text, uint64_t maximum, uint64_t *value)
{
    char *end;
    if (!text || !*text || strspn(text, "0123456789") != strlen(text)) return false;
    errno = 0;
    unsigned long long parsed = strtoull(text, &end, 10);
    if (errno || *end || parsed > maximum) return false;
    *value = parsed;
    return true;
}

static void global(void *data, uint32_t id, uint32_t permissions, const char *type,
                   uint32_t version, const struct spa_dict *props)
{
    struct reader *r = data;
    (void)version;
    if (strcmp(type, PW_TYPE_INTERFACE_Node) != 0) return;
    uint64_t serial = 0;
    integer(props ? spa_dict_lookup(props, PW_KEY_OBJECT_SERIAL) : NULL, UINT64_MAX, &serial);
    if (r->node_count == G_N_ELEMENTS(r->nodes)) { fail(r, "Visible Node inventory exceeded its explicit bound"); return; }
    r->nodes[r->node_count++] = (struct visible_node){ id, serial };
    printf("{\"event\":\"visible-node\",\"node_id\":%u,\"serial\":%" PRIu64 ",\"permissions\":%u}\n", id, serial, permissions);
    if (id == r->forbidden_node || serial == r->forbidden_serial) {
        fail(r, "The frontend remote exposed the live, unapproved host capture node");
    } else if (serial == r->serial) {
        if (id != r->node || r->found) fail(r, "Selected serial did not uniquely identify the frontend's selected node");
        else r->found = true;
    }
}

static void removed(void *data, uint32_t id)
{
    struct reader *r = data;
    if (id == r->node) fail(r, "The selected node disappeared before acceptance completed");
}

static const struct pw_registry_events registry_events = {
    PW_VERSION_REGISTRY_EVENTS, .global = global, .global_remove = removed,
};

static void state(void *data, enum pw_stream_state previous, enum pw_stream_state next, const char *error)
{
    struct reader *r = data;
    (void)previous;
    if (r->closing) return;
    if (next == PW_STREAM_STATE_ERROR) fail(r, error ? error : "Consumer stream failed");
    else if (next == PW_STREAM_STATE_UNCONNECTED && r->connected) fail(r, "Consumer stream disconnected");
}

static void format(void *data, uint32_t id, const struct spa_pod *param)
{
    struct reader *r = data;
    if (id != SPA_PARAM_Format || r->stopped) return;
    r->format_valid = false;
    if (!param) return;
    struct spa_video_info info = {0};
    if (spa_format_video_parse(param, &info) < 0 || info.media_type != SPA_MEDIA_TYPE_video ||
        info.media_subtype != SPA_MEDIA_SUBTYPE_raw || info.info.raw.format != SPA_VIDEO_FORMAT_BGRA ||
        info.info.raw.framerate.num != 30 || info.info.raw.framerate.denom != 1 ||
        info.info.raw.interlace_mode != SPA_VIDEO_INTERLACE_MODE_PROGRESSIVE ||
        info.info.raw.views > 1 || (info.info.raw.flags & SPA_VIDEO_FLAG_MODIFIER)) {
        fail(r, "libspa did not negotiate progressive BGRA raw video at 30/1"); return;
    }
    uint64_t stride = (uint64_t)info.info.raw.size.width * 4;
    uint64_t bytes = stride * info.info.raw.size.height;
    if (!stride || !info.info.raw.size.height || stride > INT32_MAX || bytes > INT32_MAX) {
        fail(r, "Negotiated video dimensions exceed ParamBuffers bounds"); return;
    }
    r->width = info.info.raw.size.width;
    r->height = info.info.raw.size.height;
    r->format_valid = true;
    r->format_count++;
    printf("{\"event\":\"format\",\"format\":\"BGRA\",\"width\":%u,\"height\":%u,\"framerate\":[30,1]}\n", r->width, r->height);
    uint8_t storage[1024];
    struct spa_pod_builder builder = SPA_POD_BUILDER_INIT(storage, sizeof(storage));
    const struct spa_pod *params[2];
    params[0] = spa_pod_builder_add_object(&builder, SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
        SPA_PARAM_BUFFERS_buffers, SPA_POD_CHOICE_RANGE_Int(3, 2, 8),
        SPA_PARAM_BUFFERS_blocks, SPA_POD_Int(1), SPA_PARAM_BUFFERS_size, SPA_POD_Int((int32_t)bytes),
        SPA_PARAM_BUFFERS_stride, SPA_POD_Int((int32_t)stride),
        SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int((1 << SPA_DATA_MemFd) | (1 << SPA_DATA_MemPtr)));
    params[1] = spa_pod_builder_add_object(&builder, SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
        SPA_PARAM_META_type, SPA_POD_Id(SPA_META_Header), SPA_PARAM_META_size, SPA_POD_Int((int32_t)sizeof(struct spa_meta_header)));
    if (pw_stream_update_params(r->stream, params, 2) < 0) fail(r, "Could not negotiate mapped buffers and Header metadata");
}

static bool save(struct reader *r, const uint8_t *pixels, uint32_t stride, bool last)
{
    gchar *path = last ? g_strconcat(r->output, ".last.ppm", NULL) : g_strdup(r->output);
    FILE *file = fopen(path, "wb");
    g_free(path);
    if (!file) return false;
    bool ok = fprintf(file, "P6\n%u %u\n255\n", r->width, r->height) > 0;
    size_t row_bytes = (size_t)r->width * 3;
    if (r->row_capacity < row_bytes) {
        r->row = g_realloc(r->row, row_bytes);
        r->row_capacity = row_bytes;
    }
    for (uint32_t y = 0; y < r->height && ok; y++) {
        const uint8_t *source = pixels + (size_t)y * stride;
        for (uint32_t x = 0; x < r->width; x++) {
            r->row[x * 3] = source[x * 4 + 2];
            r->row[x * 3 + 1] = source[x * 4 + 1];
            r->row[x * 3 + 2] = source[x * 4];
        }
        ok = fwrite(r->row, 1, row_bytes, file) == row_bytes;
    }
    if (fclose(file) != 0) ok = false;
    return ok;
}

static bool audit(struct reader *r)
{
    uint32_t own = pw_stream_get_node_id(r->stream);
    if (!r->found || own == PW_ID_ANY || own == r->node || own == r->forbidden_node) return false;
    for (size_t i = 0; i < r->node_count; i++) {
        struct visible_node node = r->nodes[i];
        if (node.id != r->node && node.id != own) return false;
        if (node.id == r->forbidden_node || node.serial == r->forbidden_serial) return false;
    }
    printf("{\"event\":\"registry-audit\",\"ok\":true,\"approved_node_id\":%u,\"consumer_node_id\":%u,"
           "\"forbidden_node_id\":%u,\"forbidden_serial\":%" PRIu64 ",\"visible_node_count\":%zu,"
           "\"ordinary_socket_fallback\":false}\n", r->node, own, r->forbidden_node, r->forbidden_serial, r->node_count);
    return true;
}

static void process(void *data)
{
    struct reader *r = data;
    struct pw_buffer *pw_buffer = pw_stream_dequeue_buffer(r->stream);
    if (!pw_buffer) return;
    struct spa_buffer *buffer = pw_buffer->buffer;
    bool ok = r->format_valid && buffer && buffer->n_datas == 1;
    struct spa_data *plane = ok ? &buffer->datas[0] : NULL;
    struct spa_meta_header *header = ok ? spa_buffer_find_meta_data(buffer, SPA_META_Header, sizeof(*header)) : NULL;
    uint64_t minimum = (uint64_t)r->width * 4;
    if (!plane || !plane->data || !plane->chunk || !header || plane->chunk->stride < (int64_t)minimum ||
        plane->chunk->offset > plane->maxsize || plane->chunk->size > plane->maxsize - plane->chunk->offset ||
        (uint64_t)plane->chunk->stride * (r->height - 1) + minimum > plane->chunk->size ||
        (header->flags & SPA_META_HEADER_FLAG_CORRUPTED) || header->pts < 0 ||
        (r->frames && (header->seq <= r->last_seq || header->pts <= r->last_pts))) {
        ok = false;
    }
    if (ok && !r->stopped) {
        const uint8_t *pixels = (const uint8_t *)plane->data + plane->chunk->offset;
        uint32_t stride = plane->chunk->stride;
        const uint8_t *sample = pixels + (size_t)(r->height / 2) * stride + (size_t)(r->width / 2) * 4;
        uint32_t rgb = ((uint32_t)sample[2] << 16) | ((uint32_t)sample[1] << 8) | sample[0];
        if (rgb != r->rgb) { fail(r, "Captured center pixel does not belong to the approved native SHM source"); ok = false; }
        if (ok) {
            GChecksum *hash = g_checksum_new(G_CHECKSUM_SHA256);
            for (uint32_t y = 0; y < r->height; y++) g_checksum_update(hash, pixels + (size_t)y * stride, minimum);
            g_free(r->last_hash);
            r->last_hash = g_strdup(g_checksum_get_string(hash));
            g_checksum_free(hash);
            r->frames++;
            if (r->frames == 1) {
                r->first_hash = g_strdup(r->last_hash);
                r->first_pts = header->pts;
                r->first_seq = header->seq;
            }
            r->last_pts = header->pts;
            r->last_seq = header->seq;
            printf("{\"event\":\"frame\",\"index\":%" PRIu64 ",\"pts_ns\":%" PRId64 ",\"sequence\":%" PRIu64
                   ",\"stride\":%u,\"chunk_size\":%u,\"rgb\":%u,\"sha256\":\"%s\"}\n",
                   r->frames, header->pts, header->seq, stride, plane->chunk->size, rgb, r->last_hash);
            if ((r->frames == 1 && !save(r, pixels, stride, false)) ||
                (r->frames == r->wanted && !save(r, pixels, stride, true))) fail(r, "Could not save the actual mapped video frame");
        }
    } else if (!r->stopped) fail(r, "Invalid libspa buffer, chunk, stride, Header or monotonic frame metadata");
    if (pw_stream_queue_buffer(r->stream, pw_buffer) < 0) fail(r, "Could not return the consumed buffer to its real stream");
    if (!r->stopped && r->frames == r->wanted) {
        r->audit_ok = audit(r);
        if (!r->audit_ok) fail(r, "Restricted registry contained a node other than the selected source and consumer's own node");
        else if (g_strcmp0(r->first_hash, r->last_hash) == 0) fail(r, "Real captured animation did not advance between first and last frames");
        else { r->result = 0; r->stopped = true; pw_main_loop_quit(r->main); }
    }
}

static const struct pw_stream_events stream_events = {
    PW_VERSION_STREAM_EVENTS, .state_changed = state, .param_changed = format, .process = process,
};

static void done(void *data, uint32_t id, int sequence)
{
    struct reader *r = data;
    if (id != PW_ID_CORE || sequence != r->sync_seq || r->connected || r->stopped) return;
    if (!r->found) { fail(r, "Approved serial was not visible after the restricted registry sync"); return; }
    uint8_t storage[1024];
    struct spa_pod_builder builder = SPA_POD_BUILDER_INIT(storage, sizeof(storage));
    struct spa_fraction rate = SPA_FRACTION(30, 1);
    const struct spa_pod *param = spa_pod_builder_add_object(&builder, SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat,
        SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video), SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw),
        SPA_FORMAT_VIDEO_format, SPA_POD_Id(SPA_VIDEO_FORMAT_BGRA), SPA_FORMAT_VIDEO_framerate, SPA_POD_Fraction(&rate));
    r->connected = true;
    if (pw_stream_connect(r->stream, PW_DIRECTION_INPUT, PW_ID_ANY,
        PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS | PW_STREAM_FLAG_NO_CONVERT | PW_STREAM_FLAG_DONT_RECONNECT,
        &param, 1) < 0) fail(r, "Could not connect the consumer to the approved target.object serial");
}

static void core_error(void *data, uint32_t id, int seq, int result, const char *message)
{
    (void)id; (void)seq; (void)result;
    fail(data, message ? message : "PipeWire core error");
}

static const struct pw_core_events core_events = { PW_VERSION_CORE_EVENTS, .done = done, .error = core_error };
static void timeout(void *data, uint64_t expirations) { (void)expirations; fail(data, "Timed out reading real frames through the frontend FD"); }

int main(int argc, char **argv)
{
    struct reader r = { .fd = -1, .node = PW_ID_ANY, .forbidden_node = PW_ID_ANY, .result = 2, .wanted = 8 };
    static const struct option options[] = {
        {"fd", required_argument, NULL, 'f'}, {"serial", required_argument, NULL, 's'},
        {"node", required_argument, NULL, 'i'}, {"forbidden-node", required_argument, NULL, 'd'},
        {"forbidden-serial", required_argument, NULL, 'u'}, {"frames", required_argument, NULL, 'n'},
        {"output", required_argument, NULL, 'o'}, {"expect-rgb", required_argument, NULL, 'r'}, {0}
    };
    setvbuf(stdout, NULL, _IOLBF, 0);
    int option;
    uint64_t value;
    while ((option = getopt_long(argc, argv, "", options, NULL)) != -1) {
        if (option == 'o') { r.output = optarg; continue; }
        if (option == 'r') {
            char *end;
            errno = 0;
            unsigned long rgb = strtoul(optarg, &end, 16);
            if (errno || strlen(optarg) != 6 || *end || rgb > 0xffffff) goto usage;
            r.rgb = rgb; continue;
        }
        if (!integer(optarg, UINT64_MAX, &value)) goto usage;
        switch (option) {
        case 'f': if (value > INT_MAX) goto usage; r.fd = value; break;
        case 's': r.serial = value; break;
        case 'i': if (value >= PW_ID_ANY) goto usage; r.node = value; break;
        case 'd': if (value >= PW_ID_ANY) goto usage; r.forbidden_node = value; break;
        case 'u': r.forbidden_serial = value; break;
        case 'n': if (value < 2 || value > 300) goto usage; r.wanted = value; break;
        default: goto usage;
        }
    }
    if (optind != argc || r.fd < 0 || !r.serial || !r.forbidden_serial || r.node == PW_ID_ANY ||
        r.forbidden_node == PW_ID_ANY || r.node == r.forbidden_node || r.serial == r.forbidden_serial || !r.output) goto usage;
    struct sockaddr_storage address;
    socklen_t size = sizeof(address);
    if (fcntl(r.fd, F_GETFD) < 0 || getsockname(r.fd, (struct sockaddr *)&address, &size) < 0 || address.ss_family != AF_UNIX) {
        fail(&r, "--fd is not the received frontend Unix socket"); goto cleanup_fd;
    }
    pw_init(NULL, NULL);
    r.main = pw_main_loop_new(NULL);
    if (!r.main) { fail(&r, "Could not create the independent PipeWire main loop"); goto cleanup; }
    struct pw_loop *loop = pw_main_loop_get_loop(r.main);
    r.context = pw_context_new(loop, NULL, 0);
    if (!r.context) { fail(&r, "Could not create the independent PipeWire context"); goto cleanup; }
    r.core = pw_context_connect_fd(r.context, r.fd, NULL, 0);
    r.fd = -1;
    if (!r.core) { fail(&r, "pw_context_connect_fd rejected the frontend FD"); goto cleanup; }
    pw_core_add_listener(r.core, &r.core_hook, &core_events, &r);
    r.registry = pw_core_get_registry(r.core, PW_VERSION_REGISTRY, 0);
    if (!r.registry) { fail(&r, "Could not observe the restricted registry"); goto cleanup; }
    pw_registry_add_listener(r.registry, &r.registry_hook, &registry_events, &r);
    char serial[32];
    snprintf(serial, sizeof(serial), "%" PRIu64, r.serial);
    r.stream = pw_stream_new(r.core, "Kons sandbox restricted consumer", pw_properties_new(
        PW_KEY_MEDIA_TYPE, "Video", PW_KEY_MEDIA_CATEGORY, "Capture", PW_KEY_MEDIA_ROLE, "Screen",
        PW_KEY_TARGET_OBJECT, serial, NULL));
    if (!r.stream) { fail(&r, "Could not create the real consumer stream"); goto cleanup; }
    pw_stream_add_listener(r.stream, &r.stream_hook, &stream_events, &r);
    r.deadline = pw_loop_add_timer(loop, timeout, &r);
    struct timespec deadline = { .tv_sec = 30 };
    if (!r.deadline || pw_loop_update_timer(loop, r.deadline, &deadline, NULL, false) < 0) { fail(&r, "Could not arm the consumer deadline"); goto cleanup; }
    r.sync_seq = pw_core_sync(r.core, PW_ID_CORE, 0);
    if (r.sync_seq < 0) { fail(&r, "Could not synchronize the restricted registry"); goto cleanup; }
    if (pw_main_loop_run(r.main) < 0) fail(&r, "Independent PipeWire main loop failed");
cleanup:
    r.closing = true;
    if (r.stream) { pw_stream_disconnect(r.stream); spa_hook_remove(&r.stream_hook); pw_stream_destroy(r.stream); }
    if (r.registry) { spa_hook_remove(&r.registry_hook); pw_proxy_destroy((struct pw_proxy *)r.registry); }
    if (r.core) { spa_hook_remove(&r.core_hook); pw_core_disconnect(r.core); }
    if (r.deadline) pw_loop_destroy_source(pw_main_loop_get_loop(r.main), r.deadline);
    if (r.context) pw_context_destroy(r.context);
    if (r.main) pw_main_loop_destroy(r.main);
    pw_deinit();
cleanup_fd:
    if (r.fd >= 0) close(r.fd);
    printf("{\"event\":\"consumer-summary\",\"ok\":%s,\"frames\":%" PRIu64 ",\"formats\":%u,"
           "\"first_pts_ns\":%" PRId64 ",\"last_pts_ns\":%" PRId64 ",\"registry_restricted\":%s,\"ordinary_socket_fallback\":false}\n",
           r.result == 0 ? "true" : "false", r.frames, r.format_count, r.first_pts, r.last_pts, r.audit_ok ? "true" : "false");
    g_free(r.first_hash); g_free(r.last_hash); g_free(r.row);
    return r.result;
usage:
    fputs("{\"event\":\"error\",\"component\":\"restricted-consumer\",\"message\":\"Required: --fd=N --node=N --serial=N --forbidden-node=N --forbidden-serial=N --expect-rgb=RRGGBB --output=PATH [--frames=N]\"}\n", stdout);
    return 64;
}
