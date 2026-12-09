package org.urlshortener;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class Base62EncoderTest {

    @Test
    void encodesNonNegativeIdsWithZeroCollisions() {
        Set<String> codes = new HashSet<>();
        for (long id = 100_000_000L; id < 100_010_000L; id++) {
            String code = Base62Encoder.encode(id);
            assertNotNull(code);
            assertTrue(code.length() >= 1 && code.length() <= 11);
            assertTrue(codes.add(code), "Collision detected for id: " + id);
        }
    }

    @Test
    void scrambleIsInvertibleAndNonSequential() {
        long id1 = 100_000_000L;
        long id2 = 100_000_001L;

        assertEquals(id1, Base62Encoder.unscramble(Base62Encoder.scramble(id1)));
        assertEquals(Long.MAX_VALUE, Base62Encoder.unscramble(Base62Encoder.scramble(Long.MAX_VALUE)));

        String code1 = Base62Encoder.encode(id1);
        String code2 = Base62Encoder.encode(id2);
        assertNotEquals(code1.substring(0, code1.length() - 1), code2.substring(0, code2.length() - 1));
    }

    @Test
    void handlesBoundaryValues() {
        assertDoesNotThrow(() -> Base62Encoder.encode(0L));
        assertTrue(Base62Encoder.encode(Long.MAX_VALUE).length() <= 11);
        assertThrows(IllegalArgumentException.class, () -> Base62Encoder.encode(-1L));
    }
}