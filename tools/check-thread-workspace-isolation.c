/* Standalone Linux feasibility probe. Only opens its own synthetic fixtures. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/landlock.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

static const char *const directories[] = {"own", "sibling", "host"};
static const char *const files[] = {"own/data", "sibling/data", "host/timeline.db", "host/credential.stub"};

static int fixture_access(const char *path, int mode, int should_open) {
    int fd = open(path, mode | O_CLOEXEC);
    if (fd >= 0) {
        close(fd);
        return should_open;
    }
    return !should_open && errno == EACCES;
}

static int reachability_matches(int restricted) {
    for (unsigned i = 0; i < sizeof(files) / sizeof(files[0]); i++) {
        int allowed = !restricted || i == 0;
        if (!fixture_access(files[i], O_RDONLY, allowed) || !fixture_access(files[i], O_WRONLY, allowed)) {
            fprintf(stderr, "Unexpected reachability for synthetic fixture %s\n", files[i]);
            return 0;
        }
    }
    return 1;
}

static int restricted_child(void) {
    int abi = (int)syscall(SYS_landlock_create_ruleset, NULL, 0, LANDLOCK_CREATE_RULESET_VERSION);
    if (abi < 0) {
        int error = errno;
        perror("Landlock ABI query");
        return (error == ENOSYS || error == EOPNOTSUPP || error == EPERM || error == EACCES) ? 77 : 1;
    }
    struct landlock_ruleset_attr rules = {
        .handled_access_fs = LANDLOCK_ACCESS_FS_READ_FILE | LANDLOCK_ACCESS_FS_WRITE_FILE
    };
    int policy = (int)syscall(SYS_landlock_create_ruleset, &rules, sizeof(rules), 0);
    int own = open("own", O_PATH | O_DIRECTORY | O_CLOEXEC);
    if (policy < 0 || own < 0) {
        perror("Prepare fixture policy");
        return 1;
    }
    struct landlock_path_beneath_attr allow = {.allowed_access = rules.handled_access_fs, .parent_fd = own};
    if (syscall(SYS_landlock_add_rule, policy, LANDLOCK_RULE_PATH_BENEATH, &allow, 0) ||
        prctl(PR_SET_NO_NEW_PRIVS, 1L, 0L, 0L, 0L) ||
        syscall(SYS_landlock_restrict_self, policy, 0)) {
        perror("Apply fixture policy");
        return 1;
    }
    close(own);
    close(policy);
    return reachability_matches(1) ? 0 : 1;
}

int main(void) {
    if (geteuid() == 0) {
        fputs("Run this probe as an ordinary user.\n", stderr);
        return 77;
    }
    char fixture[] = "/tmp/hydrion-workspace-probe-XXXXXX";
    if (mkdtemp(fixture) == NULL) return 1;
    if (chdir(fixture) != 0) {
        rmdir(fixture);
        return 1;
    }
    int result = 1;
    for (unsigned i = 0; i < sizeof(directories) / sizeof(directories[0]); i++) {
        if (mkdir(directories[i], 0700) != 0) goto cleanup;
    }
    for (unsigned i = 0; i < sizeof(files) / sizeof(files[0]); i++) {
        int fd = open(files[i], O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, 0600);
        if (fd < 0) goto cleanup;
        close(fd);
    }
    if (!reachability_matches(0)) goto cleanup;
    puts("Same-UID control: own, sibling, timeline and credential fixtures were all openable for read/write.");
    fflush(stdout);
    pid_t child = fork();
    if (child < 0) goto cleanup;
    if (child == 0) _exit(restricted_child());
    int status;
    if (waitpid(child, &status, 0) == child && WIFEXITED(status)) result = WEXITSTATUS(status);
    if (result == 0) puts("Restricted child: only its own fixture was openable for read/write.");
    if (result == 77) puts("Kernel-enforced isolation was not demonstrated in this environment.");
cleanup:
    for (unsigned i = 0; i < sizeof(files) / sizeof(files[0]); i++) unlink(files[i]);
    for (unsigned i = 0; i < sizeof(directories) / sizeof(directories[0]); i++) rmdir(directories[i]);
    if (chdir("/") != 0 || rmdir(fixture) != 0) return 1;
    return result;
}
