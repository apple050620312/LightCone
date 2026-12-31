package lightcone.entity;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import net.minecraft.nbt.Tag;
import org.bukkit.NamespacedKey;

/**
 * 外掛存在實體、區塊等物件上的資料，同時記得可能有哪些鍵，見 {@link DataKeys}。
 *
 * <p>有些外掛的函式庫用反射拿到這張表，然後直接寫入。所以由表自己記錄，不管從哪裡寫入都不會漏掉。
 */
public class KeyedTags extends HashMap<String, Tag> {

    private static final VarHandle KEYS;

    static {
        try {
            KEYS = MethodHandles.lookup().findVarHandle(KeyedTags.class, "keys", long.class);
        } catch (final ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** 只會加上位元，不會拿掉。 */
    private transient long keys;

    /** 和 {@code get(key.toString())} 相同；一定沒有這個鍵時不建立字串，也不查表。 */
    public static Tag find(final Map<String, Tag> tags, final NamespacedKey key) {
        // 表也可能被外掛整個換掉
        if (tags instanceof KeyedTags keyed && (keyed.keys & DataKeys.bit(key)) == 0) {
            return null;
        }
        return tags.get(key.toString());
    }

    /** 鍵放進表裡之前要先呼叫。外掛可能從好幾條執行緒寫入，漏掉一個位元就會一直讀不到那個鍵，所以不能先讀再寫回去。 */
    final void adding(final long bits) {
        if ((this.keys & bits) != bits) {
            KEYS.getAndBitwiseOr(this, bits);
        }
    }

    private void adding(final String name) {
        if (name != null) {
            this.adding(DataKeys.bit(name));
        }
    }

    final long keys() {
        return this.keys;
    }

    @Override
    public Tag put(final String name, final Tag tag) {
        this.adding(name);
        return super.put(name, tag);
    }

    @Override
    public void putAll(final Map<? extends String, ? extends Tag> tags) {
        if (tags instanceof KeyedTags keyed) {
            this.adding(keyed.keys);
        } else {
            for (final String name : tags.keySet()) {
                this.adding(name);
            }
        }
        super.putAll(tags);
    }

    @Override
    public Tag putIfAbsent(final String name, final Tag tag) {
        this.adding(name);
        return super.putIfAbsent(name, tag);
    }

    @Override
    public Tag computeIfAbsent(final String name, final Function<? super String, ? extends Tag> function) {
        this.adding(name);
        return super.computeIfAbsent(name, function);
    }

    @Override
    public Tag compute(final String name, final BiFunction<? super String, ? super Tag, ? extends Tag> function) {
        this.adding(name);
        return super.compute(name, function);
    }

    @Override
    public Tag merge(final String name, final Tag tag, final BiFunction<? super Tag, ? super Tag, ? extends Tag> function) {
        this.adding(name);
        return super.merge(name, tag, function);
    }
}
