package lightcone.network;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import lightcone.config.LightConeConfig;
import lightcone.config.TestGlobals;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sun.misc.Unsafe;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 每位玩家登入時檢查兩次人數上限：身分確認之後一次，要進入世界時一次。 */
class PlayerLimitTest {

    private static final int LIMIT = 3;

    @TempDir
    Path dir;
    private PlayerList list;

    @BeforeAll
    static void bootstrap() throws ReflectiveOperationException {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        TestGlobals.prepare(); // Connection 初始化時會讀 misc.max-joins-per-tick
    }

    @BeforeEach
    void create() throws ReflectiveOperationException {
        this.list = allocate(DedicatedPlayerList.class);
        set(PlayerList.class, "connectionsStateLock", this.list, new Object());
        set(PlayerList.class, "usersCountedAgainstLimit", this.list, new ReferenceOpenHashSet<>());
    }

    @AfterEach
    void restore() {
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocate(final Class<T> type) throws ReflectiveOperationException {
        final Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (T)((Unsafe)field.get(null)).allocateInstance(type);
    }

    private static void set(final Class<?> owner, final String name, final Object target, final Object value) throws ReflectiveOperationException {
        final Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Connection connection() throws ReflectiveOperationException {
        return allocate(Connection.class);
    }

    private boolean check(final Connection connection, final Class<? extends PacketListener> phase) throws ReflectiveOperationException {
        set(Connection.class, "packetListener", connection, allocate(phase));
        final Method method = PlayerList.class.getDeclaredMethod("countConnection", Connection.class, int.class);
        method.setAccessible(true);
        return (boolean)method.invoke(this.list, connection, LIMIT);
    }

    /** 身分確認之後的檢查。 */
    private boolean login(final Connection connection) throws ReflectiveOperationException {
        return this.check(connection, ServerLoginPacketListenerImpl.class);
    }

    /** 要進入世界時的檢查，通過就進入。 */
    private boolean enter(final Connection connection) throws ReflectiveOperationException {
        final boolean allowed = this.check(connection, ServerConfigurationPacketListenerImpl.class);
        if (allowed) {
            this.allow(connection);
        }
        return allowed;
    }

    /** 檢查沒有通過，外掛或管理員權限放行。 */
    private void allow(final Connection connection) {
        this.list.lightcone$admit(connection);
    }

    private void leave(final Connection connection) throws ReflectiveOperationException {
        final Field field = PlayerList.class.getDeclaredField("usersCountedAgainstLimit");
        field.setAccessible(true);
        ((ReferenceOpenHashSet<?>)field.get(this.list)).remove(connection);
    }

    @Test
    void 名額可以用到最後一個() throws ReflectiveOperationException {
        for (int i = 0; i < LIMIT; i++) {
            final Connection player = connection();
            assertTrue(this.login(player));
            assertTrue(this.enter(player));
        }
        final Connection late = connection();
        assertFalse(this.login(late));
        assertFalse(this.enter(late));
    }

    @Test
    void 同時登入的人不會互相擋住() throws ReflectiveOperationException {
        final Connection[] players = {connection(), connection(), connection(), connection(), connection()};
        for (final Connection player : players) {
            assertTrue(this.login(player), "還沒有人進入世界，和原版一樣先放行");
        }
        for (int i = 0; i < players.length; i++) {
            assertTrue(this.enter(players[i]) == i < LIMIT, "先進入世界的先得到名額");
        }
    }

    @Test
    void 有人離開就空出名額() throws ReflectiveOperationException {
        final Connection[] players = {connection(), connection(), connection()};
        for (final Connection player : players) {
            assertTrue(this.enter(player));
        }
        final Connection late = connection();
        assertFalse(this.enter(late));
        this.leave(players[1]);
        assertTrue(this.enter(late));
    }

    @Test
    void 被放行的玩家也算在人數裡() throws ReflectiveOperationException {
        final Connection[] players = {connection(), connection(), connection()};
        for (final Connection player : players) {
            assertTrue(this.enter(player));
        }
        final Connection guest = connection();
        assertFalse(this.enter(guest));
        this.allow(guest);
        this.leave(players[0]);
        assertFalse(this.enter(connection()), "還有三個人在線上，和原版一樣是滿的");
        assertTrue(this.enter(players[1]), "已經在裡面的人再檢查一次，不會把自己算進去");
    }

    @Test
    void 通過檢查但還沒進入世界的不占名額() throws ReflectiveOperationException {
        for (int i = 0; i < LIMIT; i++) {
            assertTrue(this.login(connection()));
            assertTrue(this.check(connection(), ServerConfigurationPacketListenerImpl.class), "之後才被外掛擋下的人");
        }
        for (int i = 0; i < LIMIT; i++) {
            assertTrue(this.enter(connection()));
        }
    }

    @Test
    void 回到設定階段就空出名額() throws ReflectiveOperationException {
        final Connection[] players = {connection(), connection(), connection()};
        for (final Connection player : players) {
            assertTrue(this.enter(player));
        }
        this.list.lightcone$release(players[0]);
        assertTrue(this.enter(connection()));
        assertFalse(this.enter(players[0]), "和原版一樣，名額已經被別人用掉");
    }

    @Test
    void 關閉時和上游相同() throws Exception {
        LightConeConfig.load(Files.writeString(this.dir.resolve("lightcone.yml"), "connections:\n  vanilla-player-limit: false\n"));
        final Connection[] players = {connection(), connection(), connection()};
        for (final Connection player : players) {
            assertTrue(this.login(player));
        }
        for (final Connection player : players) {
            assertFalse(this.enter(player), "上游把自己也算進去，三個人全部被擋");
        }
    }
}
