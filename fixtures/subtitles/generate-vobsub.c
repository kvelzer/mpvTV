// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
/* synthetic CC0-1.0 test rectangle, encoded by the host's open-source FFmpeg libraries. */
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libavutil/mem.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void require(int code, const char *stage) {
    if (code < 0) { char message[128]; av_strerror(code, message, sizeof(message)); fprintf(stderr, "%s: %s\n", stage, message); exit(1); }
}
int main(int argc, char **argv) {
    if (argc != 3) { fprintf(stderr, "Usage: generate-vobsub output.idx output.sub\n"); return 2; }
    const AVCodec *codec = avcodec_find_encoder(AV_CODEC_ID_DVD_SUBTITLE);
    AVCodecContext *encoder = avcodec_alloc_context3(codec);
    if (!codec || !encoder) return 1;
    encoder->width = 320; encoder->height = 180; encoder->time_base = (AVRational){1, 90000};
    require(avcodec_open2(encoder, codec, NULL), "Open DVD subtitle encoder");
    AVSubtitle sub = {0}; sub.format = 0; sub.start_display_time = 0; sub.end_display_time = 3000; sub.pts = 1000000;
    sub.num_rects = 1; sub.rects = av_calloc(1, sizeof(*sub.rects)); sub.rects[0] = av_mallocz(sizeof(AVSubtitleRect));
    AVSubtitleRect *rect = sub.rects[0]; rect->x = 100; rect->y = 140; rect->w = 120; rect->h = 20;
    rect->type = SUBTITLE_BITMAP; rect->nb_colors = 2; rect->linesize[0] = 120;
    rect->data[0] = av_malloc(120 * 20); rect->data[1] = av_mallocz(256 * 4);
    ((uint32_t *)rect->data[1])[0] = 0; ((uint32_t *)rect->data[1])[1] = 0xffffffff;
    for (int y = 0; y < 20; y++) for (int x = 0; x < 120; x++)
        rect->data[0][y * 120 + x] = y < 4 || y >= 16 || x < 4 || x >= 116 ? 1 : 0;
    uint8_t encoded[65536]; int size = avcodec_encode_subtitle(encoder, encoded, sizeof(encoded), &sub);
    require(size, "Encode authored DVD bitmap");
    AVFormatContext *container = NULL;
    require(avformat_alloc_output_context2(&container, NULL, "mpeg", argv[2]), "Create MPEG program stream");
    AVStream *track = avformat_new_stream(container, NULL); if (!track) return 1;
    track->time_base = encoder->time_base; require(avcodec_parameters_from_context(track->codecpar, encoder), "Set subtitle stream");
    require(avio_open(&container->pb, argv[2], AVIO_FLAG_WRITE), "Open subtitle stream output");
    require(avformat_write_header(container, NULL), "Write program stream header");
    AVPacket *packet = av_packet_alloc(); require(av_new_packet(packet, size), "Allocate packet"); memcpy(packet->data, encoded, size);
    packet->stream_index = track->index; packet->pts = packet->dts = 90000; packet->duration = 270000; packet->flags = AV_PKT_FLAG_KEY;
    av_packet_rescale_ts(packet, encoder->time_base, track->time_base);
    require(av_interleaved_write_frame(container, packet), "Write DVD bitmap packet"); require(av_write_trailer(container), "Finish stream");
    avio_closep(&container->pb); avformat_free_context(container); av_packet_free(&packet);
    FILE *index = fopen(argv[1], "wb"); if (!index) return 1;
    fprintf(index, "# VobSub index file, v7 (do not modify this line!)\n");
    fwrite(encoder->extradata, 1, encoder->extradata_size, index);
    fprintf(index, "\nid: en, index: 0\ntimestamp: 00:00:01:000, filepos: 000000000\n"); fclose(index);
    avsubtitle_free(&sub); avcodec_free_context(&encoder);
    printf("Authored VobSub rectangle, SPU=%d bytes\n", size); return 0;
}
