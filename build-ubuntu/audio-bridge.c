// SPDX-License-Identifier: MIT

#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include <pipewire/pipewire.h>
#include <spa/param/audio/format-utils.h>

enum {
    AUDIO_PORT = 5902,
    AUDIO_RATE = 48000,
    PLAYBACK_CHANNELS = 2,
    PLAYBACK_FRAME_BYTES = PLAYBACK_CHANNELS * (int)sizeof(int16_t),
    CAPTURE_CHANNELS = 1,
    CAPTURE_FRAME_BYTES = CAPTURE_CHANNELS * (int)sizeof(int16_t),
    FORMAT_S16LE = 1,

    MSG_PLAYBACK_START = 0x01,
    MSG_PLAYBACK_STOP = 0x02,
    MSG_PLAYBACK_DATA = 0x03,
    MSG_CAPTURE_START = 0x11,
    MSG_CAPTURE_STOP = 0x12,
    MSG_CAPTURE_DATA = 0x13,
    MSG_CAPTURE_STATE = 0x14,

    HEADER_BYTES = 5,
    MAX_PAYLOAD_BYTES = 65536,
    TX_RING_CAPACITY = 131072,
    CONTROL_RESERVE_BYTES = 256,
    CAPTURE_RING_CAPACITY = 32768,
    /* Cap queued microphone audio to ~120 ms (48000 * 2 * 0.12 = 11520 bytes)
     * so voice latency stays bounded if capture outpaces consumption. */
    CAPTURE_MAX_LATENCY_BYTES = 11520,
    DEFAULT_CAPTURE_FRAMES = 960,
    SOCKET_BUF_BYTES = 65536,
};

struct ring {
    uint8_t *data;
    size_t capacity;
    size_t head;
    size_t size;
};

static void ring_init(struct ring *r, uint8_t *storage, size_t capacity)
{
    r->data = storage;
    r->capacity = capacity;
    r->head = 0;
    r->size = 0;
}

static void ring_clear(struct ring *r)
{
    r->head = 0;
    r->size = 0;
}

static size_t ring_free(const struct ring *r)
{
    return r->capacity - r->size;
}

static void ring_push(struct ring *r, const void *src, size_t len)
{
    const uint8_t *bytes = src;
    size_t tail = (r->head + r->size) % r->capacity;
    size_t first = r->capacity - tail;
    if (first > len) first = len;
    memcpy(r->data + tail, bytes, first);
    if (len > first) memcpy(r->data, bytes + first, len - first);
    r->size += len;
}

static void ring_drop(struct ring *r, size_t len)
{
    if (len >= r->size) {
        ring_clear(r);
        return;
    }
    r->head = (r->head + len) % r->capacity;
    r->size -= len;
}

static size_t ring_pop(struct ring *r, void *dst, size_t len)
{
    uint8_t *out = dst;
    if (len > r->size) len = r->size;
    size_t first = r->capacity - r->head;
    if (first > len) first = len;
    memcpy(out, r->data + r->head, first);
    if (len > first) memcpy(out + first, r->data, len - first);
    r->head = (r->head + len) % r->capacity;
    r->size -= len;
    return len;
}

struct bridge {
    struct pw_main_loop *loop;
    struct pw_stream *playback;
    struct pw_stream *capture;
    struct spa_source *listen_source;
    struct spa_source *bind_timer;
    struct spa_source *client_source;
    struct spa_source *pending_source;
    int listen_fd;
    int client_fd;
    int pending_fd;

    char token[128];
    bool has_token;

    char pending_auth_buf[256];
    size_t pending_auth_len;

    bool playback_streaming;
    bool capture_streaming;
    bool host_capture_active;
    bool stream_error;

    struct ring tx;
    uint8_t tx_storage[TX_RING_CAPACITY];

    uint8_t rx_header[HEADER_BYTES];
    size_t rx_header_len;
    uint8_t rx_payload[MAX_PAYLOAD_BYTES];
    size_t rx_payload_len;
    uint32_t rx_expected;

    struct ring capture_ring;
    uint8_t capture_storage[CAPTURE_RING_CAPACITY];
};

static bool constant_time_eq(const char *a, size_t a_len, const char *b, size_t b_len)
{
    if (a_len != b_len) return false;
    unsigned char diff = 0;
    for (size_t i = 0; i < a_len; i++) {
        diff |= (unsigned char)a[i] ^ (unsigned char)b[i];
    }
    return diff == 0;
}

