#include <signal.h>
#include <stdio.h>
#include <sys/prctl.h>
#include <sys/types.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc < 2) {
        return 2;
    }
    pid_t parent = getppid();
    if (prctl(PR_SET_PDEATHSIG, SIGTERM) == -1) {
        perror("prctl");
        return 1;
    }
    if (parent == 1 || getppid() != parent) {
        return 1;
    }
    execv(argv[1], &argv[1]);
    perror("execv");
    return 1;
}
