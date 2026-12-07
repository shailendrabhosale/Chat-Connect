package dev.chatconnect.auth.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class UuidV7Test {

    @Test
    void hasVersion7AndRfcVariant() {
        UUID id = UuidV7.generate();

        assertThat(id.version()).isEqualTo(7);
        assertThat(id.variant()).isEqualTo(2); // RFC 4122/9562 (binary 10)
    }

    @Test
    void embedsTheTimestampInTheTop48Bits() {
        long millis = 1_764_000_000_123L;

        assertThat(UuidV7.epochMillis(UuidV7.generate(millis, new Random(1)))).isEqualTo(millis);
    }

    @Test
    void laterMillisecondsSortHigher() {
        UUID earlier = UuidV7.generate(1_000L, new Random(1));
        UUID later = UuidV7.generate(1_001L, new Random(2));

        assertThat(earlier.toString()).isLessThan(later.toString());
    }

    @Test
    void doesNotRepeat() {
        Set<UUID> ids = new HashSet<>();
        for (int i = 0; i < 100_000; i++) {
            ids.add(UuidV7.generate());
        }
        assertThat(ids).hasSize(100_000);
    }
}
