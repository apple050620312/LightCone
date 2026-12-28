package lightcone.entity;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class InsideBlocksTest {

    private static final double[] WIDTHS = {0.25, 0.3, 0.4, 0.5, 0.6, 0.7, 0.9, 0.98, 1.0, 1.3965, 2.0, 3.0};
    private static final double[] HEIGHTS = {0.25, 0.3, 0.5, 0.7, 0.8, 0.9, 1.0, 1.4, 1.7, 1.8, 1.95, 2.0, 2.9};
    private static final double[] NUDGES = {0.0, 1.0E-5, 1.0E-5F, 0.5E-5, 1.0E-6, 1.0E-7, 1.0E-9, 2.0E-5, 9.0E-6};
    private static final double[] MOVES = {0.0, 0.0, 1.0E-6, 1.0E-5, 0.0784, 0.1, 0.21, 0.5, 1.0, 1.7, 3.9};

    @BeforeAll
    static void prepare() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void 範圍包含原本檢查的每一格() {
        final Random random = new Random(20261227L);
        long seen = 0L;
        long moved = 0L;
        for (int round = 0; round < 150_000; round++) {
            final EntityDimensions size = EntityDimensions.scalable((float) pick(random, WIDTHS), (float) pick(random, HEIGHTS));
            final int far = switch (random.nextInt(4)) {
                case 0 -> (int) InsideBlocks.FARTHEST - 8;
                case 1 -> 600;
                default -> 40;
            };
            final Vec3 from = new Vec3(place(random, far, size.width() / 2.0), place(random, 40, size.height()), place(random, far, size.width() / 2.0));
            final Vec3 to = from.add(move(random), move(random), move(random));
            final LongSet visited = new LongOpenHashSet();
            if (random.nextBoolean()) {
                visit(from, to, size, visited);
            } else {
                Vec3 at = from;
                final Vec3 delta = to.subtract(from);
                for (final Direction.Axis axis : Direction.axisStepOrder(delta)) {
                    if (delta.get(axis) != 0.0) {
                        final Vec3 next = at.relative(axis.getPositive(), delta.get(axis));
                        visit(at, next, size, visited);
                        at = next;
                    }
                }
            }
            visit(to, to, size, visited);
            final InsideBlocks.Reach reach = new InsideBlocks.Reach();
            reach.add(size.makeBoundingBox(to), from, to);
            for (final long key : visited) {
                assertTrue(reach.contains(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key)),
                    () -> "少看了 " + BlockPos.of(key) + "，從 " + from + " 到 " + to + "，大小 " + size);
            }
            seen += visited.size();
            moved += from.equals(to) ? 0L : 1L;
        }
        assertTrue(seen > 600_000L && moved > 100_000L, "測到的情況太少：" + seen + "、" + moved);
    }

    @Test
    void 沒有任何移動時照原本的方式檢查() {
        assertFalse(new InsideBlocks.Reach().harmless(null));
    }

    @Test
    void 座標不是數字或太遠時照原本的方式檢查() {
        for (final double bad : new double[] {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1.7E7, -1.7E7}) {
            final InsideBlocks.Reach reach = new InsideBlocks.Reach();
            final Vec3 at = new Vec3(bad, 64.0, 0.0);
            reach.add(new AABB(bad - 0.3, 64.0, -0.3, bad + 0.3, 65.0, 0.3), at, at);
            assertFalse(reach.harmless(null), () -> "座標 " + bad);
        }
    }

    @Test
    void 移動得太遠時照原本的方式檢查() {
        final InsideBlocks.Reach reach = new InsideBlocks.Reach();
        reach.add(new AABB(-0.3, 64.0, -0.3, 0.3, 66.0, 0.3), new Vec3(12.0, 64.0, 12.0), new Vec3(0.0, 64.0, 0.0));
        assertFalse(reach.harmless(null));
    }

    @Test
    void 會影響實體的方塊照常檢查() {
        final List<Block> affecting = List.of(Blocks.FIRE, Blocks.SOUL_FIRE, Blocks.CACTUS, Blocks.COBWEB, Blocks.SWEET_BERRY_BUSH, Blocks.NETHER_PORTAL,
            Blocks.END_PORTAL, Blocks.END_GATEWAY, Blocks.POWDER_SNOW, Blocks.HONEY_BLOCK, Blocks.HOPPER, Blocks.CAMPFIRE, Blocks.STONE_PRESSURE_PLATE,
            Blocks.OAK_BUTTON, Blocks.TRIPWIRE, Blocks.DETECTOR_RAIL, Blocks.BUBBLE_COLUMN, Blocks.WITHER_ROSE, Blocks.WHEAT, Blocks.LILY_PAD,
            Blocks.BIG_DRIPLEAF, Blocks.LAVA_CAULDRON, Blocks.WATER_CAULDRON, Blocks.FROGSPAWN, Blocks.PITCHER_CROP);
        assertAll(affecting.stream().map(block -> () -> assertFalse(InsideBlocks.harmless(block.defaultBlockState()), block::toString)));
    }

    @Test
    void 裡面有液體時照常檢查() {
        assertAll(Stream.of(
            Blocks.WATER.defaultBlockState(), Blocks.LAVA.defaultBlockState(), Blocks.KELP.defaultBlockState(), Blocks.SEAGRASS.defaultBlockState(),
            Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true)
        ).map(state -> () -> assertFalse(InsideBlocks.harmless(state), state::toString)));
    }

    @Test
    void 不會影響實體的方塊可以省略() {
        final List<Block> plain = List.of(Blocks.AIR, Blocks.CAVE_AIR, Blocks.STONE, Blocks.GRASS_BLOCK, Blocks.SHORT_GRASS, Blocks.SNOW, Blocks.OAK_FENCE,
            Blocks.TORCH, Blocks.RAIL, Blocks.CHEST, Blocks.FARMLAND, Blocks.OAK_SLAB);
        assertAll(plain.stream().map(block -> () -> assertTrue(InsideBlocks.harmless(block.defaultBlockState()), block::toString)));
    }

    @Test
    void 外掛自己的方塊狀態有自己的處理時照常檢查() {
        assertAll(
            () -> assertFalse(InsideBlocks.harmless(new BurningState())),
            () -> assertTrue(InsideBlocks.harmless(new PlainState()))
        );
    }

    /** 外掛產生的方塊狀態，碰到時有自己的處理。 */
    private static final class BurningState extends BlockState {
        BurningState() {
            super(Blocks.STONE, new Property<?>[0], new Comparable<?>[0]);
        }

        @Override
        public void entityInside(final Level level, final BlockPos pos, final Entity entity, final InsideBlockEffectApplier effects, final boolean precise) {
            entity.igniteForSeconds(1.0F);
        }
    }

    /** 外掛產生的方塊狀態，改的是別的部分。 */
    private static final class PlainState extends BlockState {
        PlainState() {
            super(Blocks.STONE, new Property<?>[0], new Comparable<?>[0]);
        }

        @Override
        public String toString() {
            return "外掛的石頭";
        }
    }

    @Test
    void 要知道碰到哪些方塊的實體不省略() {
        assertAll(
            () -> assertFalse(InsideBlocks.skips(ServerPlayer.class)),
            () -> assertFalse(InsideBlocks.skips(ThrownEnderpearl.class)),
            () -> assertFalse(InsideBlocks.skips(WatchingZombie.class)),
            () -> assertFalse(InsideBlocks.skips(FixedBoxZombie.class)),
            () -> assertTrue(InsideBlocks.skips(Zombie.class)),
            () -> assertTrue(InsideBlocks.skips(ItemEntity.class)),
            () -> assertTrue(InsideBlocks.skips(Shulker.class))
        );
    }

    /** 外掛自己寫的實體，要知道碰到哪些方塊。 */
    private static final class WatchingZombie extends Zombie {
        WatchingZombie(final EntityType<? extends Zombie> type, final Level level) {
            super(type, level);
        }

        @Override
        protected void onInsideBlock(final net.minecraft.world.level.block.state.BlockState state) {}
    }

    /** 外掛自己寫的實體，碰撞盒不跟著位置走。 */
    private static final class FixedBoxZombie extends Zombie {
        FixedBoxZombie(final EntityType<? extends Zombie> type, final Level level) {
            super(type, level);
        }

        @Override
        protected AABB makeBoundingBox(final Vec3 position) {
            return new AABB(BlockPos.ZERO);
        }
    }

    /** 和 {@code Entity.checkInsideBlocks} 相同的走法，記下它看的每一格。 */
    private static void visit(final Vec3 from, final Vec3 to, final EntityDimensions size, final LongSet visited) {
        BlockGetter.forEachBlockIntersectedBetween(from, to, size.makeBoundingBox(to).deflate(1.0E-5F), (pos, step) -> {
            visited.add(pos.asLong());
            return true;
        });
    }

    /** 專挑碰撞盒的邊正好在方塊邊界附近的位置。 */
    private static double place(final Random random, final int far, final double edge) {
        final double base = random.nextInt(-far, far);
        return switch (random.nextInt(4)) {
            case 0 -> base + random.nextDouble();
            case 1 -> base + 0.5;
            case 2 -> base + edge + nudge(random);
            default -> base - edge + nudge(random);
        };
    }

    private static double move(final Random random) {
        final double size = pick(random, MOVES) + (random.nextInt(3) == 0 ? nudge(random) : 0.0);
        return random.nextBoolean() ? size : -size;
    }

    private static double nudge(final Random random) {
        final double size = pick(random, NUDGES);
        return random.nextBoolean() ? size : -size;
    }

    private static double pick(final Random random, final double[] values) {
        return values[random.nextInt(values.length)];
    }
}
