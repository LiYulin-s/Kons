/* Independent wire oracle for SpaPodCodecTest. No Kons headers or hand-written POD layouts.
 * The native test obtains libspa's includes from pkg-config as system headers,
 * keeping the fixture's -Wall/-Wextra/-Werror checks separate from vendor diagnostics.
 * Emit with: ./spa-pod-fixture enum-format 1920 1080
 * KONS_SPA_POD_FIXTURE=1 enables the Kotlin test that builds and executes this fixture.
 */
#include <errno.h>
#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <spa/buffer/buffer.h>
#include <spa/param/buffers.h>
#include <spa/param/video/raw-utils.h>
#include <spa/pod/builder.h>
#include <spa/pod/filter.h>

static struct spa_pod *video_format(struct spa_pod_builder *builder, uint32_t id,
        int width, int height, bool fixed_choices, bool unknown_property)
{
    const struct spa_rectangle size = SPA_RECTANGLE(width, height);
    const struct spa_fraction rate = SPA_FRACTION(30, 1);
    const struct spa_fraction aspect = SPA_FRACTION(1, 1);
    struct spa_pod_frame object;
    spa_pod_builder_push_object(builder, &object, SPA_TYPE_OBJECT_Format, id);
    spa_pod_builder_add(builder,
            SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video),
            SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw), 0);
    if (fixed_choices) {
        struct spa_pod_frame choice;
        spa_pod_builder_prop(builder, SPA_FORMAT_VIDEO_format, 0);
        spa_pod_builder_push_choice(builder, &choice, SPA_CHOICE_None, 0);
        spa_pod_builder_id(builder, SPA_VIDEO_FORMAT_BGRA);
        spa_pod_builder_pop(builder, &choice);
        spa_pod_builder_prop(builder, SPA_FORMAT_VIDEO_size, 0);
        spa_pod_builder_push_choice(builder, &choice, SPA_CHOICE_None, 0);
        spa_pod_builder_rectangle(builder, width, height);
        spa_pod_builder_pop(builder, &choice);
        spa_pod_builder_prop(builder, SPA_FORMAT_VIDEO_framerate, 0);
        spa_pod_builder_push_choice(builder, &choice, SPA_CHOICE_None, 0);
        spa_pod_builder_fraction(builder, 30, 1);
        spa_pod_builder_pop(builder, &choice);
    } else {
        spa_pod_builder_add(builder,
                SPA_FORMAT_VIDEO_format, SPA_POD_Id(SPA_VIDEO_FORMAT_BGRA),
                SPA_FORMAT_VIDEO_size, SPA_POD_Rectangle(&size),
                SPA_FORMAT_VIDEO_framerate, SPA_POD_Fraction(&rate), 0);
    }
    spa_pod_builder_add(builder,
            SPA_FORMAT_VIDEO_maxFramerate, SPA_POD_Fraction(&rate),
            SPA_FORMAT_VIDEO_views, SPA_POD_Int(1),
            SPA_FORMAT_VIDEO_interlaceMode, SPA_POD_Id(SPA_VIDEO_INTERLACE_MODE_PROGRESSIVE),
            SPA_FORMAT_VIDEO_pixelAspectRatio, SPA_POD_Fraction(&aspect),
            SPA_FORMAT_VIDEO_multiviewMode, SPA_POD_Id(SPA_VIDEO_MULTIVIEW_MODE_MONO),
            SPA_FORMAT_VIDEO_multiviewFlags, SPA_POD_Id(SPA_VIDEO_MULTIVIEW_FLAGS_NONE),
            SPA_FORMAT_VIDEO_colorRange, SPA_POD_Id(SPA_VIDEO_COLOR_RANGE_0_255),
            SPA_FORMAT_VIDEO_colorMatrix, SPA_POD_Id(SPA_VIDEO_COLOR_MATRIX_RGB),
            SPA_FORMAT_VIDEO_transferFunction, SPA_POD_Id(SPA_VIDEO_TRANSFER_SRGB),
            SPA_FORMAT_VIDEO_colorPrimaries, SPA_POD_Id(SPA_VIDEO_COLOR_PRIMARIES_BT709), 0);
    if (unknown_property) {
        const uint8_t extra[] = { 0x13, 0x37, 0x42 };
        spa_pod_builder_add(builder, UINT32_C(0x7f000001), SPA_POD_Bytes(extra, sizeof(extra)), 0);
    }
    return spa_pod_builder_pop(builder, &object);
}

/* Chromium offers these two independent ranges. libspa preserves unmatched properties, so
 * the producer must constrain maxFramerate as well as framerate before fixation. */
