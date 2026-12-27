package lightcone.event;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 有人監聽時要看成有人聽；取消與改值由處理函式自己決定，跳過條件不能把它們吃掉。 */
class HeardEventsTest {

    private final Plugin plugin = plugin();

    @AfterEach
    void clear() {
        PlayerMoveEvent.getHandlerList().unregisterAll();
        BlockPhysicsEvent.getHandlerList().unregisterAll();
    }

    @Test
    void aRegisteredListenerIsHeardAndCanCancelOrChangeTheValue() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        PlayerMoveEvent.getHandlerList().register(new RegisteredListener(new Listener() {}, (listener, event) -> {
            calls.incrementAndGet();
            final PlayerMoveEvent move = (PlayerMoveEvent) event;
            move.setCancelled(true);
            move.getTo().setX(move.getTo().getX() + 1.0D);
        }, EventPriority.NORMAL, this.plugin, false));

        assertTrue(EntityEvents.playerMoveHeard());
        final PlayerMoveEvent event = new PlayerMoveEvent(null, new org.bukkit.Location(null, 0.0D, 64.0D, 0.0D), new org.bukkit.Location(null, 0.2D, 64.0D, 0.0D));
        for (final RegisteredListener registered : PlayerMoveEvent.getHandlerList().getRegisteredListeners()) {
            registered.callEvent(event);
        }
        assertEquals(1, calls.get());
        assertTrue(event.isCancelled());
        assertEquals(1.2D, event.getTo().getX());
    }

    @Test
    void physicsListenerLoadedLaterIsHeardImmediately() {
        assertFalse(BlockEvents.physicsHeard());
        BlockPhysicsEvent.getHandlerList().register(new RegisteredListener(new Listener() {}, (listener, event) -> {}, EventPriority.NORMAL, this.plugin, false));
        assertTrue(BlockEvents.physicsHeard());
        assertEquals(1, BlockPhysicsEvent.getHandlerList().getRegisteredListeners().length);
    }

    private static Plugin plugin() {
        return (Plugin) Proxy.newProxyInstance(HeardEventsTest.class.getClassLoader(), new Class<?>[] {Plugin.class}, (proxy, method, args) ->
            switch (method.getName()) {
                case "isEnabled" -> true;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> method.getReturnType() == boolean.class ? false : null;
            });
    }
}
