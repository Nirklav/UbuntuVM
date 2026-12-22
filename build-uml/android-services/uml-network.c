// SPDX-License-Identifier: MIT

#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <glib.h>
#include <limits.h>
#include <poll.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>

#include <slirp/libslirp.h>

enum { MAX_QUEUED_BYTES = 1024 * 1024, PACKET_BUDGET = 64 };

typedef struct {
    int link;
    GQueue pending;
    size_t pending_bytes;
} Network;

static bool send_frame(Network *network, const void *data, size_t size)
{
    ssize_t sent;
    do {
        sent = send(network->link, data, size, MSG_DONTWAIT | MSG_NOSIGNAL);
    } while (sent < 0 && errno == EINTR);
    return sent >= 0 || (errno != EAGAIN && errno != EWOULDBLOCK);
}

static slirp_ssize_t send_packet(const void *data, size_t size, void *opaque)
{
    Network *network = opaque;
    if (g_queue_is_empty(&network->pending) && send_frame(network, data, size)) {
        return size;
    }
    if (size <= MAX_QUEUED_BYTES - network->pending_bytes) {
        g_queue_push_tail(&network->pending, g_bytes_new(data, size));
        network->pending_bytes += size;
    }
    return size;
}

static void flush_frames(Network *network)
{
    for (int i = 0; i < PACKET_BUDGET; i++) {
        GBytes *packet = g_queue_peek_head(&network->pending);
        if (!packet) return;
        gsize size;
        const void *data = g_bytes_get_data(packet, &size);
        if (!send_frame(network, data, size)) return;
        network->pending_bytes -= size;
        g_bytes_unref(g_queue_pop_head(&network->pending));
    }
}

static int64_t clock_get_ns(void *opaque)
{
    (void)opaque;
    return g_get_monotonic_time() * 1000;
}

static void guest_error(const char *message, void *opaque)
{
    (void)opaque;
    fprintf(stderr, "UML network: %s\n", message);
}

static void notify(void *opaque)
{
    /* Slirp and every caller of its API run on the poll thread. */
    (void)opaque;
}

static void track_socket(slirp_os_socket fd, void *opaque)
{
    /* Rebuild the poll set from Slirp's current sockets on every iteration. */
    (void)fd;
    (void)opaque;
}

static int add_poll(slirp_os_socket fd, int events, void *opaque)
{
    GArray *fds = opaque;
    struct pollfd entry = { .fd = fd };
    if (events & SLIRP_POLL_IN) entry.events |= POLLIN;
    if (events & SLIRP_POLL_OUT) entry.events |= POLLOUT;
    if (events & SLIRP_POLL_PRI) entry.events |= POLLPRI;
    g_array_append_val(fds, entry);
    return fds->len - 1;
}

static int get_revents(int index, void *opaque)
{
    short ready = g_array_index((GArray *)opaque, struct pollfd, index).revents;
    int events = 0;
    if (ready & POLLIN) events |= SLIRP_POLL_IN;
    if (ready & POLLOUT) events |= SLIRP_POLL_OUT;
    if (ready & POLLPRI) events |= SLIRP_POLL_PRI;
    if (ready & (POLLERR | POLLNVAL)) events |= SLIRP_POLL_ERR;
    if (ready & POLLHUP) events |= SLIRP_POLL_HUP;
    return events;
}

static void read_frames(Network *network, Slirp *slirp)
{
    unsigned char packet[65536];
    for (int i = 0; i < PACKET_BUDGET; i++) {
        ssize_t size = recv(network->link, packet, sizeof(packet), MSG_DONTWAIT);
        if (size <= 0) break;
        slirp_input(slirp, packet, size);
    }
}

static int run_network(Network *network, Slirp *slirp)
{
    GArray *fds = g_array_new(false, false, sizeof(struct pollfd));
    for (;;) {
        struct pollfd link = { .fd = network->link, .events = POLLIN };
        if (!g_queue_is_empty(&network->pending)) link.events |= POLLOUT;
        g_array_set_size(fds, 0);
        g_array_append_val(fds, link);
        uint32_t timeout = UINT32_MAX;
        slirp_pollfds_fill_socket(slirp, &timeout, add_poll, fds);
        int ready = poll((struct pollfd *)fds->data, fds->len,
                         timeout <= INT_MAX ? (int)timeout : -1);
        if (ready < 0) {
            if (errno == EINTR) continue;
            perror("UML network poll");
            break;
        }
        slirp_pollfds_poll(slirp, false, get_revents, fds);
        short events = g_array_index(fds, struct pollfd, 0).revents;
        if (events & (POLLERR | POLLHUP | POLLNVAL)) break;
        if (events & POLLOUT) flush_frames(network);
        if (events & POLLIN) read_frames(network, slirp);
    }
    g_array_unref(fds);
    return 1;
}

