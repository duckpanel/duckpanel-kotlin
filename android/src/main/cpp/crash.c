#define _GNU_SOURCE
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

static const int signals[] = {SIGSEGV, SIGBUS, SIGFPE, SIGILL, SIGABRT, SIGTRAP, SIGSYS};
#define COUNT (sizeof(signals) / sizeof(signals[0]))
static struct sigaction previous[NSIG], default_action;
static int fd = -1, channel[2];
static char path[PATH_MAX];
static _Thread_local unsigned char alt[64 * 1024];
static _Thread_local stack_t old_stack;
static _Thread_local int installed_stack;

static atomic_int owner, finished;
static atomic_uint sequence;
static struct context {
    atomic_uint length;
    atomic_uchar bytes[12 * 1024];
} contexts[2];
_Static_assert(ATOMIC_INT_LOCK_FREE == 2 && ATOMIC_CHAR_LOCK_FREE == 2, "lock-free handler");
static char record[32 * 1024], maps[4096];
#ifdef DUCKPANEL_TESTING
int duckpanel_test_fault_after_first_write;
#endif

// Removes arm64 pointer authentication bits. xpaclri is a NOP on CPUs without them and keeps
// the top byte, which can carry a tag. User code addresses never set it, so it is cleared.
static inline uintptr_t strip(uintptr_t value) {
#ifdef __aarch64__
    register uintptr_t x30 __asm__("x30") = value;
    __asm__("hint #7" : "+r"(x30));
    return x30 & ~(0xffull << 56);
#else
    return value;
#endif
}

#ifdef DUCKPANEL_TESTING
uintptr_t duckpanel_test_strip(uintptr_t value) {
    return strip(value);
}
#endif

static char *literal(char *p, const char *s) {
    while (*s) *p++ = *s++;
    return p;
}

static char *number(char *p, uint64_t n, unsigned base) {
    char digits[20];
    unsigned i = 0;
    do {
        digits[i++] = "0123456789abcdef"[n % base];
        n /= base;
    } while (n);
    while (i) *p++ = digits[--i];
    return p;
}

static char *field(char *p, const char *key, int64_t value) {
    p = literal(p, key);
    if (value < 0) *p++ = '-';
    p = number(p, value < 0 ? 0 - (uint64_t)value : (uint64_t)value, 10);
    *p++ = '\n';
    return p;
}

static char *address(char *p, const char *key, uintptr_t value) {
    p = number(literal(p, key), value, 16);
    *p++ = '\n';
    return p;
}

static char *context(char *p) {
    unsigned seq = atomic_load(&sequence);
    struct context *c = &contexts[seq & 1];
    unsigned n = atomic_load(&c->length);
    char *end = field(p, "context ", n);
    for (unsigned i = 0; i < n; ++i) *end++ = atomic_load_explicit(&c->bytes[i], memory_order_relaxed);
    atomic_thread_fence(memory_order_acquire);
    if (seq != atomic_load(&sequence)) end = field(p, "context ", 0);
    *end++ = '\n';
    return end;
}

static char *frames(char *p, mcontext_t *m) {
#if defined(__x86_64__)
    return address(p, "frame 0x", strip(m->gregs[REG_RIP]));
#elif defined(__i386__)
    return address(p, "frame 0x", strip(m->gregs[REG_EIP]));
#else
#ifdef __aarch64__
    uintptr_t fp = m->regs[29], sp = m->sp, lr = strip(m->regs[30]), pc = strip(m->pc);
#else
    uintptr_t fp = m->arm_fp, sp = m->arm_sp, lr = m->arm_lr, pc = m->arm_pc;
#endif
    p = address(p, "frame 0x", pc);
    unsigned count = 1;
    while (count < 100 && fp >= sp && fp - sp < (1u << 20) && fp % sizeof(uintptr_t) == 0) {
        uintptr_t pair[2];
        // NDK Clang saves {previous fp, lr} at x29 on arm64 and r11 in ARM mode.
        if (write(channel[1], (void *)fp, sizeof(pair)) != sizeof(pair) ||
            read(channel[0], pair, sizeof(pair)) != sizeof(pair)) break;
        pair[1] = strip(pair[1]);
        if (lr && lr != pair[1]) {
            p = address(p, "frame 0x", lr);
            count++;
        }
        lr = 0;
        if (!pair[1]) break;
        p = address(p, "frame 0x", pair[1]);
        count++;
        if (pair[0] <= fp) break;
        fp = pair[0];
    }
    return lr ? address(p, "frame 0x", lr) : p;
#endif
}

