package lightcone.plugin;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 會改很多狀態的事情，開始之前都要先確認堆疊。
 *
 * <p>這些地方大多在上游的檔案裡，跟著上游更新時很容易漏掉一行，平常又看不出來。所以直接讀編譯好的類別，確認那一行還在，而且在第一個
 * 改狀態的動作之前。
 */
class StackRoomSitesTest {

    private static final String LOOKUP = "ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup";

    /** 依照出現的順序列出一個方法做了什麼：呼叫寫成「類別.方法」，寫入欄位寫成「類別=欄位」。同名的方法各自列出。 */
    private static List<List<String>> calls(final String type, final String method) throws IOException {
        final List<List<String>> found = new ArrayList<>();
        new ClassReader(type).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(final int access, final String name, final String descriptor, final String signature, final String[] thrown) {
                if (!name.equals(method)) {
                    return null;
                }
                final List<String> calls = new ArrayList<>();
                found.add(calls);
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(final int opcode, final String owner, final String name, final String descriptor, final boolean isInterface) {
                        calls.add(owner.substring(owner.lastIndexOf('/') + 1) + '.' + name);
                    }

                    @Override
                    public void visitFieldInsn(final int opcode, final String owner, final String name, final String descriptor) {
                        if (opcode == Opcodes.PUTFIELD) {
                            calls.add(owner.substring(owner.lastIndexOf('/') + 1) + '=' + name);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return found;
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
        // 類別, 方法, 確認, 第一個改狀態的動作
        LOOKUP + ", addEntity, AreaLock.makeRoomForEntity, ActionHold.beforeAction",
        LOOKUP + ", addEntity, AreaLock.makeRoomForEntity, ConcurrentChainedInt2ReferenceHashTable.putIfAbsent",
        "net.minecraft.world.entity.Entity, setPosRaw, AreaLock.makeRoomToCross, Entity=position",
        "net.minecraft.world.entity.Entity, setPosRaw, AreaLock.makeRoomToCross, EntityInLevelCallback.onMove",
        "net.minecraft.world.entity.Entity, setRemoved, AreaLock.makeRoomToRemove, CraftEventFactory.callEntityRemoveEvent",
        "net.minecraft.world.entity.Entity, setRemoved, AreaLock.makeRoomToRemove, EntityInLevelCallback.onRemove",
        "net.minecraft.world.entity.Entity, teleportAsync, AreaLock.makeRoomToMove, Entity.preChangeDimension",
        "net.minecraft.world.entity.Entity, portalToAsync, AreaLock.makeRoomToMove, Entity.detachPassengers",
        "net.minecraft.server.level.ServerPlayer, respawn, AreaLock.makeRoomToMove, RegionizedWorldData.removeConnection",
        "net.minecraft.server.level.ServerPlayer, lightcone$respawnAt, AreaLock.makeRoomToMove, RegionizedWorldData.removeConnection",
        "net.minecraft.world.entity.Mob, convertTo, AreaLock.makeRoomForSeveral, ServerLevel.addFreshEntity",
        "net.minecraft.world.entity.monster.cubemob.AbstractCubeMob, remove, AreaLock.makeRoomForSeveral, Level.addFreshEntity",
        "net.minecraft.world.entity.vehicle.minecart.AbstractMinecartContainer, remove, AreaLock.makeRoomForSeveral, Containers.dropContents",
        "net.minecraft.world.entity.vehicle.boat.AbstractChestBoat, remove, AreaLock.makeRoomForSeveral, Containers.dropContents",
        "net.minecraft.world.level.ServerLevelAccessor, addFreshEntityWithPassengers, AreaLock.makeRoomForSeveral, Stream.forEach",
        "net.minecraft.world.level.chunk.LevelChunk, setBlockState, AreaLock.makeRoomForBlock, LevelChunkSection.setBlockState",
        "net.minecraft.world.level.chunk.LevelChunk, setBlockState, AreaLock.makeRoomForBlock, IdleChunks.beforeChange",
        "net.minecraft.server.level.ThreadedLevelLightEngine, queueTaskForSection, AreaLock.beginChecked, ChunkHolderManager.addTicketAtLevel",
        "net.minecraft.server.level.ThreadedLevelLightEngine, queueTaskForSection, AreaLock.endChecked, StarLightInterface$ServerLightQueue$ServerChunkTasks.queueOrRunTask",
        "net.minecraft.server.level.ChunkMap$TrackedEntity, removePlayer, AreaLock.makeRoomToTrack, Set.remove",
        "net.minecraft.server.level.ChunkMap$TrackedEntity, updatePlayer, AreaLock.makeRoomToTrack, Set.add",
        "io.papermc.paper.threadedregions.RegionizedTaskQueue$PrioritisedQueue, executeTask, AreaLock.makeRoom, ArrayDeque.pollFirst",
        "io.papermc.paper.threadedregions.RegionizedTaskQueue$PrioritisedQueue$ChunkBasedPriorityTask, queue, AreaLock.makeRoom, RegionizedTaskQueue$WorldRegionTaskData.incrementReference",
        "ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ThreadedTicketLevelPropagator, performUpdates, AreaLock.makeRoom, ThreadedTicketLevelPropagator$UpdateQueue.acquireNextOrWait",
        "ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler, scheduleTickingState, AreaLock.makeRoomToLoad, ChunkHolderManager.addTicketAtLevel",
        "ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler, scheduleChunkLoad, AreaLock.makeRoomToLoad, ChunkHolderManager.addTicketAtLevel",
        "ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler, syncLoadNonFull, AreaLock.makeRoomToLoad, ChunkHolderManager.addTicketAtLevel",
        "lightcone.plugin.RegionAccess, acquire, StackRoom.ensure, RegionReferences.add",
        "lightcone.plugin.PluginGate, lock, StackRoom.ensure, PluginGate$Mutex.lock",
        "lightcone.plugin.PluginCalls, begin, StackRoom.ensure, PluginGate.enterExclusive",
        "lightcone.plugin.SharedInventories, enter, StackRoom.ensure, SharedInventories$Lock.acquire",
    })
    void 改狀態之前先確認(final String type, final String method, final String check, final String change) throws IOException {
        int changing = 0;
        for (final List<String> calls : calls(type, method)) {
            final int first = calls.indexOf(change);
            if (first < 0) {
                continue; // 同名但只是轉交
            }
            ++changing;
            final int checked = calls.indexOf(check);
            assertTrue(checked >= 0, () -> method + " 沒有先確認堆疊：" + calls);
            assertTrue(checked < first, () -> method + " 改到一半才確認堆疊：" + calls);
        }
        assertFalse(changing == 0, "找不到 " + change + "，這裡的程式改寫過，要重新確認位置");
    }
}
