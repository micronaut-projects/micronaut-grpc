package helloworld;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The calls that {@code CustomInterceptor} saw. A list of a TypeScript module exists once per event loop, this one once.
 */
public final class InterceptedCalls {
    private static final List<String> NAMES = new CopyOnWriteArrayList<>();

    private InterceptedCalls() {
    }

    public static void add(String name) {
        NAMES.add(name);
    }

    public static void clear() {
        NAMES.clear();
    }

    public static String names() {
        return String.join(",", NAMES);
    }
}
