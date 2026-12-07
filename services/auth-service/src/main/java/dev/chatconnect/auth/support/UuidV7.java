package dev.chatconnect.auth.support;

import java.security.SecureRandom;
import java.util.Random;
import java.util.UUID;

/**
 * RFC 9562 UUIDv7: 48-bit Unix-epoch milliseconds, version 7, 74 random bits. IDs are roughly
 * time-ordered (index-friendly inserts), but never sort by them for correctness: ordering truth is
 * seq (I2), and ids within one millisecond are random relative to each other.
 */
public final class UuidV7 {

    private static final Random RANDOM = new SecureRandom();

    private UuidV7() {
    }

    public static UUID generate() {
        return generate(System.currentTimeMillis(), RANDOM);
    }

    static UUID generate(long epochMillis, Random random) {
        long msb = (epochMillis & 0xFFFF_FFFF_FFFFL) << 16 | 0x7000L | (random.nextInt() & 0x0FFF);
        long lsb = random.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL | 0x8000_0000_0000_0000L;
        return new UUID(msb, lsb);
    }

    public static long epochMillis(UUID uuid) {
        return uuid.getMostSignificantBits() >>> 16;
    }
}
