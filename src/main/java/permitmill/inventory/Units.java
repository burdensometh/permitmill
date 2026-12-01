package permitmill.inventory;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Sparse, canonical vector of nonnegative integer quantities. */
public record Units(Map<String, Long> amounts) {
    public static final int MAX_DIMENSIONS = 32;
    public static final long MAX_QUANTITY = 1_000_000_000L;
    public static final Units EMPTY = new Units(Map.of());
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,31}");

    public Units {
        Objects.requireNonNull(amounts, "amounts");
        if (amounts.size() > MAX_DIMENSIONS) {
            throw new IllegalArgumentException("too many resources");
        }
        var sorted = new TreeMap<String, Long>();
        for (var entry : amounts.entrySet()) {
            String name = entry.getKey();
            checkName(name);
            long quantity = Objects.requireNonNull(entry.getValue());
            if (quantity < 1 || quantity > MAX_QUANTITY) {
                throw new IllegalArgumentException("quantity out of range for " + name);
            }
            sorted.put(name, quantity);
        }
        amounts = Collections.unmodifiableMap(sorted);
    }

    public static void checkName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("invalid resource name");
        }
    }

    public Set<String> names() {
        return amounts.keySet();
    }

    public long get(String name) {
        return amounts.getOrDefault(name, 0L);
    }

    public boolean isEmpty() {
        return amounts.isEmpty();
    }

    public boolean fits(Units available) {
        for (var entry : amounts.entrySet()) {
            if (entry.getValue() > available.get(entry.getKey())) {
                return false;
            }
        }
        return true;
    }

    /** True when this vector contains at least every unit recorded in the base vector. */
    public boolean covers(Units base) {
        for (var entry : base.amounts.entrySet()) {
            if (entry.getValue() > get(entry.getKey())) {
                return false;
            }
        }
        return true;
    }

    /** Sum of two vectors; every component stays within the canonical quantity bound. */
    public Units plus(Units other) {
        var sum = new TreeMap<String, Long>(amounts);
        other.amounts.forEach((name, quantity) -> sum.merge(name, quantity, Math::addExact));
        return new Units(sum);
    }

    public static Units parse(String text) {
        if (text.isEmpty()) {
            return EMPTY;
        }
        var result = new TreeMap<String, Long>();
        for (String term : text.split(",", -1)) {
            String[] pair = term.split("=", -1);
            if (pair.length != 2 || !pair[1].matches("[1-9][0-9]{0,9}")) {
                throw new IllegalArgumentException("use resource=quantity pairs");
            }
            if (result.putIfAbsent(pair[0], Long.parseLong(pair[1])) != null) {
                throw new IllegalArgumentException("resource is repeated: " + pair[0]);
            }
        }
        return new Units(result);
    }

    @Override
    public String toString() {
        var result = new java.util.StringJoiner(",");
        amounts.forEach((name, units) -> result.add(name + "=" + units));
        return result.toString();
    }
}
