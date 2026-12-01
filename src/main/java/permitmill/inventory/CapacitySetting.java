package permitmill.inventory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;

/** One absolute capacity value carried by a shrink plan. Zero is permitted. */
public record CapacitySetting(String resource, long quantity) {
    private static final java.util.regex.Pattern QUANTITY = java.util.regex.Pattern.compile("0|[1-9][0-9]{0,9}");

    public CapacitySetting {
        Units.checkName(resource);
        Objects.requireNonNull(resource);
        if (quantity < 0 || quantity > Units.MAX_QUANTITY) {
            throw new IllegalArgumentException("capacity out of range");
        }
    }

    /**
     * Parse a canonical, comma separated {@code resource=quantity} vector in which
     * zero is a legal value. The result is sorted by resource name.
     */
    public static List<CapacitySetting> parse(String text) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("capacity vector is required");
        }
        var values = new TreeMap<String, Long>();
        for (String term : text.split(",", -1)) {
            String[] pair = term.split("=", -1);
            if (pair.length != 2 || !QUANTITY.matcher(pair[1]).matches()) {
                throw new IllegalArgumentException("use resource=quantity capacity pairs");
            }
            long quantity = Long.parseLong(pair[1]);
            if (quantity > Units.MAX_QUANTITY) {
                throw new IllegalArgumentException("capacity out of range");
            }
            if (values.putIfAbsent(pair[0], quantity) != null) {
                throw new IllegalArgumentException("resource is repeated: " + pair[0]);
            }
        }
        var settings = new ArrayList<CapacitySetting>(values.size());
        values.forEach((resource, quantity) -> settings.add(new CapacitySetting(resource, quantity)));
        return List.copyOf(settings);
    }
}