static void read_token_from_cmdline(struct bridge *b)
{
    FILE *f = fopen("/proc/cmdline", "r");
    if (!f) return;
    char line[4096];
    size_t n = fread(line, 1, sizeof(line) - 1, f);
    fclose(f);
    line[n] = '\0';

    const char *prefix = "ubuntuvm.audio_token=";
    size_t prefix_len = strlen(prefix);
    char *save = NULL;
    for (char *tok = strtok_r(line, " \t\r\n", &save); tok; tok = strtok_r(NULL, " \t\r\n", &save)) {
        if (strncmp(tok, prefix, prefix_len) == 0) {
            const char *val = tok + prefix_len;
            size_t len = strlen(val);
            if (len > 0 && len < sizeof(b->token)) {
                memcpy(b->token, val, len + 1);
                b->has_token = true;
            }
            break;
        }
    }
}

static void update_client_io_mask(struct bridge *b)
{
    if (!b->client_source) return;
    uint32_t mask = SPA_IO_IN | SPA_IO_ERR | SPA_IO_HUP;
    if (b->tx.size > 0) mask |= SPA_IO_OUT;
    pw_loop_update_io(pw_main_loop_get_loop(b->loop), b->client_source, mask);
}

static void close_pending(struct bridge *b)
{
    if (b->pending_source) {
        pw_loop_destroy_source(pw_main_loop_get_loop(b->loop), b->pending_source);
        b->pending_source = NULL;
    }
    if (b->pending_fd >= 0) {
        close(b->pending_fd);
        b->pending_fd = -1;
    }
    b->pending_auth_len = 0;
}

static void close_client(struct bridge *b)
{
    if (b->client_source) {
        pw_loop_destroy_source(pw_main_loop_get_loop(b->loop), b->client_source);
        b->client_source = NULL;
    }
    if (b->client_fd >= 0) {
        close(b->client_fd);
        b->client_fd = -1;
    }
    b->rx_header_len = 0;
    b->rx_payload_len = 0;
    b->rx_expected = 0;
    b->host_capture_active = false;
    ring_clear(&b->tx);
    ring_clear(&b->capture_ring);
}

