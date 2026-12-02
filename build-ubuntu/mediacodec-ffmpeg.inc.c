/* SPDX-License-Identifier: LGPL-2.1-or-later */

#include <fcntl.h>
#include <unistd.h>
#include "libavutil/file_open.h"
#include "libavutil/intreadwrite.h"
#include "libavutil/pixdesc.h"
#include "libavutil/time.h"

#define UML_CODEC_DEVICE "/dev/dri/ubuntuvm-codec"
#define UML_CODEC_PACKET_MAX (8 * 1024 * 1024)
#define UML_CODEC_CONFIG_MAX (64 * 1024)

enum {
    UML_CODEC_OK,
    UML_CODEC_AGAIN,
    UML_CODEC_END,
};

typedef struct UmlMediaCodec {
    int fd;
    AVBSFContext *annexb;
    AVPacket *packet;
    int has_packet;
    int draining;
    int submitted;
} UmlMediaCodec;

static void uml_codec_disconnect(UmlMediaCodec *codec)
{
    if (codec->fd >= 0) {
        close(codec->fd);
        codec->fd = -1;
    }
}

static int uml_codec_io(UmlMediaCodec *codec, void *buffer, size_t size, int send)
{
    uint8_t *bytes = buffer;

    if (codec->fd < 0)
        return AVERROR_EXTERNAL;
    while (size) {
        ssize_t n = send ? write(codec->fd, bytes, size) : read(codec->fd, bytes, size);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0) {
            uml_codec_disconnect(codec);
            return AVERROR_EXTERNAL;
        }
        bytes += n;
        size -= n;
    }
    return 0;
}

static int uml_codec_status(UmlMediaCodec *codec)
{
    uint8_t response[4];
    int ret = uml_codec_io(codec, response, sizeof(response), 0);

    if (ret < 0)
        return ret;
    switch (AV_RB32(response)) {
    case UML_CODEC_OK:    return 0;
    case UML_CODEC_AGAIN: return AVERROR(EAGAIN);
    case UML_CODEC_END:   return AVERROR_EOF;
    default:
        uml_codec_disconnect(codec);
        return AVERROR_EXTERNAL;
    }
}

static void uml_codec_close(UmlMediaCodec **codec_ptr)
{
    UmlMediaCodec *codec = *codec_ptr;

    if (!codec)
        return;
    uml_codec_disconnect(codec);
    av_bsf_free(&codec->annexb);
    av_packet_free(&codec->packet);
    av_freep(codec_ptr);
}

static UmlMediaCodec *uml_codec_open(AVCodecContext *avctx)
{
    const AVPixFmtDescriptor *format = av_pix_fmt_desc_get(avctx->pix_fmt);
    const char *enabled = getenv("UBUNTUVM_MEDIACODEC");
    uint8_t request[20];
    uint8_t *config = NULL;
    int config_size = 0;
    UmlMediaCodec *codec;
    int id, fd;

    if (!enabled || strcmp(enabled, "1") || avctx->hw_device_ctx || avctx->hw_frames_ctx ||
        avctx->width <= 0 || avctx->height <= 0 || avctx->bits_per_raw_sample > 8 ||
        (format && (format->comp[0].depth > 8 || format->log2_chroma_w != 1 ||
                    format->log2_chroma_h != 1)))
        return NULL;

    switch (avctx->codec_id) {
    case AV_CODEC_ID_H264:
        if (avctx->profile >= 0 && (avctx->profile & 255) >= FF_PROFILE_H264_HIGH_10)
            return NULL;
        id = 1;
        break;
    case AV_CODEC_ID_VP8:
        id = 2;
        break;
    case AV_CODEC_ID_VP9:
        if (avctx->profile > 0)
            return NULL;
        id = 3;
        break;
    case AV_CODEC_ID_AV1:
        if (avctx->profile > FF_PROFILE_AV1_MAIN)
            return NULL;
        /* Android expects av1C. Leave raw OBUs and missing extradata to software. */
        config = avctx->extradata;
        config_size = avctx->extradata_size;
        if (!config || config_size < 4 || config_size > UML_CODEC_CONFIG_MAX ||
            config[0] != 0x81)
            return NULL;
        id = 4;
        break;
    default:
        return NULL;
    }

    fd = avpriv_open(UML_CODEC_DEVICE, O_RDWR);
    if (fd < 0)
        return NULL;
    codec = av_mallocz(sizeof(*codec));
    if (!codec) {
        close(fd);
        return NULL;
    }
    codec->fd = fd;
    codec->packet = av_packet_alloc();
    if (!codec->packet)
        goto fail;
    if (id == 1) {
        const AVBitStreamFilter *filter = av_bsf_get_by_name("h264_mp4toannexb");
        if (!filter || av_bsf_alloc(filter, &codec->annexb) < 0 ||
            avcodec_parameters_from_context(codec->annexb->par_in, avctx) < 0)
            goto fail;
        codec->annexb->time_base_in = avctx->pkt_timebase;
        if (av_bsf_init(codec->annexb) < 0)
            goto fail;
        config = codec->annexb->par_out->extradata;
        config_size = codec->annexb->par_out->extradata_size;
        if (config_size > UML_CODEC_CONFIG_MAX)
            goto fail;
    }
    AV_WB32(request, 0x554d4331); // UMC1
    AV_WB32(request + 4, id);
    AV_WB32(request + 8, avctx->width);
    AV_WB32(request + 12, avctx->height);
    AV_WB32(request + 16, config_size);
    if (uml_codec_io(codec, request, sizeof(request), 1) < 0 ||
        uml_codec_io(codec, config, config_size, 1) < 0 || uml_codec_status(codec) < 0)
        goto fail;
    av_log(avctx, AV_LOG_VERBOSE, "Using Android MediaCodec for video decoding\n");
    return codec;

fail:
    uml_codec_close(&codec);
    return NULL;
}

