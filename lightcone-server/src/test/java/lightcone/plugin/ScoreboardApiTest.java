package lightcone.plugin;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import lightcone.config.LightConeConfig;
import lightcone.config.TestRegistries;
import net.minecraft.world.scores.Scoreboard;
import org.bukkit.craftbukkit.scoreboard.CraftScoreboard;
import org.bukkit.craftbukkit.scoreboard.CraftScoreboardManager;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ScoreboardApiTest {

    @TempDir
    private Path dir;

    @BeforeAll
    static void bootstrap() {
        TestRegistries.prepare();
    }

    @AfterEach
    void restoreDefaults() {
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
    }

    private static CraftScoreboard board() throws ReflectiveOperationException {
        final Constructor<CraftScoreboard> constructor = CraftScoreboard.class.getDeclaredConstructor(Scoreboard.class);
        constructor.setAccessible(true);
        return constructor.newInstance(new Scoreboard());
    }

    @Test
    void 預設可以建立隊伍() throws ReflectiveOperationException {
        final CraftScoreboard board = board();
        board.registerNewTeam("red");
        assertNotNull(board.getTeam("red"));
        assertDoesNotThrow(() -> board.clearSlot(DisplaySlot.SIDEBAR));
    }

    /** Folia 在這五個方法的第一行就丟出例外，參數寫錯時也一樣。 */
    @Test
    void 關閉時丟出和Folia相同的例外() throws ReflectiveOperationException, IOException {
        LightConeConfig.load(Files.writeString(this.dir.resolve("lightcone.yml"), "plugins:\n  scoreboard-api: false\n"));
        final CraftScoreboard board = board();
        final CraftScoreboardManager manager = new CraftScoreboardManager(null, new Scoreboard());
        assertThrows(UnsupportedOperationException.class, () -> board.registerNewObjective(null, (Criteria)null, (net.kyori.adventure.text.Component)null, null));
        assertThrows(UnsupportedOperationException.class, () -> board.registerNewTeam(null));
        assertThrows(UnsupportedOperationException.class, () -> board.clearSlot(null));
        assertThrows(UnsupportedOperationException.class, manager::getNewScoreboard);
        assertThrows(UnsupportedOperationException.class, () -> manager.setPlayerBoard(null, null));
        assertEquals(0, board.getObjectives().size());
        assertEquals(0, board.getTeams().size());
    }
}