static void flush_tx(struct bridge *b)
{
    while (b->client_fd >= 0 && b->tx.size > 0) {
        size_t contiguous = b->tx.capacity - b->tx.head;
        if (contiguous > b->tx.size) contiguous = b->tx.size;
        ssize_t sent = send(b->client_fd, b->tx.data + b->tx.head, contiguous,
                            MSG_DONTWAIT | MSG_NOSIGNAL);
        if (sent > 0) {
            ring_drop(&b->tx, (size_t)sent);
            continue;
        }
        if (sent < 0 && errno == EINTR) continue;
        if (sent < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        close_client(b);
        return;
    }
    update_client_io_mask(b);
}

static bool send_message(struct bridge *b, uint8_t type, const void *payload, uint32_t len, bool droppable)
{
    if (b->client_fd < 0) return false;
    size_t total = HEADER_BYTES + (size_t)len;
    if (droppable) {
        if (ring_free(&b->tx) < total + CONTROL_RESERVE_BYTES) return false;
    } else if (ring_free(&b->tx) < total) {
        flush_tx(b);
        if (b->client_fd < 0) return false;
        if (ring_free(&b->tx) < total) {
            /* Do not silently drop control messages; reset client so it reconnects and resyncs. */
            close_client(b);
            return false;
        }
    }
    uint8_t header[HEADER_BYTES];
    header[0] = type;
    uint32_t be_len = htonl(len);
    memcpy(header + 1, &be_len, 4);
    ring_push(&b->tx, header, HEADER_BYTES);
    if (len > 0) ring_push(&b->tx, payload, len);
    flush_tx(b);
    return true;
}

static void send_stream_start(struct bridge *b, uint8_t type, uint32_t rate, uint8_t channels)
{
    uint8_t payload[6];
    uint32_t be_rate = htonl(rate);
    memcpy(payload, &be_rate, 4);
    payload[4] = channels;
    payload[5] = FORMAT_S16LE;
    send_message(b, type, payload, sizeof(payload), false);
}

static void handle_client_message(struct bridge *b, uint8_t type, const uint8_t *payload, uint32_t len)
{
    if (type == MSG_CAPTURE_DATA) {
        if (!b->capture_streaming || len == 0) return;
        size_t usable = len - (len % CAPTURE_FRAME_BYTES);
        if (usable == 0) return;
        if (usable > b->capture_ring.capacity) {
            payload += usable - b->capture_ring.capacity;
            usable = b->capture_ring.capacity;
        }
        if (ring_free(&b->capture_ring) < usable) {
            size_t drop = usable - ring_free(&b->capture_ring);
            drop = ((drop + CAPTURE_FRAME_BYTES - 1) / CAPTURE_FRAME_BYTES) * CAPTURE_FRAME_BYTES;
            ring_drop(&b->capture_ring, drop);
        }
        ring_push(&b->capture_ring, payload, usable);
        if (b->capture_ring.size > CAPTURE_MAX_LATENCY_BYTES) {
            size_t excess = b->capture_ring.size - CAPTURE_MAX_LATENCY_BYTES;
            excess -= excess % CAPTURE_FRAME_BYTES;
            ring_drop(&b->capture_ring, excess);
        }
    } else if (type == MSG_CAPTURE_STATE && len >= 1) {
        b->host_capture_active = payload[0] != 0;
        if (!b->host_capture_active) ring_clear(&b->capture_ring);
    }
}

static void on_client_io(void *userdata, int fd, uint32_t mask)
{
    struct bridge *b = userdata;
    if (mask & (SPA_IO_ERR | SPA_IO_HUP)) {
        close_client(b);
        return;
    }
    if (mask & SPA_IO_OUT) {
        flush_tx(b);
        if (b->client_fd < 0) return;
    }
    if (mask & SPA_IO_IN) {
        for (;;) {
            if (b->rx_header_len < HEADER_BYTES) {
                ssize_t n = recv(fd, b->rx_header + b->rx_header_len,
                                 HEADER_BYTES - b->rx_header_len, MSG_DONTWAIT);
                if (n > 0) {
                    b->rx_header_len += (size_t)n;
                    if (b->rx_header_len == HEADER_BYTES) {
                        uint32_t be_len = 0;
                        memcpy(&be_len, b->rx_header + 1, 4);
                        b->rx_expected = ntohl(be_len);
                        b->rx_payload_len = 0;
                        if (b->rx_expected > MAX_PAYLOAD_BYTES) {
                            close_client(b);
                            return;
                        }
                        if (b->rx_expected == 0) {
                            handle_client_message(b, b->rx_header[0], NULL, 0);
                            b->rx_header_len = 0;
                        }
                    }
                    continue;
                }
                if (n == 0) {
                    close_client(b);
                    return;
                }
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                close_client(b);
                return;
            }

            ssize_t n = recv(fd, b->rx_payload + b->rx_payload_len,
                             b->rx_expected - b->rx_payload_len, MSG_DONTWAIT);
            if (n > 0) {
                b->rx_payload_len += (size_t)n;
                if (b->rx_payload_len == b->rx_expected) {
                    handle_client_message(b, b->rx_header[0], b->rx_payload, b->rx_expected);
                    b->rx_header_len = 0;
                    b->rx_payload_len = 0;
                    b->rx_expected = 0;
                }
                continue;
            }
            if (n == 0) {
                close_client(b);
                return;
            }
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            close_client(b);
            return;
        }
    }
}

static void promote_pending_client(struct bridge *b)
{
    int new_fd = b->pending_fd;
    if (b->pending_source) {
        pw_loop_destroy_source(pw_main_loop_get_loop(b->loop), b->pending_source);
        b->pending_source = NULL;
    }
    b->pending_fd = -1;
    b->pending_auth_len = 0;

    close_client(b);
    b->client_fd = new_fd;
    b->client_source = pw_loop_add_io(pw_main_loop_get_loop(b->loop), new_fd,
                                      SPA_IO_IN | SPA_IO_ERR | SPA_IO_HUP,
                                      false, on_client_io, b);
    if (!b->client_source) {
        close_client(b);
        return;
    }

    uint8_t ack = 0;
    ring_push(&b->tx, &ack, 1);
    flush_tx(b);
    if (b->playback_streaming) {
        send_stream_start(b, MSG_PLAYBACK_START, AUDIO_RATE, PLAYBACK_CHANNELS);
    }
    if (b->capture_streaming) {
        send_stream_start(b, MSG_CAPTURE_START, AUDIO_RATE, CAPTURE_CHANNELS);
    }
}

static void on_pending_io(void *userdata, int fd, uint32_t mask)
{
    struct bridge *b = userdata;
    if (mask & (SPA_IO_ERR | SPA_IO_HUP)) {
        close_pending(b);
        return;
    }
    if (!(mask & SPA_IO_IN)) return;
    for (;;) {
        char ch;
        ssize_t n = recv(fd, &ch, 1, MSG_DONTWAIT);
        if (n == 1) {
            if (ch == '\n') {
                const char *prefix = "UVAU1 ";
                size_t prefix_len = strlen(prefix);
                bool ok = b->has_token
                          && b->pending_auth_len >= prefix_len
                          && memcmp(b->pending_auth_buf, prefix, prefix_len) == 0
                          && constant_time_eq(b->pending_auth_buf + prefix_len,
                                              b->pending_auth_len - prefix_len,
                                              b->token, strlen(b->token));
                if (!ok) {
                    close_pending(b);
                    return;
                }
                promote_pending_client(b);
                return;
            }
            if (b->pending_auth_len >= sizeof(b->pending_auth_buf) - 1) {
                close_pending(b);
                return;
            }
            b->pending_auth_buf[b->pending_auth_len++] = ch;
            continue;
        }
        if (n == 0) {
            close_pending(b);
            return;
        }
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        close_pending(b);
        return;
    }
}

static void on_listen_io(void *userdata, int fd, uint32_t mask)
{
    struct bridge *b = userdata;
    if (!(mask & SPA_IO_IN)) return;
    for (;;) {
        int client = accept4(fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (client < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (!b->has_token) {
            close(client);
            continue;
        }
        int one = 1;
        int buf = SOCKET_BUF_BYTES;
        setsockopt(client, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        setsockopt(client, SOL_SOCKET, SO_SNDBUF, &buf, sizeof(buf));
        setsockopt(client, SOL_SOCKET, SO_RCVBUF, &buf, sizeof(buf));

        /* Authenticate new peer in the pending slot before replacing active client. */
        close_pending(b);
        b->pending_fd = client;
        b->pending_source = pw_loop_add_io(pw_main_loop_get_loop(b->loop), client,
                                           SPA_IO_IN | SPA_IO_ERR | SPA_IO_HUP,
                                           false, on_pending_io, b);
        if (!b->pending_source) {
            close_pending(b);
        }
    }
}

static bool try_bind_listener(struct bridge *b)
{
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(AUDIO_PORT);
    addr.sin_addr.s_addr = inet_addr("10.0.2.15");

    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0 || listen(fd, 4) < 0) {
        close(fd);
        return false;
    }

    b->listen_fd = fd;
    b->listen_source = pw_loop_add_io(pw_main_loop_get_loop(b->loop), fd,
                                      SPA_IO_IN, false, on_listen_io, b);
    if (!b->listen_source) {
        close(fd);
        b->listen_fd = -1;
        return false;
    }
    return true;
}

static void on_bind_timer(void *userdata, uint64_t expirations)
{
    (void)expirations;
    struct bridge *b = userdata;
    if (try_bind_listener(b)) {
        pw_loop_destroy_source(pw_main_loop_get_loop(b->loop), b->bind_timer);
        b->bind_timer = NULL;
    }
}

static void on_playback_state_changed(void *userdata, enum pw_stream_state old,
                                      enum pw_stream_state state, const char *error)
{
    (void)old;
    struct bridge *b = userdata;
    if (state == PW_STREAM_STATE_ERROR) {
        fprintf(stderr, "Playback stream error: %s\n", error ? error : "unknown");
        b->stream_error = true;
        pw_main_loop_quit(b->loop);
        return;
    }
    bool streaming = (state == PW_STREAM_STATE_STREAMING);
    if (streaming == b->playback_streaming) return;
    b->playback_streaming = streaming;
    if (streaming) {
        send_stream_start(b, MSG_PLAYBACK_START, AUDIO_RATE, PLAYBACK_CHANNELS);
    } else {
        send_message(b, MSG_PLAYBACK_STOP, NULL, 0, false);
    }
}

static void on_playback_process(void *userdata)
{
    struct bridge *b = userdata;
    struct pw_buffer *buf = pw_stream_dequeue_buffer(b->playback);
    if (!buf) return;

    struct spa_data *d = &buf->buffer->datas[0];
    if (d->data && d->chunk && d->chunk->size > 0) {
        uint32_t offset = d->chunk->offset;
        uint32_t size = d->chunk->size;
        if (offset < d->maxsize) {
            if (size > d->maxsize - offset) size = d->maxsize - offset;
            size -= size % PLAYBACK_FRAME_BYTES;
            const uint8_t *pcm = (const uint8_t *)d->data + offset;
            uint32_t max_chunk = MAX_PAYLOAD_BYTES - (MAX_PAYLOAD_BYTES % PLAYBACK_FRAME_BYTES);
            while (size > 0) {
                uint32_t part = size > max_chunk ? max_chunk : size;
                if (!send_message(b, MSG_PLAYBACK_DATA, pcm, part, true)) break;
                pcm += part;
                size -= part;
            }
        }
    }
    pw_stream_queue_buffer(b->playback, buf);
}

static void on_capture_state_changed(void *userdata, enum pw_stream_state old,
                                     enum pw_stream_state state, const char *error)
{
    (void)old;
    struct bridge *b = userdata;
    if (state == PW_STREAM_STATE_ERROR) {
        fprintf(stderr, "Capture stream error: %s\n", error ? error : "unknown");
        b->stream_error = true;
        pw_main_loop_quit(b->loop);
        return;
    }
    bool streaming = (state == PW_STREAM_STATE_STREAMING);
    if (streaming == b->capture_streaming) return;
    b->capture_streaming = streaming;
    ring_clear(&b->capture_ring);
    if (streaming) {
        send_stream_start(b, MSG_CAPTURE_START, AUDIO_RATE, CAPTURE_CHANNELS);
    } else {
        send_message(b, MSG_CAPTURE_STOP, NULL, 0, false);
    }
}

static void on_capture_process(void *userdata)
{
    struct bridge *b = userdata;
    struct pw_buffer *buf = pw_stream_dequeue_buffer(b->capture);
    if (!buf) return;

    struct spa_data *d = &buf->buffer->datas[0];
    if (d->data && d->chunk && d->maxsize >= CAPTURE_FRAME_BYTES) {
        uint32_t max_frames = d->maxsize / CAPTURE_FRAME_BYTES;
        uint32_t frames = buf->requested ? (uint32_t)buf->requested : DEFAULT_CAPTURE_FRAMES;
        if (frames > max_frames) frames = max_frames;
        size_t need = (size_t)frames * CAPTURE_FRAME_BYTES;
        uint8_t *out = d->data;
        size_t got = ring_pop(&b->capture_ring, out, need);
        if (got < need) memset(out + got, 0, need - got);
        d->chunk->offset = 0;
        d->chunk->stride = CAPTURE_FRAME_BYTES;
        d->chunk->size = (uint32_t)need;
    }
    pw_stream_queue_buffer(b->capture, buf);
}

static const struct pw_stream_events playback_events = {
    PW_VERSION_STREAM_EVENTS,
    .state_changed = on_playback_state_changed,
    .process = on_playback_process,
};

static const struct pw_stream_events capture_events = {
    PW_VERSION_STREAM_EVENTS,
    .state_changed = on_capture_state_changed,
    .process = on_capture_process,
};

static void on_signal(void *userdata, int signal_number)
{
    (void)signal_number;
    struct bridge *b = userdata;
    pw_main_loop_quit(b->loop);
}

static struct pw_stream *create_playback_sink(struct bridge *b)
{
    struct pw_properties *props = pw_properties_new(
        PW_KEY_MEDIA_TYPE, "Audio",
        PW_KEY_MEDIA_CLASS, "Audio/Sink",
        PW_KEY_NODE_NAME, "ubuntuvm_output",
        PW_KEY_NODE_DESCRIPTION, "Android Audio",
        PW_KEY_NODE_NICK, "Android Audio",
        PW_KEY_PRIORITY_SESSION, "1500",
        PW_KEY_PRIORITY_DRIVER, "1500",
        PW_KEY_AUDIO_RATE, "48000",
        PW_KEY_AUDIO_CHANNELS, "2",
        NULL);
    struct pw_stream *stream = pw_stream_new_simple(
        pw_main_loop_get_loop(b->loop), "ubuntuvm-audio-output",
        props, &playback_events, b);
    if (!stream) return NULL;

    uint8_t pod_buf[1024];
    struct spa_pod_builder builder = SPA_POD_BUILDER_INIT(pod_buf, sizeof(pod_buf));
    struct spa_audio_info_raw info = {
        .format = SPA_AUDIO_FORMAT_S16_LE,
        .rate = AUDIO_RATE,
        .channels = PLAYBACK_CHANNELS,
        .position = { SPA_AUDIO_CHANNEL_FL, SPA_AUDIO_CHANNEL_FR },
    };
    const struct spa_pod *params[1] = {
        spa_format_audio_raw_build(&builder, SPA_PARAM_EnumFormat, &info),
    };
    if (pw_stream_connect(stream, PW_DIRECTION_INPUT, PW_ID_ANY,
                          PW_STREAM_FLAG_MAP_BUFFERS, params, 1) < 0) {
        pw_stream_destroy(stream);
        return NULL;
    }
    return stream;
}

static struct pw_stream *create_capture_source(struct bridge *b)
{
    struct pw_properties *props = pw_properties_new(
        PW_KEY_MEDIA_TYPE, "Audio",
        PW_KEY_MEDIA_CLASS, "Audio/Source",
        PW_KEY_NODE_NAME, "ubuntuvm_input",
        PW_KEY_NODE_DESCRIPTION, "Android Microphone",
        PW_KEY_NODE_NICK, "Android Microphone",
        PW_KEY_PRIORITY_SESSION, "1500",
        PW_KEY_PRIORITY_DRIVER, "1500",
        PW_KEY_AUDIO_RATE, "48000",
        PW_KEY_AUDIO_CHANNELS, "1",
        NULL);
    struct pw_stream *stream = pw_stream_new_simple(
        pw_main_loop_get_loop(b->loop), "ubuntuvm-audio-input",
        props, &capture_events, b);
    if (!stream) return NULL;

    uint8_t pod_buf[1024];
    struct spa_pod_builder builder = SPA_POD_BUILDER_INIT(pod_buf, sizeof(pod_buf));
    struct spa_audio_info_raw info = {
        .format = SPA_AUDIO_FORMAT_S16_LE,
        .rate = AUDIO_RATE,
        .channels = CAPTURE_CHANNELS,
        .position = { SPA_AUDIO_CHANNEL_MONO },
    };
    const struct spa_pod *params[1] = {
        spa_format_audio_raw_build(&builder, SPA_PARAM_EnumFormat, &info),
    };
    if (pw_stream_connect(stream, PW_DIRECTION_OUTPUT, PW_ID_ANY,
                          PW_STREAM_FLAG_MAP_BUFFERS, params, 1) < 0) {
        pw_stream_destroy(stream);
        return NULL;
    }
    return stream;
}

int main(int argc, char **argv)
{
    signal(SIGPIPE, SIG_IGN);
    pw_init(&argc, &argv);

    struct bridge b;
    memset(&b, 0, sizeof(b));
    b.listen_fd = -1;
    b.client_fd = -1;
    b.pending_fd = -1;
    ring_init(&b.tx, b.tx_storage, sizeof(b.tx_storage));
    ring_init(&b.capture_ring, b.capture_storage, sizeof(b.capture_storage));
    read_token_from_cmdline(&b);

    b.loop = pw_main_loop_new(NULL);
    if (!b.loop) {
        fputs("Cannot create PipeWire main loop.\n", stderr);
        pw_deinit();
        return 1;
    }

    struct pw_loop *pw_loop = pw_main_loop_get_loop(b.loop);
    pw_loop_add_signal(pw_loop, SIGINT, on_signal, &b);
    pw_loop_add_signal(pw_loop, SIGTERM, on_signal, &b);

    b.playback = create_playback_sink(&b);
    b.capture = create_capture_source(&b);
    if (!b.playback || !b.capture) {
        fputs("Cannot create PipeWire audio bridge streams.\n", stderr);
        if (b.playback) pw_stream_destroy(b.playback);
        if (b.capture) pw_stream_destroy(b.capture);
        pw_main_loop_destroy(b.loop);
        pw_deinit();
        return 1;
    }

    if (!try_bind_listener(&b)) {
        b.bind_timer = pw_loop_add_timer(pw_loop, on_bind_timer, &b);
        struct timespec interval = { .tv_sec = 1, .tv_nsec = 0 };
        pw_loop_update_timer(pw_loop, b.bind_timer, &interval, &interval, false);
    }

    pw_main_loop_run(b.loop);

    close_pending(&b);
    close_client(&b);
    if (b.bind_timer) pw_loop_destroy_source(pw_loop, b.bind_timer);
    if (b.listen_source) pw_loop_destroy_source(pw_loop, b.listen_source);
    if (b.listen_fd >= 0) close(b.listen_fd);
    pw_stream_destroy(b.playback);
    pw_stream_destroy(b.capture);
    pw_main_loop_destroy(b.loop);
    pw_deinit();
    return b.stream_error ? 1 : 0;
}
