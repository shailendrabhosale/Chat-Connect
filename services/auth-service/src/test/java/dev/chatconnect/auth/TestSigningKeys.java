package dev.chatconnect.auth;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;

/** Throwaway RSA keys as PKCS#8 PEM files, like the mounted production key (never committed). */
public final class TestSigningKeys {

    private static Path shared;

    private TestSigningKeys() {
    }

    /** One key for the whole test JVM. */
    public static synchronized Path shared() {
        if (shared == null) {
            shared = write(generate("RSA", 2048));
        }
        return shared;
    }

    public static KeyPair generate(String algorithm, int bits) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm);
            generator.initialize(bits);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static Path write(KeyPair pair) {
        return writeRaw("-----BEGIN PRIVATE KEY-----\n" // gitleaks:allow PEM marker literal; key generated at test time
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(pair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n");
    }

    public static Path writeRaw(String content) {
        try {
            Path file = Files.createTempFile("jwt-signing-", ".pem");
            file.toFile().deleteOnExit();
            Files.writeString(file, content, StandardCharsets.US_ASCII);
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
