package lightcone.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** 液面上緣必須和 {@code Fluid.getAABB} 一樣，先用 int 加 float。 */
class FluidCollisionsTest {

    @Test
    void waterSourceTopMatchesIntegerPlusFloat() {
        final float height = 8.0F / 9.0F;
        final double top = FluidCollisions.top(64, height);
        assertEquals(64.88888549804688D, top);
        assertNotEquals(64.0D + height, top);
    }
}
