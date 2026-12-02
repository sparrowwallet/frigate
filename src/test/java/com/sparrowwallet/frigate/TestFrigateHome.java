package com.sparrowwallet.frigate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * A Frigate home directory shared by every test that opens an index. The index extracts the scanning extension under the home directory and
 * caches its path for the life of the JVM, so the directory must outlive any one test class.
 */
public final class TestFrigateHome {
    private static Path home;

    private TestFrigateHome() {
    }

    public static synchronized Path get() {
        if(home == null) {
            try {
                home = Files.createTempDirectory("frigate-test-home");
            } catch(IOException e) {
                throw new UncheckedIOException(e);
            }
            Runtime.getRuntime().addShutdownHook(new Thread(TestFrigateHome::delete));
        }
        return home;
    }

    private static void delete() {
        try(Stream<Path> paths = Files.walk(home)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch(IOException e) {
            //left in the temporary directory
        }
    }
}
