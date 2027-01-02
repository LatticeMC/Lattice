#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest/doctest.h>

#include <algorithm>
#include <array>
#include <cstdio>
#include <cstring>
#include <new>
#include <stdexcept>

// Compile the production entry points without duplicating their JNI signatures.
// All service/core definitions below belong only to this executable.
#include "../jni/pathfinder.cpp"

namespace boundary_test {

enum class Operation { none, lifecycle, create, retire, diagnostics, refresh,
                       flat, snapshot, mirror, invalidate, covers };
enum class Fault { none, allocation, overflow, argument, standard, unknown };
enum class Entry { lifecycle, create, retire, diagnostics, flat, snapshot, mirror,
                   invalidate, covers, snapshot_refresh, mirror_refresh };
enum class EventKind { acquire, release, service, check, find, raise, clear, local_ref };

constexpr std::array entries{
    Entry::lifecycle, Entry::create, Entry::retire, Entry::diagnostics,
    Entry::flat, Entry::snapshot, Entry::mirror, Entry::invalidate,
    Entry::covers, Entry::snapshot_refresh, Entry::mirror_refresh
};
constexpr std::array faults{
    Fault::allocation, Fault::overflow, Fault::argument, Fault::standard, Fault::unknown
};
constexpr jlong kHeader = 37;
constexpr const char* kPendingClass = "test/AlreadyPending";
constexpr const char* kPendingMessage = "existing-pending-marker";
constexpr const char* kPinOomMessage = "pin-oom-marker";

struct AllocationFailure : std::bad_alloc {
    const char* what() const noexcept override { return "allocation-marker"; }
};

template <typename JavaArray, typename Element, std::size_t Size>
struct Array : JavaArray {
    std::array<Element, Size> data{};
};

struct Buffer {
    jarray handle;
    void* data;
    jsize size;
    int acquired = 0;
    int released = 0;
    jint mode = -1;
};

struct Event {
    EventKind kind;
    int buffer = -1;
    jint mode = -1;
};

// Fixed storage keeps the fake JNI callbacks allocation-free, including release.
struct FakeJni : JNIEnv_ {
    JNINativeInterface_ table{};
    std::array<Buffer, 11> buffers{};
    std::array<Event, 128> events{};
    std::size_t event_count = 0;
    bool invalid = false;
    bool critical = false;
    bool pending = false;
    bool pending_on_fault = false;
    bool pending_on_get_failure = false;
    const char* exception_class = nullptr;
    std::array<char, 256> message{};
    int throws = 0;
    int checks = 0;
    int finds = 0;
    int clears = 0;
    int get_calls = 0;
    int fail_get = 0;
    int fault_hits = 0;
    Operation fail_operation = Operation::none;
    Fault fault = Fault::none;

    Array<_jbyteArray, jbyte, 1> types;
    Array<_jfloatArray, jfloat, 1> floors;
    Array<_jintArray, jint, 1> tx, ty, tz, cells;
    Array<_jfloatArray, jfloat, 1> malus;
    Array<_jintArray, jint, 6> output;
    Array<_jbyteArray, jbyte, 1> descriptors;
    Array<_jfloatArray, jfloat, 1> heights;
    Array<_jlongArray, jlong, 7> diagnostics;

    FakeJni();
    FakeJni(const FakeJni&) = delete;
    FakeJni& operator=(const FakeJni&) = delete;

    void record(EventKind kind, int buffer = -1, jint mode = -1) noexcept {
        if (event_count == events.size()) { invalid = true; return; }
        events[event_count++] = {kind, buffer, mode};
    }

    int index(jarray handle) noexcept {
        for (std::size_t i = 0; i < buffers.size(); ++i) {
            if (buffers[i].handle == handle) return static_cast<int>(i);
        }
        invalid = true;
        return 0;
    }

    void outside_critical() noexcept {
        if (critical) invalid = true;
    }

    void all_released() noexcept {
        outside_critical();
        for (const auto& buffer : buffers) {
            if (buffer.acquired != buffer.released) invalid = true;
        }
    }

