package permitmill.journal;

import permitmill.inventory.Units;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Integer-ratio renaming and rescaling of legacy resource names to standard units.
 *
 * <p>Every legacy quantity is multiplied by a fixed positive integer multiplier. The mapping is
 * injective: two legacy names cannot fold into the same standard name, so reservations and
 * capacity stay independently accountable.
 */
public record Mapping(List<Entry> entries) {
    public record Entry(String legacy, String standard, long multiplier) {
        public Entry {
            Units.checkName(legacy);
            Units.checkName(standard);
            if (multiplier < 1 || multiplier > Units.MAX_QUANTITY) {
                throw new IllegalArgumentException("multiplier out of range for " + legacy);
            }
        }
    }

    public Mapping {
        entries = List.copyOf(entries);
        var legacy = new TreeMap<String, Entry>();
        var standard = new TreeMap<String, Entry>();
        for (Entry entry : entries) {
            if (legacy.putIfAbsent(entry.legacy(), entry) != null) {
                throw new IllegalArgumentException("legacy resource is mapped twice: " + entry.legacy());
            }
            if (standard.putIfAbsent(entry.standard(), entry) != null) {
                throw new IllegalArgumentException("standard resource is the target of two mappings: "
                    + entry.standard());
            }
        }
    }

    private Map<String, Entry> byLegacy() {
        var map = new LinkedHashMap<String, Entry>();
        for (Entry entry : entries) {
            map.put(entry.legacy(), entry);
        }
        return map;
    }

    /** Load whitespace-separated {@code legacy standard multiplier} lines; blank lines and # comments are ignored. */
    public static Mapping load(Path file) throws IOException {
        var entries = new ArrayList<Entry>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            int lineNumber = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                String[] parts = trimmed.split("\\s+");
                if (parts.length != 3) {
                    throw new IOException("mapping file line " + lineNumber
                        + " must contain: legacy standard multiplier");
                }
                final long multiplier;
                try {
                    multiplier = Long.parseLong(parts[2]);
                } catch (NumberFormatException invalid) {
                    throw new IOException("mapping file line " + lineNumber + " has an invalid multiplier");
                }
                try {
                    entries.add(new Entry(parts[0], parts[1], multiplier));
                } catch (IllegalArgumentException invalid) {
                    throw new IOException("mapping file line " + lineNumber + ": " + invalid.getMessage());
                }
            }
        }
        if (entries.isEmpty()) {
            throw new IOException("mapping file declares no resource mappings");
        }
        return new Mapping(entries);
    }

    /** Convert a capacity or quota scalar, preserving the unlimited sentinel and an explicit zero. */
    public long scaleQuantity(String legacy, long quantity) {
        Entry entry = require(legacy);
        if (quantity < 0) {
            // The only negative scalar is the quota "remove limit" sentinel; it needs no rescaling.
            return quantity;
        }
        return multiply(legacy, quantity, entry.multiplier());
    }

    /** Rename and rescale a full reservation vector to standard units. */
    public Units convert(Units legacy) {
        var converted = new TreeMap<String, Long>();
        for (Map.Entry<String, Long> position : legacy.amounts().entrySet()) {
            Entry entry = require(position.getKey());
            converted.put(entry.standard(), multiply(position.getKey(), position.getValue(), entry.multiplier()));
        }
        return new Units(converted);
    }

    private Entry require(String legacy) {
        for (Entry entry : entries) {
            if (entry.legacy().equals(legacy)) {
                return entry;
            }
        }
        throw new IllegalArgumentException("no unit mapping for legacy resource: " + legacy);
    }

    private static long multiply(String legacy, long quantity, long multiplier) {
        long result;
        try {
            result = Math.multiplyExact(quantity, multiplier);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("conversion overflows supported range for " + legacy);
        }
        if (result > Units.MAX_QUANTITY) {
            throw new IllegalArgumentException("converted quantity out of supported range for " + legacy);
        }
        return result;
    }
}