static struct spa_pod *chromium_format(struct spa_pod_builder *output, int width, int height)
{
    _Alignas(SPA_POD_ALIGN) uint8_t offered_data[4096] = {0}, requested_data[4096] = {0};
    struct spa_pod_builder offered = SPA_POD_BUILDER_INIT(offered_data, sizeof(offered_data));
    struct spa_pod_builder requested = SPA_POD_BUILDER_INIT(requested_data, sizeof(requested_data));
    struct spa_pod *producer = video_format(&offered, SPA_PARAM_EnumFormat, width, height, false, false);
    const struct spa_rectangle size = SPA_RECTANGLE(width, height);
    const struct spa_fraction preferred = SPA_FRACTION(60, 1), minimum = SPA_FRACTION(0, 1);
    struct spa_pod *consumer = spa_pod_builder_add_object(&requested, SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat,
            SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video),
            SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw),
            SPA_FORMAT_VIDEO_format, SPA_POD_Id(SPA_VIDEO_FORMAT_BGRA),
            SPA_FORMAT_VIDEO_size, SPA_POD_Rectangle(&size),
            SPA_FORMAT_VIDEO_framerate, SPA_POD_CHOICE_RANGE_Fraction(&preferred, &minimum, &preferred),
            SPA_FORMAT_VIDEO_maxFramerate, SPA_POD_CHOICE_RANGE_Fraction(&preferred, &minimum, &preferred));
    struct spa_pod *result = NULL;
    if (spa_pod_filter(output, &result, producer, consumer) < 0 || result == NULL || spa_pod_fixate(result) < 0)
        return NULL;
    return result;
}

static struct spa_pod *buffer_parameters(struct spa_pod_builder *builder, int width, int height)
{
    const int stride = width * 4;
    return spa_pod_builder_add_object(builder, SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
            SPA_PARAM_BUFFERS_buffers, SPA_POD_Int(3),
            SPA_PARAM_BUFFERS_blocks, SPA_POD_Int(1),
            SPA_PARAM_BUFFERS_size, SPA_POD_Int(stride * height),
            SPA_PARAM_BUFFERS_stride, SPA_POD_Int(stride),
            SPA_PARAM_BUFFERS_align, SPA_POD_Int(16),
            SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int(1 << SPA_DATA_MemFd));
}

static struct spa_pod *header_metadata(struct spa_pod_builder *builder)
{
    return spa_pod_builder_add_object(builder, SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
            SPA_PARAM_META_type, SPA_POD_Id(SPA_META_Header),
            SPA_PARAM_META_size, SPA_POD_Int((int)sizeof(struct spa_meta_header)));
}

static int dimension(const char *value)
{
    char *end;
    errno = 0;
    long parsed = strtol(value, &end, 10);
    if (errno != 0 || *value == '\0' || *end != '\0' || parsed <= 0 || parsed > INT_MAX)
        return 0;
    return (int)parsed;
}

int main(int argc, char **argv)
{
    _Alignas(SPA_POD_ALIGN) uint8_t data[4096] = {0};
    struct spa_pod_builder builder = SPA_POD_BUILDER_INIT(data, sizeof(data));
    struct spa_pod *pod;
    if (argc == 2 && strcmp(argv[1], "header-meta") == 0) {
        pod = header_metadata(&builder);
    } else {
        if (argc != 4) {
            fprintf(stderr, "usage: %s {enum-format|format|format-none|format-unknown|chrome-format|buffers} WIDTH HEIGHT\n"
                    "       %s header-meta\n", argv[0], argv[0]);
            return 2;
        }
        const int width = dimension(argv[2]);
        const int height = dimension(argv[3]);
        if (width == 0 || height == 0 || (int64_t)width * 4 > INT_MAX / height) {
            fprintf(stderr, "invalid BGRA dimensions\n");
            return 2;
        }
        if (strcmp(argv[1], "buffers") == 0) {
            pod = buffer_parameters(&builder, width, height);
        } else {
            const bool enumeration = strcmp(argv[1], "enum-format") == 0;
            const bool none = strcmp(argv[1], "format-none") == 0;
            const bool unknown = strcmp(argv[1], "format-unknown") == 0;
            const bool chrome = strcmp(argv[1], "chrome-format") == 0;
            if (!enumeration && !none && !unknown && !chrome && strcmp(argv[1], "format") != 0) {
                fprintf(stderr, "unknown fixture kind\n");
                return 2;
            }
            pod = chrome ? chromium_format(&builder, width, height) :
                video_format(&builder, enumeration ? SPA_PARAM_EnumFormat : SPA_PARAM_Format, width, height, none, unknown);
            struct spa_video_info_raw info = {0};
            if (pod == NULL || spa_format_video_raw_parse(pod, &info) < 0 ||
                    info.format != SPA_VIDEO_FORMAT_BGRA || info.size.width != (uint32_t)width ||
                    info.size.height != (uint32_t)height || info.framerate.num != 30 || info.framerate.denom != 1 ||
                    info.max_framerate.num != 30 || info.max_framerate.denom != 1 ||
                    info.interlace_mode != SPA_VIDEO_INTERLACE_MODE_PROGRESSIVE ||
                    info.color_range != SPA_VIDEO_COLOR_RANGE_0_255 || info.color_matrix != SPA_VIDEO_COLOR_MATRIX_RGB ||
                    info.transfer_function != SPA_VIDEO_TRANSFER_SRGB || info.color_primaries != SPA_VIDEO_COLOR_PRIMARIES_BT709) {
                fprintf(stderr, "libspa rejected fixture format\n");
                return 1;
            }
        }
    }
    if (pod == NULL || spa_pod_builder_corrupted(&builder)) {
        fprintf(stderr, "libspa fixture overflow\n");
        return 1;
    }
    const size_t size = SPA_POD_SIZE(pod);
    if (fwrite(pod, 1, size, stdout) != size || fflush(stdout) != 0)
        return 1;
    return 0;
}
