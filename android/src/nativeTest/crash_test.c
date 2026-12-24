#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>

extern int duckpanel_install(const char *);
extern void duckpanel_uninstall(void);
extern int duckpanel_test_fault_after_first_write;
extern uintptr_t duckpanel_test_strip(uintptr_t);

__attribute__((noinline)) void crash_c(void) { *(volatile int *)0 = 1; }
__attribute__((noinline)) void crash_b(void) { crash_c(); }
__attribute__((noinline)) void crash_a(void) { crash_b(); }

enum scenario { WALK, ABORT_CASE, PREVIOUS, CHAIN, REPLACE, LEAVE, FAULT, BAD_FP, BOTH, RESTORE, PAC };
static int marker;
static atomic_int hits, ready;
static struct sigaction saved;
static enum scenario scenario;

static void previous(int sig) {
    write(marker, "x", 1);
    atomic_fetch_add(&hits, 1);
    if (scenario == BOTH) {
        while (atomic_load(&hits) < 2) {}
        // A direct delivery to the restored handler would retry the fault on return.
        // SIGSEGV is blocked on both threads until sigsuspend unmasks it.
        sigset_t empty;
        sigemptyset(&empty);
        signal(sig, SIG_DFL);
        kill(getpid(), sig);
        for (;;) sigsuspend(&empty);
    }
}

static void later(int sig, siginfo_t *info, void *uc) {
    if (scenario == CHAIN) saved.sa_sigaction(sig, info, uc);
    else {
        signal(sig, SIG_DFL);
        raise(sig);
    }
}

static void *race(void *unused) {
    atomic_fetch_add(&ready, 1);
    while (atomic_load(&ready) < 2) {}
    crash_a();
    return NULL;
}

static void child(void) {
    alarm(5);
    signal(SIGSEGV, previous);
    if (!duckpanel_install("record")) _exit(2);
    if (scenario == ABORT_CASE) abort();
    if (scenario == RESTORE) {
        duckpanel_uninstall();
        struct sigaction current;
        sigaction(SIGSEGV, NULL, &current);
        _exit(current.sa_handler != previous);
    }
    if (scenario == CHAIN || scenario == REPLACE || scenario == LEAVE) {
        struct sigaction action = {.sa_flags = SA_SIGINFO, .sa_sigaction = later};
        sigaction(SIGSEGV, &action, &saved);
        if (scenario == LEAVE) {
            duckpanel_uninstall();
            sigaction(SIGSEGV, NULL, &saved);
            _exit(saved.sa_sigaction != later);
        }
    }
    if (scenario == BOTH) {
        pthread_t other;
        pthread_create(&other, NULL, race, NULL);
        race(NULL);
    }
    if (scenario == FAULT) duckpanel_test_fault_after_first_write = 1;
    if (scenario == BAD_FP) {
        // Put the bogus fp inside the walk window. Delivery uses the alternate stack.
        void *hole = mmap(NULL, 65536, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (hole == MAP_FAILED || munmap(hole, 65536)) _exit(4);
        __asm__ volatile("mov sp, %0\n add x29, sp, #16\n mov x9, #0\n str wzr, [x9]"
                         : : "r"(hole) : "x9", "memory");
        __builtin_unreachable();
    }
    crash_a();
    _exit(3);
}

static int pac(void) {
    if (!(getauxval(AT_HWCAP) & HWCAP_PACA)) return -1;
    uintptr_t code = (uintptr_t)crash_a;
    register uintptr_t x17 __asm__("x17") = code, x16 __asm__("x16") = 42;
    __asm__("hint #8" : "+r"(x17) : "r"(x16)); // pacia1716
    uintptr_t high = code | 0x7full << 48 | 0xffull << 56;
    return x17 != code && duckpanel_test_strip(x17) == code && duckpanel_test_strip(high) == code &&
           duckpanel_test_strip(code) == code;
}

static int mapped(char *data, uintptr_t address) {
    for (char *line = strstr(data, "\nmaps\n"); line && (line = strchr(line + 1, '\n')) &&
         strncmp(line + 1, "maps-end", 8);) {
        char *end;
        uintptr_t low = strtoul(line + 1, &end, 16), high = strtoul(end + 1, NULL, 16);
        if (low <= address && address < high) return 1;
    }
    return 0;
}

static int test(enum scenario which) {
    if (which == PAC) return pac();
    scenario = which;
    unlink("record");
    marker = open("marker", O_RDWR | O_CREAT | O_TRUNC, 0600);
    pid_t pid = fork();
    if (!pid) child();
    int status;
    if (pid < 0 || waitpid(pid, &status, 0) != pid) return 0;
    int count = lseek(marker, 0, SEEK_END);
    close(marker);
    if (which == RESTORE || which == LEAVE) return status == 0 && access("record", F_OK);
    int sig = which == ABORT_CASE ? SIGABRT : SIGSEGV;
    if (!WIFSIGNALED(status) || WTERMSIG(status) != sig) return 0;
    static char data[5 << 20];
    int fd = open("record", O_RDONLY);
    ssize_t n = read(fd, data, sizeof(data)-1);
    close(fd);
    if (which == REPLACE) return n == 0;
    if (n <= 0) return 0;
    data[n] = 0;
    if (strncmp(data, "duckpanel-native 1\n", 19) || strstr(data+1, "duckpanel-native") ||
        !strstr(data, sig == SIGABRT ? "\nsignal 6\n" : "\nsignal 11\n") ||
        !strstr(data, "\nframes-end\n")) return 0;
    if (which == FAULT) return !strstr(data, "\nmaps\n");
    if (which == BOTH) return count == 2;
    if (which != ABORT_CASE && count != 1) return 0;
    if (which == BAD_FP) {
        char *first = strstr(data, "\nframe ");
        char *second = first ? strstr(first + 1, "\nframe ") : NULL;
        return first && (!second || !strstr(second + 1, "\nframe "));
    }
    if (which != WALK) return 1;
    const char *names[] = {"crash_c", "crash_b", "crash_a"};
    char *line = data;
    for (int i = 0; i < 3; i++) {
        Dl_info info;
        line = strstr(line, "\nframe ");
        if (!line) return 0;
        line += 7;
        if (!dladdr((void *)strtoul(line, NULL, 16), &info) || !info.dli_sname ||
            strcmp(info.dli_sname, names[i])) return 0;
    }
    for (line = data; (line = strstr(line, "\nframe ")); )
        if (!mapped(data, strtoul(line += 7, NULL, 16))) return 0;
    return strstr(data, "\nmaps\n") && strstr(data, "\nmaps-end\n");
}

int main(void) {
    const char *names[] = {"walk","abort","previous","chain","replace","leave","fault","bad fp","both","restore","pac"};
    int failed = 0;
    for (int i = WALK; i <= PAC; i++) {
        int ok = test(i);
        if (ok < 0) printf("SKIP %s (no pointer authentication)\n", names[i]);
        else printf("%s %s\n", ok ? "PASS" : "FAIL", names[i]);
        failed |= !ok;
    }
    unlink("marker");
    unlink("record");
    return failed;
}
