package com.sparrowwallet.frigate.io;

import com.sparrowwallet.frigate.ConfigurationException;
import com.sparrowwallet.frigate.Frigate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

public class ConfigLoadTest {
    private static final String CONFIG = """
            [server]
            tcp = ""
            ssl = "ssl://0.0.0.0:50002"

            [limits]
            maxConnections = 7
            """;

    @TempDir
    Path home;

    private String previousHome;

    @BeforeEach
    public void setUp() {
        previousHome = System.getProperty(Frigate.APP_HOME_PROPERTY);
        System.setProperty(Frigate.APP_HOME_PROPERTY, home.toString());
        Config.setInstance(null);
    }

    @AfterEach
    public void tearDown() {
        Config.setInstance(null);
        if(previousHome == null) {
            System.clearProperty(Frigate.APP_HOME_PROPERTY);
        } else {
            System.setProperty(Frigate.APP_HOME_PROPERTY, previousHome);
        }
    }

    private Config load(String toml) throws Exception {
        Files.writeString(new File(Storage.getFrigateDir(), "config.toml").toPath(), toml);
        return Config.get();
    }

    private String loadError(String toml) {
        ConfigurationException e = assertThrows(ConfigurationException.class, () -> load(toml));
        assertTrue(e.getMessage().startsWith("Cannot read " + new File(Storage.getFrigateDir(), "config.toml").getAbsolutePath() + ": "), e.getMessage());
        return e.getMessage();
    }

    @Test
    public void validConfigIsLoaded() throws Exception {
        Config config = load(CONFIG);
        assertNull(config.getServer().getTcpServer());
        assertEquals(7, config.getLimits().getMaxConnections());
    }

    @Test
    public void enumSettingsAreReadInAnyCase() throws Exception {
        Config config = load(CONFIG + "\n[core]\nauthType = \"userpass\"\n\n[scan]\ncomputeBackend = \"gpu\"\n");
        assertEquals(CoreAuthType.USERPASS, config.getCore().getAuthTypeEnum());
        assertEquals(ComputeBackend.GPU, config.getScan().getComputeBackendEnum());
    }

    @Test
    public void emptyConfigUsesDefaults() throws Exception {
        assertEquals(Config.LimitsConfig.DEFAULT_MAX_CONNECTIONS, load("").getLimits().getMaxConnections());
    }

    @Test
    public void configThatCannotBeReadIsAnErrorRatherThanDefaults() {
        assertTrue(loadError(CONFIG + "bannerFile = \"unclosed\n").contains("(line 7, column"), "syntax error");
        assertTrue(loadError(CONFIG.replace("maxConnections = 7", "maxConnections = \"seven\"")).endsWith("(setting limits.maxConnections)"), "wrong type");
        assertTrue(loadError(CONFIG.replace("[server]", "[server]\nhost = 5")).contains("'host' under [server] must be a string"), "invalid value");
        assertTrue(loadError(CONFIG + "\n[scan]\ncomputeBackend = \"GPUU\"\n").contains("computeBackend must be one of AUTO, GPU, CPU (got: GPUU)"), "unknown backend");
        //nothing was loaded, so a later attempt reads the file again
        assertThrows(ConfigurationException.class, Config::get);
    }
}
