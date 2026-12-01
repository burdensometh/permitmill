package permitmill.grant.cli;

import permitmill.grant.Authority;
import permitmill.grant.CheckpointStore;
import permitmill.journal.Batch;
import permitmill.journal.FaultControl;
import permitmill.lease.FixtureClock;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

record Options(Path journal, Path checkpoint, Path identities, InetSocketAddress address, long offerMillis,
               long workerDelay, long checkpointEvery, FixtureClock fixtureClock, FaultControl fault) {
    private static final Set<String> FLAGS = Set.of("journal", "checkpoint", "identities", "port", "address", "offer-ms",
        "fixture-clock", "fixture-fault", "fixture-worker-delay", "checkpoint-every");

    static Options parse(String[] args) throws UnknownHostException {
        var options = values(args, FLAGS);
        String host = options.getOrDefault("address", "127.0.0.1");
        if (!Set.of("127.0.0.1", "::1").contains(host)) {
            throw new IllegalArgumentException("address must be 127.0.0.1 or ::1");
        }
        int port = (int) number(options.getOrDefault("port", "8080"), "port", 0, 65535);
        long offer = number(options.getOrDefault("offer-ms", "10000"), "offer-ms", 1, Authority.MAX_OFFER_MILLIS);
        long workerDelay = number(options.getOrDefault("fixture-worker-delay", "0"), "fixture-worker-delay", 0, 5_000);
        long checkpointEvery = number(options.getOrDefault("checkpoint-every", "0"), "checkpoint-every", 0, 1_000_000);
        FixtureClock clock = null;
        if (options.containsKey("fixture-clock")) {
            clock = new FixtureClock(number(options.get("fixture-clock"), "fixture-clock", 0, FixtureClock.MAX_EPOCH_MILLIS));
        }
        FaultControl fault = FaultControl.disabled();
        if (options.containsKey("fixture-fault")) {
            if (clock == null) {
                throw new IllegalArgumentException("fixture-fault requires fixture-clock");
            }
            String[] terms = options.get("fixture-fault").split(":", -1);
            if (terms.length != 2) {
                throw new IllegalArgumentException("fixture-fault needs OPERATION:BOUNDARY");
            }
            fault = FaultControl.fixture(Batch.Operation.valueOf(terms[0]), FaultControl.Boundary.valueOf(terms[1]));
        }
        Path journal = Path.of(required(options, "journal"));
        Path checkpoint = options.containsKey("checkpoint") ? Path.of(options.get("checkpoint"))
            : CheckpointStore.defaultPath(journal);
        return new Options(journal, checkpoint, Path.of(required(options, "identities")),
            new InetSocketAddress(InetAddress.getByName(host), port), offer, workerDelay, checkpointEvery, clock, fault);
    }

    static Map<String, String> values(String[] args, Set<String> allowed) {
        if (args.length % 2 != 0) {
            throw new IllegalArgumentException("each option needs a value");
        }
        var options = new LinkedHashMap<String, String>();
        for (int i = 0; i < args.length; i += 2) {
            String flag = args[i];
            if (!flag.startsWith("--") || !allowed.contains(flag.substring(2))) {
                throw new IllegalArgumentException("unknown option: " + flag);
            }
            String name = flag.substring(2);
            if (options.putIfAbsent(name, args[i + 1]) != null) {
                throw new IllegalArgumentException("repeated option: " + flag);
            }
        }
        return options;
    }

    static String required(Map<String, String> values, String name) {
        String value = values.get(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("missing --" + name);
        }
        return value;
    }

    private static long number(String source, String name, long min, long max) {
        try {
            long value = Long.parseLong(source);
            if (value >= min && value <= max) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            // Treat parsing and range violations as the same option error.
        }
        throw new IllegalArgumentException("option --" + name + " out of range");
    }
}
