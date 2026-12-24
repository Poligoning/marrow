/* Minimal cross-platform C11 handle table, mutex, scratch buffer, 256-slot
 * and bmod service vtable/trampoline backing for
 * marrow/runtime. Statically initialized so no DllMain teardown runs on exit. */

#if defined(__APPLE__) && !defined(_DARWIN_C_SOURCE)
#define _DARWIN_C_SOURCE
#endif
#if defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE
#endif

#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#if !defined(__STDC_NO_ATOMICS__)
#include <stdatomic.h>
#endif

#ifdef _WIN32
#include <windows.h>
static SRWLOCK g_mrt_lock = SRWLOCK_INIT;
#else
#include <dlfcn.h>
#include <pthread.h>
static pthread_mutex_t g_mrt_lock = PTHREAD_MUTEX_INITIALIZER;
#endif

#define MRT_SLOT_COUNT 13u
#define MRT_SCRATCH_CAP 65536u
#define MRT_MOD_SLOTS 256u
#define MRT_VTABLE_WORDS 24u // 24 * 8 = 192 bytes
#define MRT_SVC_COUNT 16u
#define MRT_SVC_ERR_DENIED (-1)
#define MRT_SLOT_FLAG_ACTIVE 1u
#define MRT_SLOT_FLAG_QUARANTINED 2u
#define MRT_SLOT_FLAG_HAS_JOBS 4u
#define MRT_SLOT_IDX_JOB_POOL 2u

#if defined(_MSC_VER) && !defined(__clang__)
#define MRT_THREAD_LOCAL __declspec(thread)
#else
#define MRT_THREAD_LOCAL _Thread_local
#endif

#if !defined(__STDC_NO_ATOMICS__)
typedef _Atomic uint64_t mrt_atomic_u64;
typedef _Atomic uint32_t mrt_atomic_u32;

static uint64_t mrt_load_u64_acq(mrt_atomic_u64 *p) {
    return atomic_load_explicit(p, memory_order_acquire);
}

static void mrt_store_u64_rel(mrt_atomic_u64 *p, uint64_t v) {
    atomic_store_explicit(p, v, memory_order_release);
}

static uint32_t mrt_load_u32_acq(mrt_atomic_u32 *p) {
    return atomic_load_explicit(p, memory_order_acquire);
}

static void mrt_store_u32_rel(mrt_atomic_u32 *p, uint32_t v) {
    atomic_store_explicit(p, v, memory_order_release);
}
#elif defined(__GNUC__) || defined(__clang__)
typedef uint64_t mrt_atomic_u64;
typedef uint32_t mrt_atomic_u32;

static uint64_t mrt_load_u64_acq(const mrt_atomic_u64 *p) {
    return __atomic_load_n(p, __ATOMIC_ACQUIRE);
}

static void mrt_store_u64_rel(mrt_atomic_u64 *p, uint64_t v) {
    __atomic_store_n(p, v, __ATOMIC_RELEASE);
}

static uint32_t mrt_load_u32_acq(const mrt_atomic_u32 *p) {
    return __atomic_load_n(p, __ATOMIC_ACQUIRE);
}

static void mrt_store_u32_rel(mrt_atomic_u32 *p, uint32_t v) {
    __atomic_store_n(p, v, __ATOMIC_RELEASE);
}
#elif defined(_WIN64)
typedef volatile LONG64 mrt_atomic_u64;
typedef volatile LONG mrt_atomic_u32;

static uint64_t mrt_load_u64_acq(const mrt_atomic_u64 *p) {
    return (uint64_t)ReadAcquire64((LONG64 const volatile *)p);
}

static void mrt_store_u64_rel(mrt_atomic_u64 *p, uint64_t v) {
    WriteRelease64((LONG64 volatile *)p, (LONG64)v);
}

static uint32_t mrt_load_u32_acq(const mrt_atomic_u32 *p) {
    return (uint32_t)ReadAcquire((LONG const volatile *)p);
}

static void mrt_store_u32_rel(mrt_atomic_u32 *p, uint32_t v) {
    WriteRelease((LONG volatile *)p, (LONG)v);
}
#else
#error "C11 atomics or platform acquire/release intrinsics required"
#endif

static mrt_atomic_u64 g_mrt_slots[MRT_SLOT_COUNT];
static _Thread_local uint64_t g_mrt_scratch[MRT_SCRATCH_CAP / 8u];
static uint64_t g_mrt_vtables[MRT_MOD_SLOTS][MRT_VTABLE_WORDS];
static mrt_atomic_u64 g_mrt_slot_caps[MRT_MOD_SLOTS];
static mrt_atomic_u32 g_mrt_slot_flags[MRT_MOD_SLOTS];
static _Thread_local int32_t g_mrt_entered = 0;
static MRT_THREAD_LOCAL int32_t g_mrt_in_job_worker = 0;
static mrt_atomic_u64 g_mrt_job_purge_fn;

