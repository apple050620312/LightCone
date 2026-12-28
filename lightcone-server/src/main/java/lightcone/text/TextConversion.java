package lightcone.text;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minecraft.network.chat.ComponentContents;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.PlainTextContents;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

/**
 * 外掛使用的 Adventure 文字和原版文字互相轉換。純文字、沒有參數的翻譯文字，加上顏色、粗體這類樣式時直接對應，不必先編碼成通用的格式
 * 再解讀一次。有其他內容（點擊與滑鼠停留的動作、翻譯的參數、按鍵、計分板等）時兩個方法都回傳 {@code null}，呼叫者照原本的做法轉換。
 */
public final class TextConversion {

    private static final int MAX_RGB = 0xFFFFFF;
    /** 疊得更深時照原本的做法轉換：原本會因為太深而失敗的文字，要在外掛呼叫時就失敗，不可以拖到送給玩家的時候。 */
    private static final int MAX_DEPTH = 100;
    private static final Map<NamedTextColor, net.minecraft.network.chat.TextColor> NAMED = new IdentityHashMap<>();

    static {
        for (final Map.Entry<String, NamedTextColor> entry : NamedTextColor.NAMES.keyToValue().entrySet()) {
            NAMED.put(entry.getValue(), net.minecraft.network.chat.TextColor.parseColor(entry.getKey()).getOrThrow());
        }
    }

    private TextConversion() {}

    /** @return 和編碼後再解讀的結果相同，包括哪些清單不能修改；不能直接對應時是 {@code null} */
    public static @Nullable MutableComponent toVanilla(final Component component) {
        return toVanilla(component, 0);
    }

    private static @Nullable MutableComponent toVanilla(final Component component, final int depth) {
        if (depth > MAX_DEPTH) {
            return null;
        }
        final List<Component> children = component.children();
        final Style style = component.style();
        final ComponentContents contents;
        if (component instanceof final TextComponent text) {
            contents = PlainTextContents.create(text.content());
            if (children.isEmpty() && style.isEmpty()) {
                return MutableComponent.create(contents);
            }
        } else if (component instanceof final TranslatableComponent translatable && translatable.arguments().isEmpty()) {
            contents = new TranslatableContents(translatable.key(), translatable.fallback(), TranslatableContents.NO_ARGS);
        } else {
            return null;
        }
        final net.minecraft.network.chat.Style converted = toVanilla(style);
        if (converted == null) {
            return null;
        }
        if (children.isEmpty()) {
            return MutableComponent.lightcone$of(contents, List.of(), converted);
        }
        final List<net.minecraft.network.chat.Component> siblings = new ArrayList<>(children.size());
        for (final Component child : children) {
            final MutableComponent sibling = toVanilla(child, depth + 1);
            if (sibling == null) {
                return null;
            }
            siblings.add(sibling);
        }
        return MutableComponent.lightcone$of(contents, List.copyOf(siblings), converted);
    }

    /** @return 和編碼後再解讀的結果相同；不能直接對應時是 {@code null} */
    public static @Nullable Component toAdventure(final net.minecraft.network.chat.Component component) {
        return toAdventure(component, 0);
    }

    private static @Nullable Component toAdventure(final net.minecraft.network.chat.Component component, final int depth) {
        if (depth > MAX_DEPTH || !(component instanceof MutableComponent)) {
            return null; // 太深，或是外掛放進來的 Adventure 文字
        }
        final Component converted = switch (component.getContents()) {
            case final PlainTextContents text -> Component.text(text.text());
            case final TranslatableContents translatable when translatable.getArgs().length == 0 -> translatable.getFallback() == null
                ? Component.translatable(translatable.getKey()) : Component.translatable(translatable.getKey(), translatable.getFallback());
            default -> null;
        };
        if (converted == null) {
            return null;
        }
        final List<net.minecraft.network.chat.Component> siblings = component.getSiblings();
        if (siblings.isEmpty() && component.getStyle().isEmpty()) {
            return converted;
        }
        final Style style = toAdventure(component.getStyle());
        if (style == null) {
            return null;
        }
        if (siblings.isEmpty()) {
            return converted.style(style);
        }
        final List<Component> children = new ArrayList<>(siblings.size());
        for (final net.minecraft.network.chat.Component sibling : siblings) {
            final Component child = toAdventure(sibling, depth + 1);
            if (child == null) {
                return null;
            }
            children.add(child);
        }
        return converted.style(style).children(children);
    }

