package lightcone.config;

import io.papermc.paper.configuration.GlobalConfiguration;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/** 單元測試沒有載入 {@code paper-global.yml}；先放一份預設值，讀它的類別才不會失敗。 */
public final class TestGlobals {

    private TestGlobals() {}

    public static synchronized void prepare() throws ReflectiveOperationException {
        if (GlobalConfiguration.get() != null) {
            return;
        }
        final Constructor<GlobalConfiguration> constructor = GlobalConfiguration.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        final GlobalConfiguration configuration = constructor.newInstance();
        configuration.misc = configuration.new Misc();
        configuration.packetLimiter = configuration.new PacketLimiter();
        final Method set = GlobalConfiguration.class.getDeclaredMethod("set", GlobalConfiguration.class);
        set.setAccessible(true);
        set.invoke(null, configuration);
    }
}