void mrt_set_in_job_worker(int32_t active) {
    g_mrt_in_job_worker = (active != 0) ? 1 : 0;
}

int32_t mrt_is_in_job_worker(void) {
    return g_mrt_in_job_worker;
}

uint64_t mrt_in_job_worker_setter_addr(void) {
    void (*fn)(int32_t) = &mrt_set_in_job_worker;
    uintptr_t addr = 0u;
    memcpy(&addr, &fn, sizeof(addr));
    return (uint64_t)addr;
}

void mrt_set_job_purge_fn(uint64_t fn_addr) {
    mrt_store_u64_rel(&g_mrt_job_purge_fn, fn_addr);
}

void mrt_job_purge_slot(uint32_t slot) {
    if (slot >= MRT_MOD_SLOTS) return;
    uint64_t h = mrt_load_u64_acq(&g_mrt_slots[MRT_SLOT_IDX_JOB_POOL]);
    uint64_t fn_raw = mrt_load_u64_acq(&g_mrt_job_purge_fn);
    if (h == 0u || fn_raw == 0u) return;
    void (*fn)(uint64_t, uint32_t) = NULL;
    uintptr_t addr = (uintptr_t)fn_raw;
    memcpy(&fn, &addr, sizeof(fn));
    if (fn != NULL) fn(h, slot);
}

void mrt_lock(void) {
#ifdef _WIN32
    AcquireSRWLockExclusive(&g_mrt_lock);
#else
    pthread_mutex_lock(&g_mrt_lock);
#endif
    g_mrt_entered = 1;
}

void mrt_unlock(void) {
    g_mrt_entered = 0;
#ifdef _WIN32
    ReleaseSRWLockExclusive(&g_mrt_lock);
#else
    pthread_mutex_unlock(&g_mrt_lock);
#endif
}

/* Fails fast with 0 on same-thread re-entry without deadlocking on g_mrt_lock.
 * Returns 1 after acquiring g_mrt_lock and marking this thread entered. */
int32_t mrt_try_enter(void) {
    if (g_mrt_entered != 0) {
        return 0;
    }
    mrt_lock();
    return 1;
}

/* Releases g_mrt_lock and clears the per-thread entry guard when entered. */
void mrt_leave(void) {
    if (g_mrt_entered == 0) {
        return;
    }
    mrt_unlock();
}

/* Returns 1 when the current thread currently holds the runtime entry guard. */
int32_t mrt_is_entered(void) {
    return g_mrt_entered;
}

/* Independent per-side runtime domain locks (0 = client, 1 = server) so client
 * rendering and integrated-server ticks can execute without sharing g_mrt_lock. */
#define MRT_DOMAIN_COUNT 2u
#ifdef _WIN32
static SRWLOCK g_mrt_domain_locks[MRT_DOMAIN_COUNT] = { SRWLOCK_INIT, SRWLOCK_INIT };
#else
static pthread_mutex_t g_mrt_domain_locks[MRT_DOMAIN_COUNT] = {
    PTHREAD_MUTEX_INITIALIZER,
    PTHREAD_MUTEX_INITIALIZER
};
#endif
static _Thread_local int32_t g_mrt_domain_entered[MRT_DOMAIN_COUNT] = { 0, 0 };

int32_t mrt_domain_try_enter(uint32_t domain) {
    if (domain >= MRT_DOMAIN_COUNT || g_mrt_domain_entered[domain] != 0) {
        return 0;
    }
#ifdef _WIN32
    AcquireSRWLockExclusive(&g_mrt_domain_locks[domain]);
#else
    pthread_mutex_lock(&g_mrt_domain_locks[domain]);
#endif
    g_mrt_domain_entered[domain] = 1;
    return 1;
}

void mrt_domain_leave(uint32_t domain) {
    if (domain >= MRT_DOMAIN_COUNT || g_mrt_domain_entered[domain] == 0) {
        return;
    }
    g_mrt_domain_entered[domain] = 0;
#ifdef _WIN32
    ReleaseSRWLockExclusive(&g_mrt_domain_locks[domain]);
#else
    pthread_mutex_unlock(&g_mrt_domain_locks[domain]);
#endif
}

int32_t mrt_domain_is_entered(uint32_t domain) {
    if (domain >= MRT_DOMAIN_COUNT) {
        return 0;
    }
    return g_mrt_domain_entered[domain];
}

