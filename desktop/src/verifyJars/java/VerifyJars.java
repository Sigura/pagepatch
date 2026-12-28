import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

// Java, not Kotlin: the Compose compiler plugin runs on every Kotlin source set of this module and fails without the
// Compose runtime, which this check must not have on its classpath.
//
// ProGuard can write bytecode that only fails when a class is first linked, which in the app is the first time a
// screen opens. Class.forName(..., false, ...) loads without static initialisers; getDeclaredMethods() then makes
// the JVM link, and so verify, the class.
public final class VerifyJars {
    public static void main(String[] args) throws IOException, ClassNotFoundException {
        URL[] urls = new URL[args.length];
        for (int i = 0; i < args.length; i++) urls[i] = new File(args[i]).toURI().toURL();
        URLClassLoader loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
        List<String> broken = new ArrayList<>();
        List<String> unlinked = new ArrayList<>();
        int checked = 0;
        for (String path : args) {
            String jar = new File(path).getName();
            try (JarFile j = new JarFile(path)) {
                for (Enumeration<JarEntry> e = j.entries(); e.hasMoreElements(); ) {
                    String name = e.nextElement().getName();
                    if (!name.endsWith(".class") || name.startsWith("META-INF/") || name.endsWith("module-info.class") || name.endsWith("package-info.class")) continue;
                    String cls = name.substring(0, name.length() - ".class".length()).replace('/', '.');
                    try {
                        Class.forName(cls, false, loader).getDeclaredMethods();
                        checked++;
                    } catch (VerifyError | ClassFormatError err) {
                        broken.add(cls + " (" + jar + "): " + err);
                    } catch (LinkageError err) {
                        // Optional dependencies a library never loads on Linux (other platforms' natives, unused integrations).
                        unlinked.add(cls + ": " + err);
                    }
                }
            }
        }
        System.out.println("Verified " + checked + " classes in " + args.length + " jars; " + unlinked.size() + " reference classes that aren't packaged.");
        unlinked.stream().limit(5).forEach(s -> System.out.println("  " + s));
        if (!broken.isEmpty()) {
            System.err.println(broken.size() + " classes fail verification:");
            broken.forEach(s -> System.err.println("  " + s));
            System.exit(1);
        }
    }
}
