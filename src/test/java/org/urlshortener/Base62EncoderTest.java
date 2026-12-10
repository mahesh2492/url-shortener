package org.urlshortener;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class Base62EncoderTest {

    @Test
    void encodesCompactCodesWithoutCollisionsIn40BitDomain() {
        long[] keys = Base62Encoder.deriveRoundKeys("test-secret-1");
        Set<String> seen = new HashSet<>();

        for (long id = 100_000_000L; id < 100_050_000L; id++) {
            String code = Base62Encoder.encode(id, keys);
            assertTrue(code.length() <= 7, "Expected <= 7 chars for 40-bit ID, got: " + code);
            assertTrue(seen.add(code), "Collision detected for ID: " + id);

            long scrambled = Base62Encoder.scramble(id, keys);
            assertEquals(id, Base62Encoder.unscramble(scrambled, keys));
        }
    }

    @Test
    void cycleWalkingPreventsCollisionsAcross40BitBoundary() {
        long[] prodKeys = Base62Encoder.deriveRoundKeys("prod-secret");

        // Regression test for exact pair that collided without cycle-walking
        long smallId = 513_843_506_172L;
        long largeId = 1_099_513_504_965L;

        String smallCode = Base62Encoder.encode(smallId, prodKeys);
        String largeCode = Base62Encoder.encode(largeId, prodKeys);

        assertNotEquals(smallCode, largeCode, "40-bit and 62-bit fallback domains must never collide");
        assertEquals(smallId, Base62Encoder.unscramble(Base62Encoder.scramble(smallId, prodKeys), prodKeys));
        assertEquals(largeId, Base62Encoder.unscramble(Base62Encoder.scramble(largeId, prodKeys), prodKeys));

        // Check boundary neighborhood around 2^40
        long limit = Base62Encoder.SMALL_DOMAIN_LIMIT;
        Set<String> boundaryCodes = new HashSet<>();
        for (long id = limit - 500; id <= limit + 500; id++) {
            String code = Base62Encoder.encode(id, prodKeys);
            assertTrue(boundaryCodes.add(code), "Boundary collision at ID: " + id);
            assertEquals(id, Base62Encoder.unscramble(Base62Encoder.scramble(id, prodKeys), prodKeys));
        }
    }

    @Test
    void differentSecretsProduceDifferentCodesAndSameSecretIsDeterministic() {
        long id = 100_000_000L;
        String codeA1 = Base62Encoder.encode(id, "secret-alpha");
        String codeA2 = Base62Encoder.encode(id, "secret-alpha");
        String codeB = Base62Encoder.encode(id, "secret-beta");

        assertEquals(codeA1, codeA2);
        assertNotEquals(codeA1, codeB);
    }
}