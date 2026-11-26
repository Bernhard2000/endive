package run.endive.compiler.internal;

import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runtime registry bridging generated machine classes' static {@code PROFILE_COUNTERS} arrays to
 * their {@code ProfileCollector}. Uses weak references so dead collectors release their arrays.
 */
public final class ProfileRegistry {

    private static final AtomicInteger NEXT_ID = new AtomicInteger(1);
    private static final ConcurrentHashMap<Integer, WeakReference<long[]>> COUNTERS =
            new ConcurrentHashMap<>();

    private ProfileRegistry() {}

    public static int allocateId() {
        return NEXT_ID.getAndIncrement();
    }

    public static void register(int id, long[] counters) {
        COUNTERS.put(id, new WeakReference<>(counters));
    }

    public static long[] getCounters(int id) {
        var ref = COUNTERS.get(id);
        long[] arr = ref != null ? ref.get() : null;
        return arr != null ? arr : new long[0];
    }
}
