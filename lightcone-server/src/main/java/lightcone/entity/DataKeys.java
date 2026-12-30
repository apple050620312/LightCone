package lightcone.entity;

import java.util.Map;
import net.minecraft.nbt.Tag;
import org.bukkit.NamespacedKey;

/**
 * 外掛存在實體、區塊等物件上的資料「可能有哪些鍵」。每個鍵依雜湊值對應到 64 個位元之一，那個位元是 0 就一定沒有這個鍵，
 * 不必組出完整的名稱，也不必翻整張表。位元只加不減：拿掉一個鍵之後位元還在，只是多查一次表。
 */
public final class DataKeys {

    /** 還沒有任何鍵。 */
    public static final long NONE = 0;
    /** 不知道有哪些鍵，每次都要查表。外掛拿到整張表之後就一直是這樣，因為之後的修改不會通知我們。 */
    public static final long UNKNOWN = -1;

    private static final int[] POWERS = new int[64];

    static {
        int power = 1;
        for (int i = 0; i < POWERS.length; i++) {
            POWERS[i] = power;
            power *= 31;
        }
    }

    private DataKeys() {}

    public static long bit(final String name) {
        return bit(name.hashCode());
    }

    /** @return 和 {@code bit(key.toString())} 相同，但不建立字串 */
    public static long bit(final NamespacedKey key) {
        final String value = key.getKey();
        return bit((key.getNamespace().hashCode() * 31 + ':') * power(value.length()) + value.hashCode());
    }

    public static long bits(final Map<String, Tag> tags) {
        long bits = NONE;
        for (final String name : tags.keySet()) {
            bits |= bit(name);
        }
        return bits;
    }

    private static long bit(final int hash) {
        return 1L << (hash * 0x9E3779B9 >>> 26);
    }

    /** 31 的次方，照 {@link String#hashCode()} 的算法接上後半段時要用。 */
    private static int power(final int length) {
        if (length < POWERS.length) {
            return POWERS[length];
        }
        int power = 1;
        for (int i = 0; i < length; i++) {
            power *= 31;
        }
        return power;
    }
}
