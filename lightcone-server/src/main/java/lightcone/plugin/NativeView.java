package lightcone.plugin;

import java.io.IOException;
import java.net.URL;
import java.util.Enumeration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.plugin.java.PluginClassLoader;

/**
 * 標示支援的外掛停下來等待時會讓別人先走（{@link PluginWaits}），這時放在外掛和伺服器的類別載入器之間。看到的類別不變，只是讓外掛
 * 執行中加入的函式庫也能改寫。
 */
final class NativeView extends ClassLoader implements PluginClassLoader.AddedClassSource, PluginClassLoader.MissingClassMessage {

    static {
        ClassLoader.registerAsParallelCapable();
    }

    private static final Map<ClassLoader, NativeView> VIEWS = new ConcurrentHashMap<>();

    private final ClassLoader next;

    private NativeView(final ClassLoader next) {
        super("NativeView", next);
        this.next = next;
    }

    static NativeView of(final ClassLoader next) {
        return VIEWS.computeIfAbsent(next, NativeView::new);
    }

    @Override
    public PluginClassLoader.AddedClasses addedClasses() {
        return new LibraryClasses(WaitCalls::rewrite);
    }

    @Override
    public String missingMessage(final String name) {
        return CanvasView.missing(name);
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
        return this.next.loadClass(name);
    }

    @Override
    public URL getResource(final String name) {
        return this.next.getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(final String name) throws IOException {
        return this.next.getResources(name);
    }
}
