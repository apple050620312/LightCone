package lightcone.world;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class DragonFightTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void 還沒放好的折躍門會一起存檔() {
        final JsonElement saved = JsonParser.parseString("{\"dragon_killed\":true,\"previously_killed\":true,\"lightcone_gateways\":[[-96,75,0],[0,75,-96]]}");
        final JsonElement again = roundTrip(saved);
        assertEquals(2, again.getAsJsonObject().getAsJsonArray("lightcone_gateways").size());
        assertEquals(again, roundTrip(again));
    }

    @Test
    void 沒有等待中的折躍門時存檔內容和原版相同() {
        final JsonElement again = roundTrip(JsonParser.parseString("{\"dragon_killed\":true,\"previously_killed\":true}"));
        assertFalse(again.getAsJsonObject().has("lightcone_gateways"));
        assertFalse(again.getAsJsonObject().has("lightcone_finishing"));
    }

    private static JsonElement roundTrip(final JsonElement saved) {
        return EnderDragonFight.CODEC.encodeStart(JsonOps.INSTANCE, EnderDragonFight.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow()).getOrThrow();
    }
}
