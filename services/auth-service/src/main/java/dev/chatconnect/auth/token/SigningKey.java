package dev.chatconnect.auth.token;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;

/**
 * The RS256 signing key (ADR-005), read once at startup from a mounted PKCS#8 PEM file. The
 * public half is derived from the private CRT key; the kid is the RFC 7638 thumbprint of the
 * public key, so the same key always gets the same kid and rotation (P21) needs no config.
 * Fails fast: no file, not RSA, or under 2048 bits means no startup.
 */
public final class SigningKey {

    static final int MIN_BITS = 2048;

    private final RSAKey key;

    private SigningKey(RSAKey key) {
        this.key = key;
    }

    public static SigningKey load(Path pemFile) {
        String pem;
        try {
            pem = Files.readString(pemFile, StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read JWT signing key file " + pemFile, e);
        }
        if (!pem.contains("-----BEGIN PRIVATE KEY-----")) { // gitleaks:allow PEM marker literal, not a key
            throw new IllegalStateException("JWT signing key must be a PKCS#8 PEM (BEGIN PRIVATE KEY): " + pemFile);
        }
        String base64 = pem.replaceAll("-----(BEGIN|END) PRIVATE KEY-----", "").replaceAll("\\s", "");
        try {
            KeyFactory rsa = KeyFactory.getInstance("RSA");
            if (!(rsa.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)))
                    instanceof RSAPrivateCrtKey privateKey)) {
                throw new IllegalStateException("JWT signing key must be an RSA CRT private key: " + pemFile);
            }
            if (privateKey.getModulus().bitLength() < MIN_BITS) {
                throw new IllegalStateException("JWT signing key must be at least " + MIN_BITS + " bits: " + pemFile);
            }
            RSAPublicKey publicKey = (RSAPublicKey) rsa.generatePublic(
                    new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
            return new SigningKey(new RSAKey.Builder(publicKey)
                    .privateKey(privateKey)
                    .keyUse(KeyUse.SIGNATURE)
                    .algorithm(JWSAlgorithm.RS256)
                    .keyIDFromThumbprint()
                    .build());
        } catch (GeneralSecurityException | IllegalArgumentException | JOSEException e) {
            throw new IllegalStateException("invalid JWT signing key " + pemFile, e);
        }
    }

    public RSAKey rsaKey() {
        return key;
    }

    public String keyId() {
        return key.getKeyID();
    }

    /** Public members only: kty, e, n, use, alg, kid. Never d, p, q, dp, dq, qi. */
    public JWKSet publicJwkSet() {
        return new JWKSet(key.toPublicJWK());
    }
}