static void capture(int pid, int tid, int sig, siginfo_t *info, ucontext_t *uc) {
    struct timespec now = {0};
    clock_gettime(CLOCK_REALTIME, &now);
    char *p = literal(record, "duckpanel-native 1\n");
    p = field(p, "pid ", pid);
    p = field(p, "tid ", tid);
    p = field(p, "signal ", sig);
    p = field(p, "code ", info->si_code);
    p = address(p, "fault 0x", (uintptr_t)info->si_addr);
    p = field(p, "time ", (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000);
    p = frames(context(p), &uc->uc_mcontext);
    p = literal(p, "frames-end\n");
    write(fd, record, p - record);
#ifdef DUCKPANEL_TESTING
    if (duckpanel_test_fault_after_first_write) *(volatile int *)0 = 1;
#endif
    int input = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
    if (input < 0) return;
    write(fd, "maps\n", 5);
    size_t left = 4 * 1024 * 1024;
    while (left) {
        ssize_t n = read(input, maps, left < sizeof(maps) ? left : sizeof(maps));
        if (n <= 0 || write(fd, maps, n) != n) break;
        left -= n;
    }
    close(input);
    write(fd, "maps-end\n", 9);
}

static void handler(int sig, siginfo_t *info, void *uc) {
    int tid = syscall(SYS_gettid), pid = syscall(SYS_getpid), expected = 0;
    if (atomic_compare_exchange_strong(&owner, &expected, tid)) {
        capture(pid, tid, sig, info, uc);
        atomic_store(&finished, 1);
    } else if (expected != tid) {
        const struct timespec pause = {0, 100000000};
        for (int i = 0; i < 10 && !atomic_load(&finished); ++i) nanosleep(&pause, NULL);
    }
    for (unsigned i = 0; i < COUNT; ++i) sigaction(signals[i], &previous[signals[i]], NULL);
    struct sigaction *old = &previous[sig];
    if (old->sa_handler != SIG_DFL && old->sa_handler != SIG_IGN) {
        if (old->sa_flags & SA_SIGINFO) old->sa_sigaction(sig, info, uc);
        else old->sa_handler(sig);
    }
    sigaction(sig, &default_action, NULL);
    syscall(SYS_rt_tgsigqueueinfo, pid, tid, sig, info);
}

void duckpanel_uninstall(void) {
    if (fd < 0) return;
    for (unsigned i = 0; i < COUNT; ++i) {
        int sig = signals[i];
        struct sigaction current;
        if (!sigaction(sig, NULL, &current) && current.sa_sigaction == handler)
            sigaction(sig, &previous[sig], NULL);
    }
    stack_t current;
    if (installed_stack && !sigaltstack(NULL, &current) && current.ss_sp == alt &&
        !sigaltstack(&old_stack, NULL)) installed_stack = 0;
    close(channel[0]);
    close(channel[1]);
    struct stat file, entry;
    if (!fstat(fd, &file) && !file.st_size && !lstat(path, &entry) &&
        file.st_dev == entry.st_dev && file.st_ino == entry.st_ino) unlink(path);
    close(fd);
    fd = -1;
}

int duckpanel_install(const char *name) {
    if (fd >= 0 || strlen(name) >= sizeof(path)) return 0;
    if (pipe2(channel, O_NONBLOCK | O_CLOEXEC)) return 0;
    strcpy(path, name);
    fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) {
        close(channel[0]);
        close(channel[1]);
        return 0;
    }
    atomic_store(&sequence, 0);
    atomic_store(&contexts[0].length, 0);
    atomic_store(&owner, 0);
    atomic_store(&finished, 0);
    stack_t stack = {.ss_sp = alt, .ss_size = sizeof(alt)};
    if (!installed_stack && sigaltstack(&stack, &old_stack)) goto fail;
    installed_stack = 1;
    struct sigaction action = {.sa_sigaction = handler, .sa_flags = SA_SIGINFO | SA_ONSTACK};
    for (unsigned i = 0; i < COUNT; ++i) sigaddset(&action.sa_mask, signals[i]);
    for (unsigned i = 0; i < COUNT; ++i) {
        int sig = signals[i];
        if (sigaction(sig, &action, &previous[sig])) goto fail;
    }
    return 1;
fail:
    duckpanel_uninstall();
    return 0;
}

#ifndef DUCKPANEL_TESTING
static jboolean install(JNIEnv *env, jobject self, jstring file) {
    const char *name = (*env)->GetStringUTFChars(env, file, NULL);
    if (!name) return JNI_FALSE;
    int result = duckpanel_install(name);
    (*env)->ReleaseStringUTFChars(env, file, name);
    return result;
}

static void publish(JNIEnv *env, jobject self, jbyteArray bytes) {
    unsigned n = (*env)->GetArrayLength(env, bytes);
    unsigned next = atomic_load(&sequence) + 1;
    struct context *c = &contexts[next & 1];
    if (n > sizeof(c->bytes)) n = 0;
    jbyte data[sizeof(c->bytes)];
    (*env)->GetByteArrayRegion(env, bytes, 0, n, data);
    if ((*env)->ExceptionCheck(env)) return;
    atomic_thread_fence(memory_order_release);
    for (unsigned i = 0; i < n; ++i) atomic_store_explicit(&c->bytes[i], data[i], memory_order_relaxed);
    atomic_store(&c->length, n);
    atomic_store(&sequence, next);
}

static void uninstall(JNIEnv *env, jobject self) {
    duckpanel_uninstall();
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, "io/duckpanel/android/NativeCrashes");
    JNINativeMethod methods[] = {
        {"nativeInstall", "(Ljava/lang/String;)Z", install},
        {"nativeSetContext", "([B)V", publish},
        {"nativeUninstall", "()V", uninstall}
    };
    if (!cls || (*env)->RegisterNatives(env, cls, methods, 3)) return JNI_ERR;
    return JNI_VERSION_1_6;
}
#endif