uint64_t mrt_slot_get(uint32_t idx) {
    if (idx >= MRT_SLOT_COUNT) return 0u;
    return mrt_load_u64_acq(&g_mrt_slots[idx]);
}

void mrt_slot_set(uint32_t idx, uint64_t val) {
    if (idx >= MRT_SLOT_COUNT) return;
    mrt_store_u64_rel(&g_mrt_slots[idx], val);
}

uint64_t mrt_scratch_addr(void) {
    return (uint64_t)(uintptr_t)g_mrt_scratch;
}

uint64_t mrt_scratch_cap(void) {
    return (uint64_t)MRT_SCRATCH_CAP;
}

uint64_t mrt_alloc_zero(uint64_t bytes) {
    if (bytes == 0u) return 0u;
#if UINT64_MAX > SIZE_MAX
    if (bytes > (uint64_t)SIZE_MAX) return 0u;
#endif
    void *p = calloc(1u, (size_t)bytes);
    return (uint64_t)(uintptr_t)p;
}

void mrt_free(uint64_t addr) {
    if (addr != 0u) free((void *)(uintptr_t)addr);
}

void mrt_mem_copy_raw(uint64_t dst_addr, uint64_t src_addr, uint64_t len) {
    if (dst_addr == 0u || src_addr == 0u || len == 0u || dst_addr == src_addr) return;
#if UINT64_MAX > SIZE_MAX
    if (len > (uint64_t)SIZE_MAX) return;
#endif
    memmove((void *)(uintptr_t)dst_addr, (const void *)(uintptr_t)src_addr, (size_t)len);
}

/* -------------------------------------------------------------------------
 * 256-slot vtable backing & lock-free capability double-check state
 * ------------------------------------------------------------------------- */

uint64_t mrt_vtable_addr(uint32_t slot) {
    if (slot >= MRT_MOD_SLOTS) return 0u;
    return (uint64_t)(uintptr_t)&g_mrt_vtables[slot][0];
}

void mrt_slot_caps_set(uint32_t slot, uint64_t caps, uint32_t flags) {
    if (slot >= MRT_MOD_SLOTS) return;
    /* Publish caps before flags when activating so readers acquiring flags and
     * seeing ACTIVE observe the matching capability mask. Reverse the order on
     * deactivation or quarantine so readers fail closed immediately. */
    if ((flags & MRT_SLOT_FLAG_ACTIVE) != 0u && (flags & MRT_SLOT_FLAG_QUARANTINED) == 0u) {
        mrt_store_u64_rel(&g_mrt_slot_caps[slot], caps);
        mrt_store_u32_rel(&g_mrt_slot_flags[slot], flags);
    } else {
        mrt_store_u32_rel(&g_mrt_slot_flags[slot], flags);
        mrt_store_u64_rel(&g_mrt_slot_caps[slot], caps);
    }
}

uint64_t mrt_slot_caps_get(uint32_t slot) {
    if (slot >= MRT_MOD_SLOTS) return 0u;
    return mrt_load_u64_acq(&g_mrt_slot_caps[slot]);
}

uint32_t mrt_slot_flags_get(uint32_t slot) {
    if (slot >= MRT_MOD_SLOTS) return 0u;
    return mrt_load_u32_acq(&g_mrt_slot_flags[slot]);
}

void mrt_slot_caps_reset_all(void) {
    for (uint32_t i = 0u; i < MRT_MOD_SLOTS; i++) {
        mrt_store_u32_rel(&g_mrt_slot_flags[i], 0u);
        mrt_store_u64_rel(&g_mrt_slot_caps[i], 0u);
    }
    memset(g_mrt_vtables, 0, sizeof(g_mrt_vtables));
}

typedef int32_t (*mrt_svc_dispatch_fn)(
    uint32_t svc_id,
    uint64_t host_ctx,
    uint32_t mod_slot,
    uint32_t op,
    uint64_t in_ptr,
    uint32_t in_len,
    uint64_t out_ptr,
    uint32_t out_cap
);

static mrt_atomic_u64 g_mrt_svc_dispatch;

