package permitmill.grant.cli;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;

final class LocalClient {
    private LocalClient() {
    }

    static int execute(String[] args) throws IOException, InterruptedException {
        var values = Options.values(args, Set.of("url", "token-file", "method", "form"));
        URI endpoint = URI.create(Options.required(values, "url"));
        if (!"http".equals(endpoint.getScheme()) || !Set.of("127.0.0.1", "[::1]").contains(nullSafe(endpoint.getHost()))
            || endpoint.getPort() < 1 || endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null
            || endpoint.getFragment() != null) {
            throw new IllegalArgumentException("url must target a loopback PermitMill endpoint");
        }
        String method = values.getOrDefault("method", "GET");
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10));
        switch (method) {
            case "GET" -> {
                if (values.containsKey("form")) {
                    throw new IllegalArgumentException("form requires POST");
                }
                request.GET();
            }
            case "POST" -> {
                if (values.containsKey("form")) {
                    request.header("Content-Type", "application/x-www-form-urlencoded");
                    request.POST(HttpRequest.BodyPublishers.ofString(values.get("form"), StandardCharsets.UTF_8));
                } else {
                    request.POST(HttpRequest.BodyPublishers.noBody());
                }
            }
            default -> throw new IllegalArgumentException("unsupported HTTP method");
        }
        if (values.containsKey("token-file")) {
            Path file = Path.of(values.get("token-file"));
            if (Files.size(file) > 128) {
                throw new IllegalArgumentException("token file exceeds size limit");
            }
            String token = Files.readString(file, StandardCharsets.US_ASCII).strip();
            request.header("Authorization", "Bearer " + token);
        }
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                System.out.print(response.body());
                return 0;
            }
            System.err.println("HTTP " + response.statusCode());
            System.err.print(response.body());
            return 3;
        }
    }

    private static String nullSafe(String text) {
        return text == null ? "" : text;
    }
}
