#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define GPU_SOCKET "virtio-gpu.sock"
#define FRAMEBUFFER_SOCKET "framebuffer.sock"
#define MCONSOLE_WAIT_MS 15000
#define GRACEFUL_SHUTDOWN_MS 120000
#define EXIT_SHUTDOWN_TIMEOUT 124 /* VmService.UML_SHUTDOWN_TIMEOUT_EXIT */

static void prepare_child(pid_t parent, int fd)
{
    sigset_t signals;
    sigemptyset(&signals);
    int input = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (setpgid(0, 0) < 0 || sigprocmask(SIG_SETMASK, &signals, NULL) < 0 ||
            prctl(PR_SET_PDEATHSIG, SIGKILL) < 0 || getppid() != parent ||
            fcntl(fd, F_SETFD, 0) < 0 || input < 0 || dup2(input, STDIN_FILENO) < 0) {
        perror("UML child setup");
        _exit(127);
    }
    if (input != STDIN_FILENO) close(input);
}

static int64_t milliseconds(void)
{
    struct timespec time;
    clock_gettime(CLOCK_MONOTONIC, &time);
    return (int64_t)time.tv_sec * 1000 + time.tv_nsec / 1000000;
}

/* Ask the guest to run its normal shutdown on the private mconsole socket. */
static int request_poweroff(void)
{
    const struct sockaddr_un address = { .sun_family = AF_UNIX, .sun_path = "guest/mconsole" };
    const struct {
        uint32_t magic, version, length;
        char command[512];
    } request = { 0xcafebabe, 2, sizeof("poweroff") - 1, "poweroff" };
    int fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0)
        return 0;
    ssize_t sent = sendto(fd, &request, sizeof(request), 0,
            (const struct sockaddr *)&address, sizeof(address));
    close(fd);
    return sent == (ssize_t)sizeof(request);
}

static int collect(pid_t pid, int *status)
{
    siginfo_t info = {0};
    if (waitid(P_PID, pid, &info, WEXITED | WNOHANG | WNOWAIT) < 0 || info.si_pid == 0)
        return 0;
    /* The unreaped leader keeps its PID reserved while its group is stopped. */
    kill(-pid, SIGKILL);
    while (waitpid(pid, status, 0) < 0 && errno == EINTR) {}
    return 1;
}

static void terminate(pid_t pid)
{
    if (pid <= 0)
        return;
    kill(-pid, SIGKILL);
    kill(pid, SIGKILL);
    while (waitpid(pid, NULL, 0) < 0 && errno == EINTR) {}
}

static int local_listener(const char *path, int type)
{
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    snprintf(address.sun_path, sizeof(address.sun_path), "%s", path);
    int fd = socket(AF_UNIX, type | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);

    if (fd < 0) return -1;
    if (bind(fd, (const struct sockaddr *)&address, sizeof(address)) == 0 &&
            listen(fd, 1) == 0) return fd;
    int error = errno;
    close(fd);
    errno = error;
    return -1;
}