    private static net.minecraft.network.chat.@Nullable Style toVanilla(final Style style) {
        if (style.isEmpty()) {
            return net.minecraft.network.chat.Style.EMPTY;
        }
        final TextColor color = style.color();
        if (style.clickEvent() != null || style.hoverEvent() != null || color != null && (color.value() & ~MAX_RGB) != 0) {
            return null;
        }
        final ShadowColor shadow = style.shadowColor();
        final Key font = style.font();
        if (font != null && font.namespace().isEmpty()) {
            return null; // 原本的轉換會改成 minecraft
        }
        return net.minecraft.network.chat.Style.lightcone$of(
            color == null ? null : toVanilla(color),
            shadow == null ? null : shadow.value(),
            flag(style, TextDecoration.BOLD),
            flag(style, TextDecoration.ITALIC),
            flag(style, TextDecoration.UNDERLINED),
            flag(style, TextDecoration.STRIKETHROUGH),
            flag(style, TextDecoration.OBFUSCATED),
            style.insertion(),
            font == null ? null : new FontDescription.Resource(Identifier.fromNamespaceAndPath(font.namespace(), font.value()))
        );
    }

    private static net.minecraft.network.chat.TextColor toVanilla(final TextColor color) {
        final net.minecraft.network.chat.TextColor named = color instanceof final NamedTextColor name ? NAMED.get(name) : null;
        return named != null ? named : net.minecraft.network.chat.TextColor.fromRgb(color.value());
    }

    private static @Nullable Boolean flag(final Style style, final TextDecoration decoration) {
        return switch (style.decoration(decoration)) {
            case TRUE -> Boolean.TRUE;
            case FALSE -> Boolean.FALSE;
            case NOT_SET -> null;
        };
    }

    private static @Nullable Style toAdventure(final net.minecraft.network.chat.Style style) {
        if (style.isEmpty()) {
            return Style.empty();
        }
        if (style.getClickEvent() != null || style.getHoverEvent() != null || style.font != null && !(style.font instanceof FontDescription.Resource)) {
            return null;
        }
        final Style.Builder builder = Style.style();
        if (style.getColor() != null) {
            builder.color(TextColor.color(style.getColor().getValue()));
        }
        if (style.getShadowColor() != null) {
            builder.shadowColor(ShadowColor.shadowColor(style.getShadowColor()));
        }
        flag(builder, TextDecoration.BOLD, style.bold);
        flag(builder, TextDecoration.ITALIC, style.italic);
        flag(builder, TextDecoration.UNDERLINED, style.underlined);
        flag(builder, TextDecoration.STRIKETHROUGH, style.strikethrough);
        flag(builder, TextDecoration.OBFUSCATED, style.obfuscated);
        if (style.getInsertion() != null) {
            builder.insertion(style.getInsertion());
        }
        if (style.font instanceof final FontDescription.Resource font) {
            if (font.id().getNamespace().isEmpty()) {
                return null; // 原本的轉換會改成 minecraft
            }
            builder.font(Key.key(font.id().getNamespace(), font.id().getPath()));
        }
        return builder.build();
    }

    private static void flag(final Style.Builder builder, final TextDecoration decoration, final @Nullable Boolean value) {
        if (value != null) {
            builder.decoration(decoration, value.booleanValue());
        }
    }
}
