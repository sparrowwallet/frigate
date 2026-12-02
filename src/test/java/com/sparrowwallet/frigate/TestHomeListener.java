package com.sparrowwallet.frigate;

import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

/**
 * Points Frigate's home folder at a temporary one for each test JVM before any test runs, so that no test reads or writes the user's real
 * Frigate home, such as by loading its config.toml. Registered in META-INF/services, so it applies however the tests are run.
 */
public class TestHomeListener implements LauncherSessionListener {
    @Override
    public void launcherSessionOpened(LauncherSession session) {
        System.setProperty(Frigate.APP_HOME_PROPERTY, TestFrigateHome.get().toString());
    }
}
