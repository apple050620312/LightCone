package lightcone.block;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ReferenceHashTable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Random;
import lightcone.compat.OwnMethods;
import lightcone.config.TestRegistries;
import lightcone.config.TestWorlds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 先看出樹葉不會改變時，答案一定要和真的更新一次相同。 */
class LeafDistanceTest {

    private static final int HEIGHT = 32;
    private static sun.misc.Unsafe unsafe;
    private static Method original;

    @BeforeAll
    static void prepare() throws ReflectiveOperationException {
        TestRegistries.prepare(); // 原木靠標籤認出來
        final Field access = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        access.setAccessible(true);
        unsafe = (sun.misc.Unsafe)access.get(null);
        original = LeavesBlock.class.getDeclaredMethod("updateDistance", BlockState.class, LevelAccessor.class, BlockPos.class);
        original.setAccessible(true);
    }

    private static void set(final Object target, final Class<?> type, final String name, final Object value) throws ReflectiveOperationException {
        final long offset = unsafe.objectFieldOffset(type.getDeclaredField(name));
        if (value instanceof final Integer number) {
            unsafe.putInt(target, offset, number);
        } else {
            unsafe.putObject(target, offset, value);
        }
    }

    /** 從 (0, 0) 開始、每邊 {@code chunks} 個區塊，從高度 0 開始的世界，其他地方都沒有載入。 */
    private static ServerLevel world(final int chunks) throws ReflectiveOperationException {
        final ConcurrentChainedLong2ReferenceHashTable<LevelChunk> loaded = new ConcurrentChainedLong2ReferenceHashTable<>();
        for (int x = 0; x < chunks; x++) {
            for (int z = 0; z < chunks; z++) {
                final LevelChunkSection[] sections = new LevelChunkSection[HEIGHT / 16];
                for (int i = 0; i < sections.length; i++) {
                    sections[i] = new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(), Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), null);
                }
                final LevelChunk chunk = (LevelChunk)unsafe.allocateInstance(LevelChunk.class);
                set(chunk, ChunkAccess.class, "sections", sections);
                set(chunk, ChunkAccess.class, "levelHeightAccessor", LevelHeightAccessor.create(0, HEIGHT));
                set(chunk, ChunkAccess.class, "minY", 0);
                set(chunk, ChunkAccess.class, "height", HEIGHT);
                loaded.put(ChunkPos.pack(x, z), chunk);
            }
        }
        final ServerChunkCache source = (ServerChunkCache)unsafe.allocateInstance(ServerChunkCache.class);
        set(source, ServerChunkCache.class, "fullChunks", loaded);
        final ServerLevel world = TestWorlds.world();
        set(world, ServerLevel.class, "chunkSource", source);
        return world;
    }

    private static BlockState at(final ServerLevel world, final BlockPos pos) {
        return world.getChunkIfLoaded(pos.getX() >> 4, pos.getZ() >> 4).getBlockState(pos);
    }

    private static void put(final ServerLevel world, final BlockPos pos, final BlockState state) {
        world.getChunkIfLoaded(pos.getX() >> 4, pos.getZ() >> 4).getSection(pos.getY() >> 4).setBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, state);
    }

    private static BlockState leaf(final Block block, final int distance) {
        return block.defaultBlockState().setValue(LeavesBlock.DISTANCE, distance);
    }

    /** 真的更新一次時會寫回去的方塊。 */
    private static BlockState updated(final ServerLevel world, final BlockPos pos) throws ReflectiveOperationException {
        final LevelAccessor view = (LevelAccessor)Proxy.newProxyInstance(LeafDistanceTest.class.getClassLoader(), new Class<?>[] {LevelAccessor.class},
            (proxy, method, args) -> {
                if (method.getName().equals("getBlockState")) {
                    return at(world, (BlockPos)args[0]);
                }
                throw new UnsupportedOperationException(method.getName());
            });
        return (BlockState)original.invoke(null, at(world, pos), view, pos);
    }

    @Test
    void 遊戲裡的樹葉都能先看出來() {
        final List<Block> all = BuiltInRegistries.BLOCK.stream().filter(LeavesBlock.class::isInstance).toList();
        assertTrue(all.size() >= 10, all::toString);
        assertAll(all.stream().map(block -> () -> {
            assertFalse(OwnMethods.has(block.getClass(), LeavesBlock.class, "tick"), block::toString);
            assertFalse(OwnMethods.has(block.defaultBlockState().getClass(), BlockBehaviour.BlockStateBase.class, "tick"), block::toString);
        }));
    }

    @Test
    void 答案和真的更新一次相同() throws ReflectiveOperationException {
        final Random random = new Random(20261229L);
        final ServerLevel world = world(2);
        final List<Block> leaves = List.of(Blocks.OAK_LEAVES, Blocks.CHERRY_LEAVES, Blocks.MANGROVE_LEAVES);
        final List<BlockState> others = List.of(Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(), Blocks.OAK_LOG.defaultBlockState(), Blocks.CHERRY_WOOD.defaultBlockState());
        int same = 0;
        int changed = 0;
        for (int round = 0; round < 12; round++) {
            final int logs = 2 + random.nextInt(30);
            for (final BlockPos pos : BlockPos.betweenClosed(0, 0, 0, 31, HEIGHT - 1, 31)) {
                put(world, pos, random.nextInt(4) != 0 ? leaf(leaves.get(random.nextInt(3)), 1 + random.nextInt(7))
                    : others.get(random.nextInt(logs) == 0 ? 2 + random.nextInt(2) : random.nextInt(2)));
            }
            for (int i = 0; i < 6_000; i++) {
                // 靠近上下兩端時也要測；周圍一圈的鄰居沒有載入，另外測
                final BlockPos pos = new BlockPos(1 + random.nextInt(30), random.nextInt(HEIGHT), 1 + random.nextInt(30));
                if (!(at(world, pos).getBlock() instanceof final LeavesBlock block)) {
                    continue;
                }
                final BlockState after = updated(world, pos);
                final boolean stays = after == at(world, pos);
                assertEquals(stays, LeafDistance.isSettled(world, pos, block), () -> pos + " " + at(world, pos) + " → " + after);
                if (stays) {
                    same++;
                } else {
                    changed++;
                    put(world, pos, after);
                    assertTrue(LeafDistance.isSettled(world, pos, block), () -> "剛更新過 " + pos);
                }
            }
        }
        assertTrue(same > 5_000 && changed > 5_000, "測到的情況太少：" + same + "、" + changed);
    }

    /** 原本的更新會把鄰居載入，所以不可以略過。 */
    @Test
    void 鄰居沒有載入時照原本的方式更新() throws ReflectiveOperationException {
        final ServerLevel world = world(1);
        final BlockPos edge = new BlockPos(15, 5, 7);
        final BlockPos inside = new BlockPos(7, 5, 7);
        put(world, edge, leaf(Blocks.OAK_LEAVES, 7));
        put(world, inside, leaf(Blocks.OAK_LEAVES, 7));
        final LeavesBlock leaves = (LeavesBlock)Blocks.OAK_LEAVES;
        assertFalse(LeafDistance.isSettled(world, edge, leaves));
        assertTrue(LeafDistance.isSettled(world, inside, leaves));
        assertFalse(LeafDistance.isSettled(world, new BlockPos(40, 5, 7), leaves), "自己的區塊也沒有載入");
        put(world, edge.below(), Blocks.OAK_LOG.defaultBlockState());
        put(world, edge, leaf(Blocks.OAK_LEAVES, 1));
        assertTrue(LeafDistance.isSettled(world, edge, leaves), "旁邊就是原木，後面的鄰居不必看");
    }

    @Test
    void 已經換成別的方塊時照原本的方式更新() throws ReflectiveOperationException {
        final ServerLevel world = world(1);
        final BlockPos pos = new BlockPos(7, 5, 7);
        put(world, pos, leaf(Blocks.BIRCH_LEAVES, 7));
        assertFalse(LeafDistance.isSettled(world, pos, (LeavesBlock)Blocks.OAK_LEAVES));
        put(world, pos, Blocks.AIR.defaultBlockState());
        assertFalse(LeafDistance.isSettled(world, pos, (LeavesBlock)Blocks.OAK_LEAVES));
    }

    /** 外掛產生的樹葉，更新時做別的事。 */
    private static final class PluginLeaves extends LeavesBlock {

        private PluginLeaves(final BlockBehaviour.Properties properties) {
            super(null, properties);
        }

        @Override
        protected void tick(final BlockState state, final ServerLevel level, final BlockPos pos, final RandomSource random) {}
    }

    @Test
    void 外掛自己的樹葉照原本的方式更新() throws ReflectiveOperationException {
        assertFalse(LeafDistance.isSettled(null, BlockPos.ZERO, (LeavesBlock)unsafe.allocateInstance(PluginLeaves.class)), "連世界都不可以讀");
        assertTrue(OwnMethods.has(PluginLeaves.class, LeavesBlock.class, "tick"));
        assertFalse(OwnMethods.has(PluginLeaves.class, LeavesBlock.class, "randomTick"));
    }

    /** 方塊沒有換，換掉的是方塊狀態。 */
    private static final class PluginState extends BlockState {

        private PluginState() {
            super(null, null, null);
        }

        @Override
        public void tick(final ServerLevel level, final BlockPos pos, final RandomSource random) {}
    }

    @Test
    void 方塊狀態自己處理更新時照原本的方式更新() throws ReflectiveOperationException {
        final BlockState settled = leaf(Blocks.OAK_LEAVES, 7);
        final BlockState replaced = (BlockState)unsafe.allocateInstance(PluginState.class);
        for (Class<?> type = BlockState.class; type != Object.class; type = type.getSuperclass()) {
            for (final Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                final long offset = unsafe.objectFieldOffset(field);
                switch (field.getType().getName()) {
                    case "boolean" -> unsafe.putBoolean(replaced, offset, unsafe.getBoolean(settled, offset));
                    case "byte" -> unsafe.putByte(replaced, offset, unsafe.getByte(settled, offset));
                    case "int" -> unsafe.putInt(replaced, offset, unsafe.getInt(settled, offset));
                    case "float" -> unsafe.putFloat(replaced, offset, unsafe.getFloat(settled, offset));
                    case "long" -> unsafe.putLong(replaced, offset, unsafe.getLong(settled, offset));
                    default -> {
                        assertFalse(field.getType().isPrimitive(), field::toString);
                        unsafe.putObject(replaced, offset, unsafe.getObject(settled, offset));
                    }
                }
            }
        }
        final ServerLevel world = world(1);
        final BlockPos pos = new BlockPos(7, 5, 7);
        put(world, pos, settled);
        assertTrue(LeafDistance.isSettled(world, pos, (LeavesBlock)Blocks.OAK_LEAVES));
        put(world, pos, replaced);
        assertSame(replaced, at(world, pos));
        assertFalse(LeafDistance.isSettled(world, pos, (LeavesBlock)Blocks.OAK_LEAVES));
    }
}