static mrt_svc_dispatch_fn mrt_resolve_svc_dispatch(void) {
    uint64_t cached = mrt_load_u64_acq(&g_mrt_svc_dispatch);
    if (cached != 0u) {
        uintptr_t addr = (uintptr_t)cached;
        mrt_svc_dispatch_fn fn = NULL;
        memcpy(&fn, &addr, sizeof(fn));
        return fn;
    }
    mrt_svc_dispatch_fn resolved = NULL;
#ifdef _WIN32
    HMODULE hm = NULL;
    if (GetModuleHandleExA(
        GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
        (LPCSTR)(uintptr_t)&mrt_resolve_svc_dispatch,
        &hm
    ) && hm != NULL) {
        FARPROC fp = GetProcAddress(hm, "mrt_svc_dispatch");
        if (fp != NULL) {
            memcpy(&resolved, &fp, sizeof(resolved));
        }
    }
#else
    void *sym = NULL;
    Dl_info info;
    if (dladdr((const void *)(uintptr_t)&mrt_resolve_svc_dispatch, &info) != 0 && info.dli_fname != NULL) {
        void *self = dlopen(info.dli_fname, RTLD_LAZY | RTLD_NOLOAD);
        if (self != NULL) {
            sym = dlsym(self, "mrt_svc_dispatch");
            (void)dlclose(self);
        }
    }
    if (sym == NULL) {
        sym = dlsym(RTLD_DEFAULT, "mrt_svc_dispatch");
    }
    if (sym != NULL) {
        memcpy(&resolved, &sym, sizeof(resolved));
    }
#endif
    if (resolved != NULL) {
        uintptr_t addr = 0u;
        memcpy(&addr, &resolved, sizeof(addr));
        mrt_store_u64_rel(&g_mrt_svc_dispatch, (uint64_t)addr);
    }
    return resolved;
}

static int32_t mrt_svc_forward(
    uint32_t svc_id,
    uint64_t host_ctx,
    uint32_t mod_slot,
    uint32_t op,
    uint64_t in_ptr,
    uint32_t in_len,
    uint64_t out_ptr,
    uint32_t out_cap
) {
    if (g_mrt_in_job_worker != 0) return MRT_SVC_ERR_DENIED;
    mrt_svc_dispatch_fn fn = mrt_resolve_svc_dispatch();
    if (fn == NULL) return MRT_SVC_ERR_DENIED;
    return fn(svc_id, host_ctx, mod_slot, op, in_ptr, in_len, out_ptr, out_cap);
}

#define MRT_DEFINE_SVC_TRAMP(ID)                                                      \
    static int32_t mrt_svc_tramp_##ID(                                                \
        uint64_t host_ctx, uint32_t mod_slot, uint32_t op,                            \
        uint64_t in_ptr, uint32_t in_len, uint64_t out_ptr, uint32_t out_cap          \
    ) {                                                                               \
        return mrt_svc_forward(ID##u, host_ctx, mod_slot, op, in_ptr, in_len, out_ptr, out_cap); \
    }

MRT_DEFINE_SVC_TRAMP(0)
MRT_DEFINE_SVC_TRAMP(1)
MRT_DEFINE_SVC_TRAMP(2)
MRT_DEFINE_SVC_TRAMP(3)
MRT_DEFINE_SVC_TRAMP(4)
MRT_DEFINE_SVC_TRAMP(5)
MRT_DEFINE_SVC_TRAMP(6)
MRT_DEFINE_SVC_TRAMP(7)
MRT_DEFINE_SVC_TRAMP(8)
MRT_DEFINE_SVC_TRAMP(9)
MRT_DEFINE_SVC_TRAMP(10)
MRT_DEFINE_SVC_TRAMP(11)
MRT_DEFINE_SVC_TRAMP(12)
MRT_DEFINE_SVC_TRAMP(13)
MRT_DEFINE_SVC_TRAMP(14)
MRT_DEFINE_SVC_TRAMP(15)
#undef MRT_DEFINE_SVC_TRAMP

typedef int32_t (*mrt_svc_call_fn)(
    uint64_t, uint32_t, uint32_t, uint64_t, uint32_t, uint64_t, uint32_t
);

static const mrt_svc_call_fn g_mrt_svc_tramps[MRT_SVC_COUNT] = {
    mrt_svc_tramp_0,
    mrt_svc_tramp_1,
    mrt_svc_tramp_2,
    mrt_svc_tramp_3,
    mrt_svc_tramp_4,
    mrt_svc_tramp_5,
    mrt_svc_tramp_6,
    mrt_svc_tramp_7,
    mrt_svc_tramp_8,
    mrt_svc_tramp_9,
    mrt_svc_tramp_10,
    mrt_svc_tramp_11,
    mrt_svc_tramp_12,
    mrt_svc_tramp_13,
    mrt_svc_tramp_14,
    mrt_svc_tramp_15,
};

uint64_t mrt_svc_trampoline_addr(uint32_t svc_id) {
    if (svc_id >= MRT_SVC_COUNT) return 0u;
    uintptr_t addr = 0u;
    mrt_svc_call_fn fn = g_mrt_svc_tramps[svc_id];
    memcpy(&addr, &fn, sizeof(addr));
    return (uint64_t)addr;
}

