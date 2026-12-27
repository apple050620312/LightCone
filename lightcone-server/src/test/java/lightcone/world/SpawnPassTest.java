package lightcone.world;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 生怪查詢用的區塊判斷必須走 SpawnPass 自己的方法，不能另寫一份。 */
class SpawnPassTest {

    @Test
    void sectionCoordMatchesChunkCoord() {
        final int[] blocks = {0, 15, 16, -1, -16, -17, 31, -32};
        for (final int block : blocks) {
            assertEquals(block >> 4, SectionPos.blockToSectionCoord(block), Integer.toString(block));
            assertEquals(ChunkPos.containing(new BlockPos(block, 64, block)).x(), SectionPos.blockToSectionCoord(block));
        }
    }

    @Test
    void spawnPassContainsOnlyTheChunkBlocks() {
        final ChunkPos chunk = new ChunkPos(2, -3);
        assertTrue(SpawnPass.contains(chunk, new BlockPos(32, 70, -48)));
        assertTrue(SpawnPass.contains(chunk, new BlockPos(47, -10, -33)));
        assertFalse(SpawnPass.contains(chunk, new BlockPos(31, 70, -48)));
        assertFalse(SpawnPass.contains(chunk, new BlockPos(48, 70, -48)));
        assertFalse(SpawnPass.contains(chunk, new BlockPos(32, 70, -49)));
        assertFalse(SpawnPass.contains(chunk, new BlockPos(32, 70, -32)));
    }

    @Test
    void pluginRanForgetsTheCurrentPass() {
        SpawnPass.pluginRan();
        SpawnPass.end();
    }
}
