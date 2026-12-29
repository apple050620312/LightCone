package lightcone.compat;

import java.lang.reflect.Method;

/**
 * 看一個類別有沒有自己寫某個方法。最佳化略過的步驟如果是可以覆寫的方法，要先確認它沒有被換成別的做法：有的外掛會產生自己的
 * 方塊、方塊狀態或實體類別。
 */
public final class OwnMethods {

    private OwnMethods() {}

    /** 從這個類別往上找到 {@code base} 為止，有沒有哪一層自己寫了這個方法。讀不到時當成有。 */
    public static boolean has(final Class<?> type, final Class<?> base, final String name) {
        return has(type, base, name, false);
    }

    /** 和 {@link #has(Class, Class, String)} 相同，但只看遊戲本身以外的類別。 */
    public static boolean hasOutsideGame(final Class<?> type, final Class<?> base, final String name) {
        return has(type, base, name, true);
    }

    private static boolean has(final Class<?> type, final Class<?> base, final String name, final boolean onlyPlugins) {
        try {
            for (Class<?> at = type; at != null && at != base; at = at.getSuperclass()) {
                if (onlyPlugins && at.getName().startsWith("net.minecraft.")) {
                    continue;
                }
                for (final Method method : at.getDeclaredMethods()) {
                    if (method.getName().equals(name)) {
                        return true;
                    }
                }
            }
            return false;
        } catch (final LinkageError | RuntimeException ex) {
            return true;
        }
    }
}