int main(int argc, char **argv)
{
    if (argc < 5) {
        fputs("Usage: supervisor NETWORK GRAPHICS KERNEL KERNEL_ARGS...\n", stderr);
        return 2;
    }
    sigset_t signals;
    sigemptyset(&signals);
    sigaddset(&signals, SIGTERM);
    sigaddset(&signals, SIGINT);
    sigaddset(&signals, SIGHUP);
    sigaddset(&signals, SIGCHLD);
    /* Keep cleaning up if the Android process closes the console pipe. */
    sigaddset(&signals, SIGPIPE);
    int network[2];
    if (sigprocmask(SIG_BLOCK, &signals, NULL) < 0 ||
            socketpair(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0, network) < 0) {
        perror("UML supervisor setup");
        return 1;
    }
    int buffer_size = 1024 * 1024;
    for (int i = 0; i < 2; i++) {
        setsockopt(network[i], SOL_SOCKET, SO_RCVBUF, &buffer_size, sizeof(buffer_size));
        setsockopt(network[i], SOL_SOCKET, SO_SNDBUF, &buffer_size, sizeof(buffer_size));
    }

    int display = local_listener(GPU_SOCKET, SOCK_STREAM);
    if (display < 0) {
        perror("UML GPU socket");
        return 1;
    }
    int framebuffer = local_listener(FRAMEBUFFER_SOCKET, SOCK_SEQPACKET);
    if (framebuffer < 0) {
        perror("UML framebuffer socket");
        return 1;
    }

    pid_t parent = getpid();
    pid_t router = fork();
    if (router == 0) {
        close(network[0]);
        prepare_child(parent, network[1]);
        char link_fd[16];
        snprintf(link_fd, sizeof(link_fd), "%d", network[1]);
        execl(argv[1], argv[1], link_fd, (char *)NULL);
        perror("UML network router");
        _exit(127);
    }
    if (router < 0) {
        perror("UML router fork");
        return 1;
    }

    pid_t graphics = fork();
    if (graphics == 0) {
        prepare_child(parent, display);
        if (fcntl(framebuffer, F_SETFD, 0) < 0) {
            perror("UML framebuffer listener fd");
            _exit(127);
        }
        char display_fd[16], framebuffer_fd[16];
        snprintf(display_fd, sizeof(display_fd), "%d", display);
        snprintf(framebuffer_fd, sizeof(framebuffer_fd), "%d", framebuffer);
        execl(argv[2], argv[2], display_fd, framebuffer_fd, (char *)NULL);
        perror("UML graphics backend");
        _exit(127);
    }
    close(display);
    close(framebuffer);
    if (graphics < 0) {
        perror("UML graphics fork");
        terminate(router);
        return 1;
    }

    pid_t guest = fork();
    if (guest == 0) {
        close(network[1]);
        prepare_child(parent, network[0]);
        char net[64];
        snprintf(net, sizeof(net), "vec0:transport=fd,fd=%d", network[0]);
        char *arguments[argc + 3];
        arguments[0] = argv[3];
        arguments[1] = net;
        arguments[2] = "virtio_uml.device=" GPU_SOCKET ":16";
        arguments[3] = "ubuntuvm.display=virtio-gpu";
        arguments[4] = "console=ttyUML0";
        arguments[5] = "systemd.getty_auto=no";
        for (int i = 4; i < argc; i++)
            arguments[i + 2] = argv[i];
        arguments[argc + 2] = NULL;
        execv(argv[3], arguments);
        perror("UML kernel");
        _exit(127);
    }
    close(network[0]);
    close(network[1]);
    if (guest < 0) {
        perror("UML guest fork");
        terminate(router);
        terminate(graphics);
        return 1;
    }

    int status = 0, backend_status = 0, poweroff_sent = 0, force_kill = 0;
    int graphics_failed = 0;
    int64_t deadline = 0;
    struct pollfd input = { .fd = STDIN_FILENO, .events = POLLIN };
    for (;;) {
        if (collect(guest, &status)) {
            terminate(router);
            terminate(graphics);
            if (WIFEXITED(status) && router > 0 && !graphics_failed) {
                int exit_code = WEXITSTATUS(status);
                if (exit_code != EXIT_SHUTDOWN_TIMEOUT) return exit_code;
            }
            return EXIT_FAILURE;
        }
        if (router > 0 && collect(router, &backend_status)) {
            fputs("UML network router exited.\n", stderr);
            router = -1;
            if (!deadline)
                deadline = milliseconds() + MCONSOLE_WAIT_MS;
        }
        if (graphics > 0 && collect(graphics, &backend_status)) {
            /* During poweroff UML closes the vhost socket before the kernel
             * process exits. libvhost-user can finish successfully first. */
            graphics_failed = !poweroff_sent || !WIFEXITED(backend_status) ||
                              WEXITSTATUS(backend_status) != EXIT_SUCCESS;
            if (graphics_failed) {
                if (WIFSIGNALED(backend_status))
                    fprintf(stderr, "UML graphics backend killed by signal %d.\n", WTERMSIG(backend_status));
                else
                    fprintf(stderr, "UML graphics backend exited with code %d.\n", WEXITSTATUS(backend_status));
            }
            graphics = -1;
            if (!deadline)
                deadline = milliseconds() + MCONSOLE_WAIT_MS;
        }
        if (input.fd >= 0 && poll(&input, 1, 0) > 0) {
            char command;
            ssize_t count = read(STDIN_FILENO, &command, 1);
            if (count == 1) {
                if (command == 'k') {
                    force_kill = 1;
                    break;
                }
                if (command == 'q' && !deadline)
                    deadline = milliseconds() + MCONSOLE_WAIT_MS;
            } else {
                input.fd = -1;
            }
        }
        if (deadline) {
            if (milliseconds() >= deadline)
                break;
            if (!poweroff_sent && request_poweroff()) {
                poweroff_sent = 1;
                deadline = milliseconds() + GRACEFUL_SHUTDOWN_MS;
            }
        }
        struct timespec delay = { .tv_nsec = 200000000 };
        int signal = sigtimedwait(&signals, NULL, &delay);
        if ((signal == SIGTERM || signal == SIGINT || signal == SIGHUP) && !deadline)
            deadline = milliseconds() + MCONSOLE_WAIT_MS;
    }
    if (force_kill)
        fputs("UML force-stopped by request.\n", stderr);
    else
        fputs(poweroff_sent ? "UML shutdown timed out.\n" : "UML mconsole did not accept poweroff.\n", stderr);
    terminate(guest);
    terminate(router);
    terminate(graphics);
    return EXIT_SHUTDOWN_TIMEOUT;
}