static int forward_port(Slirp *slirp, const char *path, struct in_addr address, uint16_t port)
{
    struct sockaddr_un local = { .sun_family = AF_UNIX };
    snprintf(local.sun_path, sizeof(local.sun_path), "%s", path);
    const struct sockaddr_in guest = {
        .sin_family = AF_INET,
        .sin_port = htons(port),
        .sin_addr = address,
    };
    return slirp_add_hostxfwd(slirp, (const struct sockaddr *)&local, sizeof(local),
                             (const struct sockaddr *)&guest, sizeof(guest), 0);
}

static void add_user_port_forwards(Slirp *slirp, struct in_addr guest_addr)
{
    const char *spec = getenv("UBUNTUVM_PORT_FORWARDS");
    if (!spec || !*spec) return;

    struct in_addr loopback = { .s_addr = htonl(INADDR_LOOPBACK) };
    int count = 0;
    const char *cursor = spec;
    while (*cursor && count < 16) {
        const char *comma = strchr(cursor, ',');
        size_t len = comma ? (size_t)(comma - cursor) : strlen(cursor);
        if (len > 0 && len < 32) {
            char item[32];
            memcpy(item, cursor, len);
            item[len] = '\0';
            char *colon = strchr(item, ':');
            if (colon) {
                *colon = '\0';
                char *end1 = NULL, *end2 = NULL;
                long host_port = strtol(item, &end1, 10);
                long guest_port = strtol(colon + 1, &end2, 10);
                if (end1 != item && *end1 == '\0' && end2 != colon + 1 && *end2 == '\0'
                        && host_port >= 1024 && host_port <= 65535
                        && guest_port >= 1 && guest_port <= 65535
                        && (guest_port < 5900 || guest_port > 5903)) {
                    if (slirp_add_hostfwd(slirp, 0, loopback, (int)host_port,
                                          guest_addr, (int)guest_port) == 0) {
                        count++;
                    } else {
                        fprintf(stderr, "UML network: cannot forward 127.0.0.1:%ld -> %ld\n",
                                host_port, guest_port);
                    }
                }
            }
        }
        if (!comma) break;
        cursor = comma + 1;
    }
}

int main(int argc, char **argv)
{
    if (argc != 2) {
        fputs("Usage: uml-network LINK_FD\n", stderr);
        return 2;
    }
    char *end;
    long fd = strtol(argv[1], &end, 10);
    if (end == argv[1] || *end || fd < 0 || fd > INT_MAX) return 2;
    Network network = { .link = fd };
    const SlirpConfig config = {
        .version = 6,
        .in_enabled = true,
        .disable_host_loopback = true,
        .vnetwork = { .s_addr = inet_addr("10.0.2.0") },
        .vnetmask = { .s_addr = inet_addr("255.255.255.0") },
        .vhost = { .s_addr = inet_addr("10.0.2.2") },
        .vdhcp_start = { .s_addr = inet_addr("10.0.2.15") },
        .vnameserver = { .s_addr = inet_addr("10.0.2.3") },
    };
    /* IPv4 only. Slirp handles its TCP timers through poll and only uses
     * application timer callbacks for IPv6 router advertisements. */
    const SlirpCb callbacks = {
        .send_packet = send_packet,
        .guest_error = guest_error,
        .clock_get_ns = clock_get_ns,
        .notify = notify,
        .register_poll_socket = track_socket,
        .unregister_poll_socket = track_socket,
    };
    Slirp *slirp = slirp_new(&config, &callbacks, &network);
    if (!slirp) {
        fputs("Cannot initialize UML network.\n", stderr);
        return 1;
    }
    int result = 1;
    if (forward_port(slirp, "desktop.sock", config.vdhcp_start, 5900) == 0) {
        if (forward_port(slirp, "apps.sock", config.vdhcp_start, 5901) != 0) {
            fputs("Cannot open the UML application window socket.\n", stderr);
        }
        if (forward_port(slirp, "audio.sock", config.vdhcp_start, 5902) != 0) {
            fputs("Cannot open the UML audio socket.\n", stderr);
        }
        if (forward_port(slirp, "sync.sock", config.vdhcp_start, 5903) != 0) {
            fputs("Cannot open the UML host sync socket.\n", stderr);
        }
        add_user_port_forwards(slirp, config.vdhcp_start);
        result = run_network(&network, slirp);
    } else {
        fputs("Cannot open the UML desktop input socket.\n", stderr);
    }
    slirp_cleanup(slirp);
    g_queue_clear_full(&network.pending, (GDestroyNotify)g_bytes_unref);
    return result;
}
