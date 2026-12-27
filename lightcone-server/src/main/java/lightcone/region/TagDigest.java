package lightcone.region;

import com.google.common.hash.HashCode;
import com.google.common.hash.Hashing;
import com.google.common.hash.HashingOutputStream;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Map;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

/** 存檔內容的摘要，用來判斷和上一次寫入硬碟的是否相同，不必留著整份內容。欄位的順序不同時摘要也不同，只會多寫一次。 */
public final class TagDigest {

    private TagDigest() {}

    /** @param ignored 不列入的欄位，只看最外層 */
    public static HashCode of(final CompoundTag tag, final String ignored) {
        if (!tag.contains(ignored)) {
            return of(tag);
        }
        final CompoundTag compared = new CompoundTag(); // 其他執行緒可能正在讀取，不可以改原本的
        for (final Map.Entry<String, Tag> entry : tag.entrySet()) {
            if (!entry.getKey().equals(ignored)) {
                compared.put(entry.getKey(), entry.getValue());
            }
        }
        return of(compared);
    }

    public static HashCode of(final CompoundTag tag) {
        final HashingOutputStream digest = new HashingOutputStream(Hashing.murmur3_128(), OutputStream.nullOutputStream());
        try (final DataOutputStream output = new DataOutputStream(new BufferedOutputStream(digest, 1024))) {
            NbtIo.write(tag, output);
        } catch (final IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return digest.hash();
    }
}
