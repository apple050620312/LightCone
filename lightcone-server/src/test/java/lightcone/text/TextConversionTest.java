package lightcone.text;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import lightcone.config.LightConeConfig;
import io.papermc.paper.adventure.AdventureComponent;
import io.papermc.paper.adventure.WrapperAwareSerializer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import com.mojang.serialization.JavaOps;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TextConversionTest {

    private static final int ROUNDS = 20_000;
    private static final String[] TEXTS = {"", " ", "\n", "a", "殭屍", "Lv.12 ❤ 20/20", "§a舊色碼", "%s", "#ff5555", "{\"text\":\"x\"}", "[]"};

    @TempDir
    static Path dir;

    private static WrapperAwareSerializer serializer;

    @BeforeAll
    static void start() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        serializer = new WrapperAwareSerializer(() -> RegistryAccess.EMPTY.createSerializationContext(JavaOps.INSTANCE));
        use(false);
    }

    @AfterAll
    static void restore() {
        LightConeConfig.load(dir.resolve("defaults.yml"));
    }

    private static void use(final boolean direct) throws Exception {
        LightConeConfig.load(Files.writeString(dir.resolve("lightcone.yml"), "performance:\n  text-conversion: " + direct + "\n"));
    }

    // ───── Adventure → 原版 ─────

    @Test
    void 隨機產生的外掛文字直接對應的結果和原本的轉換完全相同() {
        final Random random = new Random(20261227L);
        for (int i = 0; i < ROUNDS; ++i) {
            final Component text = adventure(random, 3);
            same(serializer.serialize(text), TextConversion.toVanilla(text), text);
        }
    }

    @Test
    void 有其他內容時交給原本的轉換() {
        final Component other = Component.keybind("key.jump");
        for (final Component text : List.of(
            other,
            Component.text("a", Style.style().clickEvent(ClickEvent.runCommand("/x")).build()),
            Component.text("a", Style.style().hoverEvent(HoverEvent.showText(Component.text("b"))).build()),
            Component.translatable("a", Component.text("b")),
            Component.text("a").append(Component.text("b").append(other)),
            Component.score("a", "b"),
            Component.selector("@p"),
            Component.text("a", Style.style().font(Key.key("", "x")).build()),
            nested(500)
        )) {
            assertNull(TextConversion.toVanilla(text), text::toString);
        }
    }

    private static Component nested(final int depth) {
        Component text = Component.text("a");
        for (int i = 0; i < depth; ++i) {
            text = Component.text("b").append(text);
        }
        return text;
    }

    private static MutableComponent nestedVanilla(final int depth) {
        MutableComponent text = net.minecraft.network.chat.Component.literal("a");
        for (int i = 0; i < depth; ++i) {
            text = net.minecraft.network.chat.Component.literal("b").append(text);
        }
        return text;
    }

    @Test
    void 疊了很多層仍然直接對應() {
        final Component text = nested(60);
        same(serializer.serialize(text), TextConversion.toVanilla(text), text);
        final MutableComponent vanilla = nestedVanilla(60);
        same(serializer.deserialize(vanilla), TextConversion.toAdventure(vanilla));
    }

    // ───── 原版 → Adventure ─────

    @Test
    void 隨機產生的原版文字直接對應的結果和原本的轉換完全相同() {
        final Random random = new Random(827L);
        for (int i = 0; i < ROUNDS; ++i) {
            final MutableComponent text = vanilla(random, 3);
            final Component direct = TextConversion.toAdventure(text);
            assertNotNull(direct, text::toString);
            same(serializer.deserialize(text), direct);
        }
    }

    @Test
    void 原版文字裡有其他內容時交給原本的轉換() {
        final var literal = net.minecraft.network.chat.Component.literal("a");
        for (final net.minecraft.network.chat.Component text : List.of(
            net.minecraft.network.chat.Component.keybind("key.jump"),
            net.minecraft.network.chat.Component.translatable("a", "b"),
            new AdventureComponent(Component.text("a")),
            literal.copy().append(new AdventureComponent(Component.text("b"))),
            literal.copy().withStyle(style -> style.withClickEvent(new net.minecraft.network.chat.ClickEvent.RunCommand("/x"))),
            literal.copy().withStyle(style -> style.withHoverEvent(new net.minecraft.network.chat.HoverEvent.ShowText(literal))),
            literal.copy().withStyle(style -> style.withFont(new FontDescription.Resource(Identifier.fromNamespaceAndPath("", "x")))),
            nestedVanilla(500)
        )) {
            assertNull(TextConversion.toAdventure(text), text::toString);
        }
    }

    // ───── 經過平常的入口 ─────

    @Test
    void 打開之後外掛文字之間的比較結果不變() throws Exception {
        final Random random = new Random(3L);
        final List<Component> texts = new ArrayList<>();
        for (int i = 0; i < 60; ++i) {
            texts.add(adventure(random, 1));
        }
        texts.add(Component.text("a", NamedTextColor.RED));
        texts.add(Component.text("a", TextColor.fromHexString("#ff5555")));
        texts.add(Component.text("a", NamedTextColor.RED).append(Component.text(" ")));
        final List<Boolean> before = compareAll(texts);
        use(true);
        try {
            assertEquals(before, compareAll(texts));
            assertEquals(asVanilla(texts.get(60)), asVanilla(texts.get(61)));
            assertNotEquals(asVanilla(texts.get(60)), asVanilla(texts.get(62)));
        } finally {
            use(false);
        }
    }

    private static List<Boolean> compareAll(final List<Component> texts) {
        final List<Boolean> results = new ArrayList<>();
        for (final Component a : texts) {
            for (final Component b : texts) {
                results.add(asVanilla(a).equals(asVanilla(b)));
            }
        }
        return results;
    }

    private static net.minecraft.network.chat.Component asVanilla(final Component text) {
        return serializer.serialize(text);
    }

    // ───── 逐項比對 ─────

    private static void same(final net.minecraft.network.chat.Component expected, final net.minecraft.network.chat.Component actual, final Object source) {
        assertNotNull(actual, source::toString);
        assertEquals(expected, actual);
        assertEquals(expected.toString(), actual.toString());
        assertSame(expected.getClass(), actual.getClass());
        assertSame(expected.getContents().getClass(), actual.getContents().getClass());
        assertSame(expected.getSiblings().getClass(), actual.getSiblings().getClass(), source::toString); // 能不能再加東西
        assertEquals(expected.getStyle().isEmpty(), actual.getStyle().isEmpty());
        assertEquals(String.valueOf(expected.getStyle().getColor()), String.valueOf(actual.getStyle().getColor()));
        for (int i = 0; i < expected.getSiblings().size(); ++i) {
            same(expected.getSiblings().get(i), actual.getSiblings().get(i), source);
        }
    }

    private static void same(final Component expected, final Component actual) {
        assertEquals(expected, actual);
        assertEquals(expected.toString(), actual.toString());
        assertSame(expected.getClass(), actual.getClass());
        assertEquals(expected.color(), actual.color());
        assertTrue(expected.color() == null || expected.color().getClass() == actual.color().getClass());
        for (int i = 0; i < expected.children().size(); ++i) {
            same(expected.children().get(i), actual.children().get(i));
        }
    }

    // ───── 隨機內容 ─────

    private static Component adventure(final Random random, final int depth) {
        final Style.Builder style = Style.style();
        if (random.nextInt(3) != 0) {
            for (final TextDecoration decoration : TextDecoration.values()) {
                if (random.nextInt(4) == 0) {
                    style.decoration(decoration, random.nextBoolean());
                }
            }
            switch (random.nextInt(5)) {
                case 0 -> style.color(named(random));
                case 1 -> style.color(TextColor.color(random.nextInt(0x1000000)));
                case 2 -> style.color(TextColor.fromHexString(named(random).asHexString()));
                case 3 -> style.color(TextColor.color(named(random).value()));
                default -> { }
            }
            if (random.nextInt(6) == 0) style.insertion(text(random));
            if (random.nextInt(6) == 0) style.font(Key.key("a_b", "c/d.e-f"));
            if (random.nextInt(6) == 0) style.shadowColor(ShadowColor.shadowColor(random.nextInt()));
        }
        final Component made = switch (random.nextInt(5)) {
            case 0 -> Component.translatable("entity.minecraft.zombie");
            case 1 -> Component.translatable(text(random), text(random));
            default -> Component.text(text(random));
        };
        final List<Component> children = new ArrayList<>();
        for (int i = depth == 0 ? 0 : random.nextInt(4); i > 0; --i) {
            children.add(adventure(random, depth - 1));
        }
        return made.style(style.build()).children(children);
    }

    private static MutableComponent vanilla(final Random random, final int depth) {
        final MutableComponent made = switch (random.nextInt(5)) {
            case 0 -> net.minecraft.network.chat.Component.translatable("entity.minecraft.zombie");
            case 1 -> net.minecraft.network.chat.Component.translatableWithFallback(text(random), text(random));
            default -> net.minecraft.network.chat.Component.literal(text(random));
        };
        net.minecraft.network.chat.Style style = net.minecraft.network.chat.Style.EMPTY;
        if (random.nextInt(3) != 0) {
            final Boolean[] flags = {null, null, true, false};
            style = style.withBold(flags[random.nextInt(4)]).withItalic(flags[random.nextInt(4)]).withUnderlined(flags[random.nextInt(4)])
                .withStrikethrough(flags[random.nextInt(4)]).withObfuscated(flags[random.nextInt(4)]);
            style = switch (random.nextInt(4)) {
                case 0 -> style.withColor(net.minecraft.network.chat.TextColor.parseColor(NamedTextColor.NAMES.keyOrThrow(named(random))).getOrThrow());
                case 1 -> style.withColor(random.nextInt(0x1000000));
                case 2 -> style.withColor(named(random).value());
                default -> style;
            };
            if (random.nextInt(6) == 0) style = style.withInsertion(text(random));
            if (random.nextInt(6) == 0) style = style.withFont(new FontDescription.Resource(Identifier.fromNamespaceAndPath("a_b", "c/d.e-f")));
            if (random.nextInt(6) == 0) style = style.withShadowColor(random.nextInt());
        }
        made.setStyle(style);
        for (int i = depth == 0 ? 0 : random.nextInt(4); i > 0; --i) {
            made.append(vanilla(random, depth - 1));
        }
        return made;
    }

    private static NamedTextColor named(final Random random) {
        final List<NamedTextColor> all = List.copyOf(NamedTextColor.NAMES.values());
        return all.get(random.nextInt(all.size()));
    }

    private static String text(final Random random) {
        return random.nextInt(4) == 0 ? Integer.toString(random.nextInt(), 36) : TEXTS[random.nextInt(TEXTS.length)];
    }
}
