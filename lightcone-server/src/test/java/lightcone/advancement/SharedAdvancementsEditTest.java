package lightcone.advancement;

import static org.junit.jupiter.api.Assertions.*;
import java.lang.reflect.Field;
import java.util.*;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.*;
import org.junit.jupiter.api.*;

/** 外掛在同一張表裡換掉進度時，之後登入的玩家要用新的。 */
class SharedAdvancementsEditTest {
    @Test
    void 同一張表換掉同樣數量的進度() throws Exception {
        SharedConstants.tryDetectVersion(); Bootstrap.bootStrap();
        final Field u = sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); u.setAccessible(true);
        final ServerAdvancementManager manager = (ServerAdvancementManager) ((sun.misc.Unsafe) u.get(null)).allocateInstance(ServerAdvancementManager.class);
        final Identifier id = Identifier.parse("test:a");
        final Map<Identifier, AdvancementHolder> map = new LinkedHashMap<>();
        map.put(id, holder(id, "old"));
        final Field f = ServerAdvancementManager.class.getDeclaredField("advancements"); f.setAccessible(true); f.set(manager, map);
        assertTrue(criteria(manager).contains("old"));
        map.remove(id); map.put(id, holder(id, "new"));
        assertTrue(criteria(manager).contains("new"));
    }
    static String criteria(ServerAdvancementManager m) {
        final List<String> out = new ArrayList<>();
        SharedAdvancements.of(m).listeners(Map.of()).values().forEach(x -> x.keySet().forEach(k -> out.add(k.toString())));
        return out.toString();
    }
    static AdvancementHolder holder(Identifier id, String criterion) {
        final var trigger = net.minecraft.advancements.triggers.CriteriaTriggers.IMPOSSIBLE;
        return new AdvancementHolder(id, new Advancement(Optional.empty(), Optional.empty(), AdvancementRewards.EMPTY,
            Map.of(criterion, trigger.createCriterion(new net.minecraft.advancements.triggers.ImpossibleTrigger.TriggerInstance())),
            AdvancementRequirements.allOf(List.of(criterion)), false));
    }
}
