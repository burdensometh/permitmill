package permitmill.grant;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Durable shrink plans, retrievable by their request key. */
final class ShrinkBook {
    private final Map<String, ShrinkPlan> byKey;

    ShrinkBook() {
        byKey = new LinkedHashMap<>();
    }

    private ShrinkBook(ShrinkBook original) {
        byKey = new LinkedHashMap<>(original.byKey);
    }

    ShrinkBook copy() {
        return new ShrinkBook(this);
    }

    ShrinkPlan get(String key) {
        return byKey.get(key);
    }

    void record(ShrinkPlan plan) {
        if (byKey.putIfAbsent(plan.key(), plan) != null) {
            throw new IllegalStateException("duplicate shrink plan key");
        }
    }

    int size() {
        return byKey.size();
    }

    List<ShrinkPlan> all() {
        return List.copyOf(byKey.values());
    }
}
