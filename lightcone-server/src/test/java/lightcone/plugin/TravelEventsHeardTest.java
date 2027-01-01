package lightcone.plugin;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import io.papermc.paper.plugin.configuration.PluginMeta;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import lightcone.config.LightConeConfig;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sun.misc.Unsafe;

/** 玩家在同一個世界裡傳送到別的區域時，排隊的外掛不會收到離開與加入世界的事件；標示支援的外掛和在 Folia 上一樣收得到。 */
class TravelEventsHeardTest {

    private static Unsafe unsafe;

    @TempDir
    private Path dir;
    private boolean active;
    private ServerPlayer player;
    private List<Event> events;
    private RegisteredListener queued;
    private RegisteredListener supported;

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        unsafe = (Unsafe)field.get(null);
    }

    private static Field field(final String name) throws Exception {
        final Field field = PluginTiers.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> queuedNames() throws Exception {
        return (Set<String>)field("QUEUED").get(null);
    }

    private static RegisteredListener listener(final String name) {
        final PluginMeta meta = new PluginDescriptionFile(name, "1", "example.Main");
        final Plugin plugin = (Plugin)Proxy.newProxyInstance(TravelEventsHeardTest.class.getClassLoader(), new Class<?>[] {Plugin.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "getName" -> name;
                case "getPluginMeta", "getDescription" -> meta;
                default -> null;
            });
        return new RegisteredListener(new Listener() {}, (listener, event) -> {}, EventPriority.NORMAL, plugin, false);
    }

    @BeforeEach
    void start() throws Exception {
        this.active = field("active").getBoolean(null);
        field("active").setBoolean(null, true);
        queuedNames().add("TravelQueued");
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
        this.queued = listener("TravelQueued");
        this.supported = listener("TravelNative");
        this.player = (ServerPlayer)unsafe.allocateInstance(ServerPlayer.class);
        final CraftPlayer bukkit = (CraftPlayer)unsafe.allocateInstance(CraftPlayer.class);
        unsafe.putObject(bukkit, unsafe.objectFieldOffset(CraftEntity.class.getDeclaredField("entity")), this.player);
        this.events = List.of(new EntityAddToWorldEvent(bukkit, null), new EntityRemoveFromWorldEvent(bukkit, null));
    }

    @AfterEach
    void stop() throws Exception {
        AsyncReads.travel(this.player, false);
        queuedNames().remove("TravelQueued");
        field("active").setBoolean(null, this.active);
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
    }

    @Test
    void onlyPluginsThatSupportRegionsHearTheTeleport() {
        final RegisteredListener[] all = {this.queued, this.supported};
        for (final Event event : this.events) {
            AsyncReads.travel(this.player, false);
            assertSame(all, TickEvents.select(event, all)); // 真的加入或離開世界
            AsyncReads.travel(this.player, true);
            assertArrayEquals(new RegisteredListener[] {this.supported}, TickEvents.select(event, all));
        }
    }

    @Test
    void everyoneHearsItWhenTurnedOff() throws Exception {
        LightConeConfig.load(Files.writeString(this.dir.resolve("off.yml"), "plugins:\n  paper-teleports: false\n"));
        AsyncReads.travel(this.player, true);
        final RegisteredListener[] all = {this.queued, this.supported};
        for (final Event event : this.events) {
            assertSame(all, TickEvents.select(event, all));
        }
    }
}
