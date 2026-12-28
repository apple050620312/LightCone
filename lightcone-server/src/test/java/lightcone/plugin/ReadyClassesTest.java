package lightcone.plugin;

import java.util.List;
import java.util.Set;
import lightcone.config.TestGlobals;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.bukkit.craftbukkit.block.CraftBlockStates;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReadyClassesTest {

    @BeforeAll
    static void prepare() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        TestGlobals.prepare();
    }

    @Test
    void 找得到自己的類別與所有事件() throws Exception {
        final Set<String> found = ReadyClasses.find();
        for (final String name : List.of(
            "lightcone.region.RemoteKills", "lightcone.plugin.PluginGate$Slot", "org.bukkit.event.block.BlockGrowEvent",
            "com.destroystokyo.paper.event.server.ServerExceptionEvent", "io.papermc.paper.event.entity.EntityMoveEvent",
            "io.canvasmc.canvas.event.PlayerSaveEvent", "io.papermc.paper.threadedregions.scheduler.ScheduledTask$CancelledState"
        )) {
            assertTrue(found.contains(name), name);
        }
        assertTrue(found.size() > 800, () -> "只找到 " + found.size());
    }

    /** 提早初始化失敗的話，原本等到要用時才初始化、不會失敗的類別也會壞掉。 */
    @Test
    void 每一個都能提早初始化() throws Exception {
        assertEquals(List.of(), ReadyClasses.find().stream().filter(name -> !ReadyClasses.initialize(name)).toList());
        for (final Class<?> type : List.of(CraftBlockData.class, CraftBlockStates.class, CraftItemStack.class)) {
            assertTrue(ReadyClasses.initialize(type.getName()), type.getName());
        }
    }

    @Test
    void 找不到的類別不會讓啟動失敗() {
        assertFalse(ReadyClasses.initialize("lightcone.plugin.Missing"));
    }
}