static int uml_codec_submit(AVCodecContext *avctx, UmlMediaCodec *codec)
{
    uint8_t request[20];
    int64_t pts;
    int ret;

    if (!codec->has_packet)
        return 0;

    pts = codec->packet->pts != AV_NOPTS_VALUE ? codec->packet->pts : codec->packet->dts;
    if (pts != AV_NOPTS_VALUE && avctx->pkt_timebase.num > 0 && avctx->pkt_timebase.den > 0)
        pts = av_rescale_q(pts, avctx->pkt_timebase, AV_TIME_BASE_Q);
    AV_WB32(request, 1);
    AV_WB32(request + 4, !codec->packet->size);
    AV_WB64(request + 8, pts == AV_NOPTS_VALUE ? 0 : pts);
    AV_WB32(request + 16, codec->packet->size);
    ret = uml_codec_io(codec, request, sizeof(request), 1);
    if (ret >= 0)
        ret = uml_codec_io(codec, codec->packet->data, codec->packet->size, 1);
    if (ret >= 0)
        ret = uml_codec_status(codec);
    if (ret >= 0) {
        codec->submitted = 1;
        codec->has_packet = 0;
        av_packet_unref(codec->packet);
    }
    return ret;
}

static int uml_codec_send(AVCodecContext *avctx, UmlMediaCodec *codec, const AVPacket *packet)
{
    int drain = !packet || !packet->size;
    int ret;

    if (codec->draining)
        return AVERROR_EOF;
    if (codec->has_packet)
        return AVERROR(EAGAIN);
    if (!drain) {
        if (packet->size > UML_CODEC_PACKET_MAX)
            return AVERROR_EXTERNAL;
        ret = av_packet_ref(codec->packet, packet);
        if (ret < 0)
            return ret;
        if (codec->annexb) {
            ret = av_bsf_send_packet(codec->annexb, codec->packet);
            if (ret >= 0)
                ret = av_bsf_receive_packet(codec->annexb, codec->packet);
            if (ret < 0)
                return AVERROR_EXTERNAL;
        }
        if (codec->packet->size > UML_CODEC_PACKET_MAX)
            return AVERROR_EXTERNAL;
    }
    codec->draining = drain;
    codec->has_packet = 1;
    ret = uml_codec_submit(avctx, codec);
    return ret == AVERROR(EAGAIN) ? 0 : ret;
}

static void uml_codec_discard_pixels(UmlMediaCodec *codec, size_t size)
{
    uint8_t buffer[4096];

    while (size) {
        size_t chunk = FFMIN(size, sizeof(buffer));

        if (uml_codec_io(codec, buffer, chunk, 0) < 0)
            return;
        size -= chunk;
    }
}

