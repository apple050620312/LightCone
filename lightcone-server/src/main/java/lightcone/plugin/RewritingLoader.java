package lightcone.plugin;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLStreamHandlerFactory;
import java.util.Set;
import org.bukkit.plugin.java.PluginClassLoader;

/**
 * 排隊的外掛的函式庫也要改寫，否則同一條執行緒在外掛與函式庫眼中會是不同的物件。伺服器替外掛下載的函式庫，和外掛自己用
 * {@link URLClassLoader} 載入的 jar 都用這個載入器。不需要改寫的類別由原本的方法處理。
 */
public class RewritingLoader extends URLClassLoader {

    static {
        ClassLoader.registerAsParallelCapable();
    }

    /** 改寫後的類別會用到的。 */
    private static final Set<String> OWN = Set.of(MainThread.class.getName(), MainThreadLocal.class.getName(),
        MainThreadLocal.Inheritable.class.getName(), PluginWaits.class.getName(), PaperView.class.getName(), RewritingLoader.class.getName());

    private final LibraryClasses classes;
    /** 標示支援的外掛的函式庫，只換掉停下來等待的呼叫。 */
    private final boolean waits;

    public RewritingLoader(final URL[] urls) {
        super(urls);
        this.classes = new LibraryClasses(PaperView::rewrite);
        this.waits = false;
    }

    public RewritingLoader(final URL[] urls, final ClassLoader parent) {
        this(urls, parent, false);
    }

    RewritingLoader(final URL[] urls, final ClassLoader parent, final boolean waits) {
        super(urls, parent);
        this.classes = new LibraryClasses(waits ? WaitCalls::rewrite : PaperView::rewrite);
        this.waits = waits;
    }

    public RewritingLoader(final URL[] urls, final ClassLoader parent, final URLStreamHandlerFactory factory) {
        super(urls, parent, factory);
        this.classes = new LibraryClasses(PaperView::rewrite);
        this.waits = false;
    }

    public RewritingLoader(final String name, final URL[] urls, final ClassLoader parent) {
        super(name, urls, parent);
        this.classes = new LibraryClasses(PaperView::rewrite);
        this.waits = false;
    }

    public RewritingLoader(final String name, final URL[] urls, final ClassLoader parent, final URLStreamHandlerFactory factory) {
        super(name, urls, parent, factory);
        this.classes = new LibraryClasses(PaperView::rewrite);
        this.waits = false;
    }

    /** 取代 {@link URLClassLoader#newInstance(URL[])}。 */
    public static URLClassLoader newInstance(final URL[] urls) {
        return new RewritingLoader(urls);
    }

    /** 取代 {@link URLClassLoader#newInstance(URL[], ClassLoader)}。 */
    public static URLClassLoader newInstance(final URL[] urls, final ClassLoader parent) {
        return new RewritingLoader(urls, parent);
    }

    @Override
    protected Class<?> findClass(final String name) throws ClassNotFoundException {
        if (this.waits && !PluginWaits.isUsed()) {
            return super.findClass(name);
        }
        if (OWN.contains(name)) {
            return Class.forName(name, false, RewritingLoader.class.getClassLoader()); // 上層不是伺服器時，改寫後的類別也要找得到
        }
        final String path = name.replace('.', '/').concat(".class");
        final URL url = this.findResource(path);
        if (url == null) {
            return super.findClass(name);
        }
        final PluginClassLoader.AddedClass library = this.classes.find(name, url);
        if (library == null) {
            return super.findClass(name);
        }
        final int dot = name.lastIndexOf('.');
        if (dot != -1 && this.getDefinedPackage(name.substring(0, dot)) == null) {
            final String owner = name.substring(0, dot);
            try {
                if (library.manifest() == null) {
                    this.definePackage(owner, null, null, null, null, null, null, null);
                } else {
                    this.definePackage(owner, library.manifest(), library.source().getLocation());
                }
            } catch (final IllegalArgumentException e) {
                // 別的執行緒剛好先定義了
            }
        }
        return this.defineClass(name, library.bytecode(), 0, library.bytecode().length, library.source());
    }

    @Override
    public void close() throws IOException {
        try (this.classes) {
            super.close();
        }
    }
}