    void set_pending(const char* cls, const char* text) noexcept {
        pending = true;
        exception_class = cls;
        std::snprintf(message.data(), message.size(), "%s", text);
    }

    void* acquire(jarray handle, bool is_critical) noexcept {
        outside_critical();
        if (pending) invalid = true;
        ++get_calls;
        const int i = index(handle);
        if (get_calls == fail_get) {
            if (pending_on_get_failure) set_pending("java/lang/OutOfMemoryError", kPinOomMessage);
            return nullptr;
        }
        ++buffers[i].acquired;
        if (buffers[i].acquired != 1) invalid = true;
        record(EventKind::acquire, i);
        critical = is_critical;
        return buffers[i].data;
    }

    void release(jarray handle, void* data, jint mode, bool is_critical) noexcept {
        if (is_critical) {
            if (!critical) invalid = true;
            critical = false;
        } else {
            outside_critical();
        }
        const int i = index(handle);
        auto& buffer = buffers[i];
        if (data != buffer.data || ++buffer.released != buffer.acquired) invalid = true;
        buffer.mode = mode;
        record(EventKind::release, i, mode);
    }

    static FakeJni& self(JNIEnv* env) noexcept { return *static_cast<FakeJni*>(env); }
    static jsize JNICALL length(JNIEnv* env, jarray array) {
        auto& f = self(env);
        f.outside_critical();
        if (f.pending) f.invalid = true;
        return f.buffers[f.index(array)].size;
    }
    static jbyte* JNICALL get_byte(JNIEnv* env, jbyteArray array, jboolean*) {
        return static_cast<jbyte*>(self(env).acquire(array, false));
    }
    static jint* JNICALL get_int(JNIEnv* env, jintArray array, jboolean*) {
        return static_cast<jint*>(self(env).acquire(array, false));
    }
    static jfloat* JNICALL get_float(JNIEnv* env, jfloatArray array, jboolean*) {
        return static_cast<jfloat*>(self(env).acquire(array, false));
    }
    static void* JNICALL get_critical(JNIEnv* env, jarray array, jboolean*) {
        return self(env).acquire(array, true);
    }
    static void JNICALL release_byte(JNIEnv* env, jbyteArray a, jbyte* p, jint mode) {
        self(env).release(a, p, mode, false);
    }
    static void JNICALL release_int(JNIEnv* env, jintArray a, jint* p, jint mode) {
        self(env).release(a, p, mode, false);
    }
    static void JNICALL release_float(JNIEnv* env, jfloatArray a, jfloat* p, jint mode) {
        self(env).release(a, p, mode, false);
    }
    static void JNICALL release_critical(JNIEnv* env, jarray a, void* p, jint mode) {
        self(env).release(a, p, mode, true);
    }
    static jboolean JNICALL check(JNIEnv* env) {
        auto& f = self(env);
        f.all_released();
        ++f.checks;
        f.record(EventKind::check);
        return f.pending ? JNI_TRUE : JNI_FALSE;
    }
    static jclass JNICALL find(JNIEnv* env, const char* name) {
        auto& f = self(env);
        f.all_released();
        if (f.pending) f.invalid = true;
        ++f.finds;
        f.record(EventKind::find);
        f.exception_class = name;
        return reinterpret_cast<jclass>(&f.table);
    }
    static jint JNICALL raise(JNIEnv* env, jclass, const char* text) {
        auto& f = self(env);
        f.all_released();
        ++f.throws;
        f.record(EventKind::raise);
        f.set_pending(f.exception_class, text);
        return JNI_OK;
    }
    static void JNICALL clear(JNIEnv* env) {
        auto& f = self(env);
        f.all_released();
        ++f.clears;
        f.record(EventKind::clear);
        f.pending = false;
    }
    static void JNICALL delete_local(JNIEnv* env, jobject) {
        auto& f = self(env);
        f.all_released();
        f.record(EventKind::local_ref);
    }
    static jlongArray JNICALL new_longs(JNIEnv* env, jsize size) {
        auto& f = self(env);
        f.outside_critical();
        if (size != 7) f.invalid = true;
        return &f.diagnostics;
    }
    static void JNICALL set_longs(JNIEnv* env, jlongArray a, jsize start,
                                 jsize size, const jlong* data) {
        auto& f = self(env);
        f.outside_critical();
        if (a != &f.diagnostics || start != 0 || size != 7) {
            f.invalid = true;
            return;
        }
        std::copy_n(data, 7, f.diagnostics.data.begin());
    }
};

FakeJni::FakeJni() {
    functions = &table;
    table.GetArrayLength = length;
    table.GetByteArrayElements = get_byte;
    table.GetIntArrayElements = get_int;
    table.GetFloatArrayElements = get_float;
    table.GetPrimitiveArrayCritical = get_critical;
    table.ReleaseByteArrayElements = release_byte;
    table.ReleaseIntArrayElements = release_int;
    table.ReleaseFloatArrayElements = release_float;
    table.ReleasePrimitiveArrayCritical = release_critical;
    table.ExceptionCheck = check;
    table.FindClass = find;
    table.ThrowNew = raise;
    table.ExceptionClear = clear;
    table.DeleteLocalRef = delete_local;
    table.NewLongArray = new_longs;
    table.SetLongArrayRegion = set_longs;
    buffers = {{
        {&types, types.data.data(), 1}, {&floors, floors.data.data(), 1},
        {&tx, tx.data.data(), 1}, {&ty, ty.data.data(), 1}, {&tz, tz.data.data(), 1},
        {&cells, cells.data.data(), 1}, {&malus, malus.data.data(), 1},
        {&output, output.data.data(), 6}, {&descriptors, descriptors.data.data(), 1},
        {&heights, heights.data.data(), 1}, {&diagnostics, diagnostics.data.data(), 7}
    }};
}

thread_local FakeJni* active = nullptr;
struct Active {
    explicit Active(FakeJni& f) { active = &f; }
    ~Active() { active = nullptr; }
};

void service_call(Operation op) {
    auto& f = *active;
    f.record(EventKind::service, static_cast<int>(op));
    if (f.fault == Fault::none || f.fail_operation != op) return;
    ++f.fault_hits;
    if (f.pending_on_fault) f.set_pending(kPendingClass, kPendingMessage);
    switch (f.fault) {
        case Fault::allocation: throw AllocationFailure{};
        case Fault::overflow: throw std::overflow_error("overflow-marker");
        case Fault::argument: throw std::invalid_argument("argument-marker");
        case Fault::standard: throw std::runtime_error("standard-marker");
        case Fault::unknown: throw 42;
        case Fault::none: break;
    }
}

Operation operation(Entry entry) {
    switch (entry) {
        case Entry::lifecycle: return Operation::lifecycle;
        case Entry::create: return Operation::create;
        case Entry::retire: return Operation::retire;
        case Entry::diagnostics: return Operation::diagnostics;
        case Entry::flat: return Operation::flat;
        case Entry::snapshot: return Operation::snapshot;
        case Entry::mirror: return Operation::mirror;
        case Entry::invalidate: return Operation::invalidate;
        case Entry::covers: return Operation::covers;
        case Entry::snapshot_refresh:
        case Entry::mirror_refresh: return Operation::refresh;
    }
    return Operation::none;
}

jlong invoke(Entry entry, FakeJni& f, bool with_floors = true) {
    switch (entry) {
        case Entry::lifecycle:
            Java_com_latticemc_lattice_nativelib_PathfinderOptimizationBenchmark_nativeSelectLifecycle(
                &f, nullptr, JNI_FALSE);
            return 0;
        case Entry::create:
            return Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeCreateMirrorWorld(&f, nullptr);
        case Entry::retire:
            Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeRetireMirrorWorld(&f, nullptr, 1);
            return 0;
        case Entry::diagnostics: {
            auto result = Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeMirrorLifecycleDiagnostics(
                &f, nullptr);
            return result == nullptr ? 0 : result == &f.diagnostics ? 1 : -1;
        }
        case Entry::invalidate:
            Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeInvalidateStateMirror(
                &f, nullptr, 1, 0, 0, 0);
            return 0;
        case Entry::covers:
            return Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeStateMirrorCovers(
                &f, nullptr, 1, 0, 0, 0, 1, 1, 1);
        case Entry::flat:
            return Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeFindPath(
                &f, nullptr, &f.types, with_floors ? &f.floors : nullptr,
                0, 0, 0, 1, 1, 1, 0, 0, 0,
                &f.tx, &f.ty, &f.tz, 1, 16.0F, 1, 0, 1, 1, 1.0F,
                1, &f.malus, 1.0F, 1.0F, JNI_FALSE, JNI_FALSE, JNI_FALSE, JNI_FALSE,
                -64, &f.output);
        case Entry::snapshot:
        case Entry::snapshot_refresh:
            return Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeFindPathFromStateSnapshot(
                &f, nullptr, &f.cells, &f.descriptors, &f.heights, 1,
                0, 0, 0, 1, 1, 1, 0, 0, 0, 1, 1, 1, 0, 0, 0,
                &f.tx, &f.ty, &f.tz, 1, 16.0F, 1, 0, 1, 1, 1.0F,
                1, &f.malus, 1.0F, 1.0F, JNI_FALSE, JNI_FALSE, 0, 0, 0,
                JNI_FALSE, JNI_FALSE, JNI_FALSE, JNI_FALSE, -64, 1, JNI_FALSE, &f.output);
        case Entry::mirror:
        case Entry::mirror_refresh:
            return Java_com_latticemc_lattice_nativelib_NativePathfinder_nativeFindPathFromStateMirror(
                &f, nullptr, 1, 0, 0, 0, 1, 1, 1, 0, 0, 0,
                &f.tx, &f.ty, &f.tz, 1, 16.0F, 1, 0, 1, 1, 1.0F,
                1, &f.malus, 1.0F, 1.0F, JNI_FALSE, JNI_FALSE, 0, 0, 0,
                JNI_FALSE, JNI_FALSE, JNI_FALSE, JNI_FALSE, -64, &f.output);
    }
    return -1;
}

void check_releases(const FakeJni& f, jint output_mode, int expected_acquisitions) {
    CHECK_FALSE(f.invalid);
    CHECK_FALSE(f.critical);
    std::array<int, 11> acquired{};
    int count = 0;
    int released = 0;
    for (std::size_t i = 0; i < f.event_count; ++i) {
        const auto& event = f.events[i];
        if (event.kind == EventKind::acquire) {
            REQUIRE(count < static_cast<int>(acquired.size()));
            acquired[count++] = event.buffer;
        }
        if (event.kind == EventKind::release) {
            REQUIRE(released < count);
            CHECK(event.buffer == acquired[count - 1 - released]);
            ++released;
        }
    }
    CHECK(count == expected_acquisitions);
    CHECK(released == count);
    for (std::size_t i = 0; i < f.buffers.size(); ++i) {
        const auto& buffer = f.buffers[i];
        CHECK(buffer.acquired == buffer.released);
        CHECK(buffer.acquired <= 1);
        if (buffer.acquired) CHECK(buffer.mode == (i == 7 ? output_mode : JNI_ABORT));
    }
}

int acquisitions(Entry entry) {
    if (entry == Entry::flat) return 7;
    if (entry == Entry::snapshot) return 8;
    if (entry == Entry::mirror) return 5;
    return 0;
}

const char* expected_class(Fault fault) {
    if (fault == Fault::allocation) return "java/lang/OutOfMemoryError";
    if (fault == Fault::overflow || fault == Fault::argument) return "java/lang/IllegalArgumentException";
    return "java/lang/IllegalStateException";
}
const char* expected_message(Fault fault) {
    switch (fault) {
        case Fault::allocation: return "allocation-marker";
        case Fault::overflow: return "overflow-marker";
        case Fault::argument: return "argument-marker";
        case Fault::standard: return "standard-marker";
        case Fault::unknown: return "lattice pathfinder: unknown native exception";
        case Fault::none: return "";
    }
    return "";
}

TEST_CASE("pathfinder JNI maps every service boundary and preserves pending exceptions") {
    for (auto entry : entries) {
        for (auto fault : faults) {
            for (bool pending : {false, true}) {
                CAPTURE(static_cast<int>(entry));
                CAPTURE(static_cast<int>(fault));
                CAPTURE(pending);
                FakeJni f;
                Active scope(f);
                f.fail_operation = operation(entry);
                f.fault = fault;
                f.pending_on_fault = pending;
                CHECK(invoke(entry, f) == 0);
                CHECK(f.fault_hits == 1);
                CHECK(f.checks == 1);
                CHECK(f.pending);
                CHECK(f.throws == (pending ? 0 : 1));
                CHECK(f.finds == (pending ? 0 : 1));
                CHECK(f.clears == 0);
                REQUIRE(f.exception_class != nullptr);
                CHECK(std::strcmp(f.exception_class, pending ? kPendingClass : expected_class(fault)) == 0);
                CHECK(std::strcmp(f.message.data(), pending ? kPendingMessage : expected_message(fault)) == 0);
                check_releases(f, JNI_ABORT, acquisitions(entry));
            }
        }
    }
}

TEST_CASE("pathfinder JNI normal completion commits only output and preserves results") {
    for (auto entry : entries) {
        CAPTURE(static_cast<int>(entry));
        FakeJni f;
        Active scope(f);
        const auto result = invoke(entry, f);
        const bool search = entry == Entry::flat || entry == Entry::snapshot || entry == Entry::mirror
            || entry == Entry::snapshot_refresh || entry == Entry::mirror_refresh;
        CHECK(result == (search || entry == Entry::create ? kHeader :
            entry == Entry::covers || entry == Entry::diagnostics ? 1 : 0));
        CHECK_FALSE(f.pending);
        CHECK(f.throws == 0);
        CHECK(f.fault_hits == 0);
        const auto actual = entry == Entry::snapshot_refresh ? Entry::snapshot
            : entry == Entry::mirror_refresh ? Entry::mirror : entry;
        check_releases(f, 0, acquisitions(actual));
        if (search) CHECK(f.output.data[0] == 1234);
        if (entry == Entry::diagnostics) {
            CHECK(f.diagnostics.data == (std::array<jlong, 7>{1, 2, 3, 4, 5, 6, 7}));
        }
    }
}

TEST_CASE("pathfinder JNI optional floors have no acquire or release") {
    for (auto fault : {Fault::none, Fault::allocation}) {
        FakeJni f;
        Active scope(f);
        f.fault = fault;
        f.fail_operation = Operation::flat;
        CHECK(invoke(Entry::flat, f, false) == (fault == Fault::none ? kHeader : 0));
        CHECK(f.buffers[1].acquired == 0);
        check_releases(f, fault == Fault::none ? 0 : JNI_ABORT, 6);
    }
}

TEST_CASE("pathfinder JNI pin failures stop immediately and preserve pending OOM") {
    constexpr std::array flat_messages{
        "lattice pathfinder: pin path types", "lattice pathfinder: pin target x",
        "lattice pathfinder: pin target y", "lattice pathfinder: pin target z",
        "lattice pathfinder: pin malus", "lattice pathfinder: pin floor levels",
        "lattice pathfinder: pin output"
    };
    for (auto entry : {Entry::flat, Entry::snapshot, Entry::mirror}) {
        for (int fail = 1; fail <= acquisitions(entry); ++fail) {
            for (bool pending : {false, true}) {
                CAPTURE(static_cast<int>(entry));
                CAPTURE(fail);
                CAPTURE(pending);
                FakeJni f;
                Active scope(f);
                f.fail_get = fail;
                f.pending_on_get_failure = pending;
                CHECK(invoke(entry, f) == 0);
                CHECK(f.get_calls == fail);
                CHECK(f.checks == 1);
                CHECK(f.pending);
                CHECK(f.throws == (pending ? 0 : 1));
                CHECK(f.finds == (pending ? 0 : 1));
                CHECK(f.clears == 0);
                REQUIRE(f.exception_class != nullptr);
                CHECK(std::strcmp(f.exception_class, "java/lang/OutOfMemoryError") == 0);
                const char* message = pending ? kPinOomMessage
                    : entry == Entry::flat ? flat_messages[fail - 1]
                    : entry == Entry::snapshot ? "lattice pathfinder: pin state snapshot"
                    : "lattice pathfinder: pin state mirror";
                CHECK(std::strcmp(f.message.data(), message) == 0);
                check_releases(f, JNI_ABORT, fail - 1);
                CHECK(f.buffers[7].acquired == 0);
                int services = 0;
                for (std::size_t i = 0; i < f.event_count; ++i) {
                    if (f.events[i].kind == EventKind::service) {
                        ++services;
                        CHECK(f.events[i].buffer == static_cast<int>(Operation::refresh));
                    }
                }
                CHECK(services == (entry == Entry::flat ? 0 : 1));
            }
        }
    }
}

} // namespace boundary_test

