/* SPDX-License-Identifier: GPL-2.0-or-later */
#ifndef UML_DISPLAY_PROTOCOL_H
#define UML_DISPLAY_PROTOCOL_H

#include <errno.h>
#include <stdint.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

enum {
    UML_DISPLAY_ACK = 1,
    UML_DISPLAY_FALLBACK = 2,
    UML_DISPLAY_RELEASE = 3,
    UML_DISPLAY_WINDOW_FRAME = 4,
    UML_DISPLAY_BUFFER_COUNT = 3,
    UML_DISPLAY_WINDOW_COUNT = 3,
    UML_DISPLAY_HARDWARE_FRAME = -1,
    UML_DISPLAY_NEW_BUFFER = 1,
    UML_DISPLAY_FLIP_Y = 2,
};

/* UFB2 retains UFB1's memfd and eight big-endian frame words. A hardware
 * frame replaces x/y/w/h with -1, pool generation, slot, flags. It carries
 * an acquire fence fd and, for a new or replaced slot, a separate AHB packet.
 * FLIP_Y requests vertical reflection of the entire buffer at presentation.
 * RELEASE is a packet of three big-endian words (type, generation, slot)
 * with an optional release fence fd. The one-byte ACK still protects the
 * cursor in the memfd, independently of the hardware buffer's lifetime. */
/* UFW1 uses the same hardware frame and release packets, with no memfd.
 * The client requests a frame with five words (4, stream, resource, width, height).
 * A connection carries one stream. The source stays immutable until the acquire
 * fence for the requested frame has signalled. */
static inline ssize_t uml_display_send(int socket, const void *data, size_t size, int fd)
{
    struct iovec iov = { .iov_base = (void *)data, .iov_len = size };
    union {
        struct cmsghdr align;
        char bytes[CMSG_SPACE(sizeof(int))];
    } control = { 0 };
    struct msghdr msg = { .msg_iov = &iov, .msg_iovlen = 1 };

    if (fd >= 0) {
        msg.msg_control = control.bytes;
        msg.msg_controllen = sizeof(control.bytes);
        struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN(sizeof(fd));
        memcpy(CMSG_DATA(cmsg), &fd, sizeof(fd));
    }
    ssize_t len;
    do {
        len = sendmsg(socket, &msg, MSG_NOSIGNAL | MSG_DONTWAIT);
    } while (len < 0 && errno == EINTR);
    return len;
}

static inline ssize_t uml_display_receive(int socket, void *data, size_t size, int *fd)
{
    struct iovec iov = { .iov_base = data, .iov_len = size };
    union {
        struct cmsghdr align;
        char bytes[CMSG_SPACE(sizeof(int))];
    } control;
    struct msghdr msg = {
        .msg_iov = &iov, .msg_iovlen = 1,
        .msg_control = control.bytes, .msg_controllen = sizeof(control.bytes),
    };
    ssize_t len;

    *fd = -1;
    do {
        len = recvmsg(socket, &msg, MSG_CMSG_CLOEXEC);
    } while (len < 0 && errno == EINTR);
    if (len < 0) {
        return len;
    }
    int invalid = msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC);
    for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg); cmsg;
         cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level != SOL_SOCKET || cmsg->cmsg_type != SCM_RIGHTS) {
            invalid = 1;
            continue;
        }
        size_t bytes = cmsg->cmsg_len - CMSG_LEN(0);
        for (size_t offset = 0; offset + sizeof(int) <= bytes; offset += sizeof(int)) {
            int received;
            memcpy(&received, CMSG_DATA(cmsg) + offset, sizeof(received));
            if (*fd >= 0) {
                close(received);
                invalid = 1;
            } else {
                *fd = received;
            }
        }
    }
    if (invalid) {
        if (*fd >= 0) {
            close(*fd);
            *fd = -1;
        }
        errno = EMSGSIZE;
        return -1;
    }
    return len;
}

#endif
