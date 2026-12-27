package lightcone.region;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;

class TagDigestTest {

    private static CompoundTag entity(final double x) {
        final CompoundTag tag = new CompoundTag();
        tag.putString("id", "minecraft:pig");
        final CompoundTag pos = new CompoundTag();
        pos.putDouble("x", x);
        final ListTag list = new ListTag();
        list.add(pos);
        tag.put("Pos", list);
        return tag;
    }

    @Test
    void sameContentGivesTheSameDigest() {
        assertEquals(TagDigest.of(entity(1.0)), TagDigest.of(entity(1.0)));
    }

    @Test
    void anyNestedDifferenceChangesTheDigest() {
        assertNotEquals(TagDigest.of(entity(1.0)), TagDigest.of(entity(Math.nextUp(1.0))));
        final CompoundTag more = entity(1.0);
        more.putBoolean("Persistent", true);
        assertNotEquals(TagDigest.of(entity(1.0)), TagDigest.of(more));
    }
}