namespace lattice::pathfinder_service {

std::int64_t create_world() {
    boundary_test::service_call(boundary_test::Operation::create);
    return boundary_test::kHeader;
}
void retire_world(std::int64_t) { boundary_test::service_call(boundary_test::Operation::retire); }
void invalidate(std::int64_t, int, int, int) {
    boundary_test::service_call(boundary_test::Operation::invalidate);
}
bool refresh(std::int64_t) {
    boundary_test::service_call(boundary_test::Operation::refresh);
    return true;
}
bool covers(std::int64_t, int, int, int, int, int, int) {
    boundary_test::service_call(boundary_test::Operation::covers);
    return true;
}
std::array<std::int64_t, 7> diagnostics() {
    boundary_test::service_call(boundary_test::Operation::diagnostics);
    return {1, 2, 3, 4, 5, 6, 7};
}
void legacy_refresh_for_benchmark(bool) {
    boundary_test::service_call(boundary_test::Operation::lifecycle);
}
std::int64_t search_flat(const world::entity::PathfinderInputs&, int* output) {
    output[0] = 1234;
    boundary_test::service_call(boundary_test::Operation::flat);
    return boundary_test::kHeader;
}
std::int64_t search_snapshot(std::int64_t, const world::entity::PathfinderInputs&,
        const world::entity::PathfinderStateSnapshot&, bool, int* output) {
    output[0] = 1234;
    boundary_test::service_call(boundary_test::Operation::snapshot);
    return boundary_test::kHeader;
}
std::int64_t search_mirror(std::int64_t, const world::entity::PathfinderInputs&, int* output) {
    output[0] = 1234;
    boundary_test::service_call(boundary_test::Operation::mirror);
    return boundary_test::kHeader;
}

} // namespace lattice::pathfinder_service

// The JNI TU also exports benchmark/statistics entry points. They are not
// service exception boundaries, but must resolve without linking the core.
namespace lattice::world::entity {
void set_pathfinder_fused_masks_for_benchmark(bool) noexcept {}
void set_pathfinder_search_arithmetic_for_benchmark(bool) noexcept {}
void set_pathfinder_cardinal_fastpath_enabled(bool) noexcept {}
void set_pathfinder_cardinal_fastpath_stats_enabled(bool) noexcept {}
void reset_pathfinder_cardinal_fastpath_stats() noexcept {}
PathfinderCardinalFastPathStats pathfinder_cardinal_fastpath_stats() noexcept { return {}; }
void copy_pathfinder_cardinal_fastpath_buckets(std::uint64_t*, std::uint64_t*, std::size_t) noexcept {}
} // namespace lattice::world::entity