static int uml_codec_read_frame(AVCodecContext *avctx, UmlMediaCodec *codec, AVFrame *frame)
{
    uint8_t request[8], metadata[28];
    uint32_t width, height, chroma_width, chroma_height, range, space, transfer;
    int ret;

    AV_WB32(request, 2);
    AV_WB32(request + 4, codec->draining || codec->has_packet);
    ret = uml_codec_io(codec, request, sizeof(request), 1);
    if (ret >= 0)
        ret = uml_codec_status(codec);
    if (ret < 0)
        return ret;
    if (uml_codec_io(codec, metadata, sizeof(metadata), 0) < 0)
        return AVERROR_EXTERNAL;
    width = AV_RB32(metadata);
    height = AV_RB32(metadata + 4);
    if (!width || !height || width > 4096 || height > 4096 || width * height > 4096 * 2304) {
        uml_codec_disconnect(codec);
        return AVERROR_EXTERNAL;
    }
    chroma_width = (width + 1) / 2;
    chroma_height = (height + 1) / 2;
    frame->width = width;
    frame->height = height;
    frame->format = AV_PIX_FMT_YUV420P;
    frame->pts = AV_RB64(metadata + 8);
    if (avctx->pkt_timebase.num > 0 && avctx->pkt_timebase.den > 0)
        frame->pts = av_rescale_q(frame->pts, AV_TIME_BASE_Q, avctx->pkt_timebase);
    frame->best_effort_timestamp = frame->pts;
    range = AV_RB32(metadata + 16);
    space = AV_RB32(metadata + 20);
    transfer = AV_RB32(metadata + 24);
    frame->color_range = range == 1 ? AVCOL_RANGE_JPEG : range == 2 ? AVCOL_RANGE_MPEG : avctx->color_range;
    frame->colorspace = avctx->colorspace;
    frame->color_primaries = avctx->color_primaries;
    frame->color_trc = avctx->color_trc;
    switch (space) {
    case 1:
        frame->colorspace = AVCOL_SPC_BT709;
        frame->color_primaries = AVCOL_PRI_BT709;
        break;
    case 2:
        frame->colorspace = AVCOL_SPC_BT470BG;
        frame->color_primaries = AVCOL_PRI_BT470BG;
        break;
    case 4:
        frame->colorspace = AVCOL_SPC_SMPTE170M;
        frame->color_primaries = AVCOL_PRI_SMPTE170M;
        break;
    case 6:
        frame->colorspace = AVCOL_SPC_BT2020_NCL;
        frame->color_primaries = AVCOL_PRI_BT2020;
        break;
    }
    if (transfer == 3)
        frame->color_trc = AVCOL_TRC_BT709;
    ret = av_frame_get_buffer(frame, 0);
    if (ret < 0) {
        // Consume the current YUV payload before reading another command response.
        uml_codec_discard_pixels(codec, (size_t)width * height + 2 * (size_t)chroma_width * chroma_height);
        av_frame_unref(frame);
        return ret;
    }
    for (int plane = 0; plane < 3; plane++) {
        uint32_t rows = plane ? chroma_height : height;
        uint32_t row_size = plane ? chroma_width : width;
        uint8_t *dst = frame->data[plane];

        if (frame->linesize[plane] == row_size) {
            ret = uml_codec_io(codec, dst, (size_t)rows * row_size, 0);
        } else {
            for (uint32_t row = 0; row < rows && ret >= 0; row++)
                ret = uml_codec_io(codec, dst + (size_t)row * frame->linesize[plane], row_size, 0);
        }
        if (ret < 0) {
            av_frame_unref(frame);
            return ret;
        }
    }
    avctx->pix_fmt = frame->format;
    avctx->width = frame->width;
    avctx->height = frame->height;
    return 0;
}

static int uml_codec_receive(AVCodecContext *avctx, UmlMediaCodec *codec, AVFrame *frame)
{
    int64_t deadline = av_gettime_relative() + 2000000;
    int ret;

    do {
        ret = uml_codec_read_frame(avctx, codec, frame);
        if (ret != AVERROR(EAGAIN) || (!codec->has_packet && !codec->draining))
            return ret;
        ret = uml_codec_submit(avctx, codec);
        if (ret < 0 && ret != AVERROR(EAGAIN))
            return ret;
    } while (av_gettime_relative() < deadline);
    return AVERROR_EXTERNAL;
}

static int uml_codec_flush(UmlMediaCodec *codec)
{
    uint8_t request[4];

    AV_WB32(request, 3);
    av_packet_unref(codec->packet);
    if (codec->annexb)
        av_bsf_flush(codec->annexb);
    codec->draining = codec->has_packet = codec->submitted = 0;
    return uml_codec_io(codec, request, sizeof(request), 1) < 0 || uml_codec_status(codec) < 0;
}
