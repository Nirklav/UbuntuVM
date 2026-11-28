#include <stdio.h>
#include <string.h>
#include <sys/reboot.h>
#include <sys/wait.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc == 2 && strcmp(argv[1], "--child") == 0) {
        return 42;
    }

    int status = 0;
    pid_t child = fork();
    if (child == 0) {
        execl("/init", "init", "--child", (char *) NULL);
        _exit(1);
    }
    if (child > 0 && waitpid(child, &status, 0) == child
            && WIFEXITED(status) && WEXITSTATUS(status) == 42) {
        puts("UBUNTUVM_UML_PROBE_PASS");
    } else {
        puts("UBUNTUVM_UML_PROBE_FAIL");
    }
    fflush(stdout);
    if (reboot(RB_POWER_OFF) < 0) {
        perror("UML poweroff");
    }
    return 1;
}
