package permitmill.grant.cli;

import permitmill.grant.Authority;
import permitmill.grant.CheckpointStore;
import permitmill.grant.http.Json;
import permitmill.grant.http.Representation;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) {
        int result;
        try {
            result = execute(args);
        } catch (IllegalArgumentException invalid) {
            System.err.println("permitmill: " + invalid.getMessage());
            result = 2;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            result = 130;
        } catch (IOException failure) {
            System.err.println("permitmill: " + failure.getMessage());
            result = 1;
        }
        if (result != 0) {
            System.exit(result);
        }
    }

    private static int execute(String[] args) throws IOException, InterruptedException {
        if (args.length == 0 || args[0].equals("help") || args[0].equals("--help")) {
            System.out.print("""
                permitmill serve --journal PATH --identities PATH [--checkpoint PATH] [--checkpoint-every N]
                                 [--port PORT] [--address 127.0.0.1|::1]
                                 [--offer-ms MILLIS] [--fixture-clock MILLIS]
                                 [--fixture-worker-delay MILLIS] [--fixture-fault OPERATION:BOUNDARY]
                permitmill verify --journal PATH
                permitmill checkpoint --journal PATH [--checkpoint PATH]
                permitmill client --url URL [--token-file PATH] [--method GET|POST] [--form KEY=VALUE&...]
                """);
            return 0;
        }
        String[] options = Arrays.copyOfRange(args, 1, args.length);
        return switch (args[0]) {
            case "serve" -> serve(options);
            case "verify" -> verify(options);
            case "checkpoint" -> checkpoint(options);
            case "client" -> LocalClient.execute(options);
            default -> throw new IllegalArgumentException("unknown command: " + args[0]);
        };
    }

    private static int serve(String[] args) throws IOException, InterruptedException {
        var options = Options.parse(args);
        try (var running = RunningService.open(options)) {
            var hook = new Thread(running::close, "permitmill-shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
            try {
                int port = running.start();
                System.out.printf("READY port=%d format=v1%n", port);
                System.out.flush();
                running.await();
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (IllegalStateException shuttingDown) {
                    // JVM is already executing service shutdown.
                }
            }
        }
        return 0;
    }

    private static int verify(String[] args) throws IOException {
        var options = Options.values(args, Set.of("journal"));
        var file = Path.of(Options.required(options, "journal"));
        System.out.println(Json.stringify(Representation.audit(Authority.inspect(file))));
        return 0;
    }

    private static int checkpoint(String[] args) throws IOException {
        var options = Options.values(args, Set.of("journal", "checkpoint"));
        var journal = Path.of(Options.required(options, "journal"));
        var store = new CheckpointStore(options.containsKey("checkpoint")
            ? Path.of(options.get("checkpoint")) : CheckpointStore.defaultPath(journal));
        var result = Authority.checkpoint(journal, store);
        System.out.println(Json.stringify(Map.of("sequence", result.sequence(), "offset", result.offset(),
            "skippedTransactions", result.skippedTransactions(), "checkpoint", result.checkpoint().toString())));
        return 0;
    }
}
