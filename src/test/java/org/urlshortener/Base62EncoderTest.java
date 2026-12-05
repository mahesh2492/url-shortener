package org.urlshortener;

import org.junit.jupiter.api.Test;
import java.util.HashSet;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class Base62EncoderTest {

    @Test
    void encodesBoundaryValuesCorrectly() {
        assertEquals("0", Base62Encoder.encode(0));
        assertEquals("9", Base62Encoder.encode(9));
        assertEquals("a", Base62Encoder.encode(10));
        assertEquals("Z", Base62Encoder.encode(61));
        assertEquals("10", Base62Encoder.encode(62));
        assertEquals("6LAze", Base62Encoder.encode(100_000_000L));
        assertEquals("aZl8N0y58M7", Base62Encoder.encode(Long.MAX_VALUE));
    }

    @Test
    void rejectsNegativeIds() {
        assertThrows(IllegalArgumentException.class, () -> Base62Encoder.encode(-1L));
    }

    @Test
    void producesUniqueCodesAcrossRange() {
        Set<String> seen = new HashSet<>();
        for (long id = 100_000_000L; id < 100_010_000L; id++) {
            assertTrue(seen.add(Base62Encoder.encode(id)), "Collision at ID: " + id);
        }
    }
}