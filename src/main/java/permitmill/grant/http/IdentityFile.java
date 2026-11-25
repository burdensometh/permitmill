package permitmill.grant.http;

import permitmill.queue.Ticket;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

public final class IdentityFile {
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{16,96}");
    private static final long MAX_BYTES = 32_768;

    public record Principal(String tenant, boolean admin) {
    }

    private record Key(byte[] digest, Principal principal) {
    }

    private final List<Key> keys;

    private IdentityFile(List<Key> keys) {
        this.keys = List.copyOf(keys);
    }

    public static IdentityFile load(Path path) throws IOException {
        if (Files.size(path) > MAX_BYTES) {
            throw new IOException("identity file is too large");
        }
        var keys = new ArrayList<Key>();
        var tenants = new java.util.HashSet<String>();
        var tokens = new java.util.HashSet<String>();
        boolean adminExists = false;
        int lineNumber = 0;
        for (String source : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            lineNumber++;
            String line = source.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] parts = line.split("\\s+");
            try {
                if (parts.length != 3 || !TOKEN.matcher(parts[2]).matches()) {
                    throw new IllegalArgumentException();
                }
                boolean admin = switch (parts[0]) {
                    case "tenant" -> false;
                    case "admin" -> true;
                    default -> throw new IllegalArgumentException();
                };
                Ticket.checkIdentifier(parts[1]);
                byte[] digest = hash(parts[2]);
                if ((admin && adminExists) || !tenants.add(parts[1])
                        || !tokens.add(HexFormat.of().formatHex(digest))) {
                    throw new IllegalArgumentException();
                }
                keys.add(new Key(digest, new Principal(parts[1], admin)));
                adminExists |= admin;
            } catch (IllegalArgumentException invalid) {
                throw new IOException("invalid identity file line " + lineNumber);
            }
        }
        if (!adminExists || keys.size() < 2) {
            throw new IOException("identity file needs one admin and at least one tenant");
        }
        return new IdentityFile(keys);
    }

    public Principal authenticate(String authorization) {
        String prefix = "Bearer ";
        if (authorization == null || !authorization.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return null;
        }
        String token = authorization.substring(prefix.length());
        if (!TOKEN.matcher(token).matches()) {
            return null;
        }
        byte[] candidate = hash(token);
        Principal matched = null;
        for (Key key : keys) {
            if (MessageDigest.isEqual(key.digest(), candidate)) {
                matched = key.principal();
            }
        }
        return matched;
    }

    public boolean hasTenant(String tenant) {
        return keys.stream().anyMatch(key -> !key.principal().admin() && key.principal().tenant().equals(tenant));
    }

    private static byte[] hash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
