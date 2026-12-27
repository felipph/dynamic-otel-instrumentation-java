package com.otel.dynamic.config;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * Tests for configuration file watching, debounce and clean shutdown.
 */
public class ConfigurationWatcherTest {

    private File tempConfigFile;
    private ConfigurationWatcher watcher;

    @Before
    public void setUp() throws IOException {
        tempConfigFile = File.createTempFile("instrumentation-watch", ".json");
        tempConfigFile.deleteOnExit();
        writeFile("{\"instrumentations\":[]}");
    }

    @After
    public void tearDown() {
        if (watcher != null) {
            watcher.stop();
        }
        if (tempConfigFile != null && tempConfigFile.exists()) {
            tempConfigFile.delete();
        }
    }

    @Test
    public void testFileEditTriggersDebouncedCallbackAndStopPreventsFurtherReloads() throws Exception {
        final CountDownLatch firstReload = new CountDownLatch(1);
        final AtomicInteger reloadCount = new AtomicInteger();

        watcher = new ConfigurationWatcher(
                tempConfigFile.getAbsolutePath(),
                new Runnable() {
                    @Override
                    public void run() {
                        reloadCount.incrementAndGet();
                        firstReload.countDown();
                    }
                },
                150L,
                100L);

        watcher.start();
        assertTrue(watcher.isRunning());

        writeFile("{\"instrumentations\":[{\"className\":\"com.example.Service\",\"methodName\":\"process\"}]}");

        assertTrue("callback should fire within 2 seconds after a real file edit",
                firstReload.await(2, TimeUnit.SECONDS));
        assertTrue(reloadCount.get() >= 1);

        watcher.stop();
        assertFalse(watcher.isRunning());

        int countAfterStop = reloadCount.get();
        writeFile("{\"instrumentations\":[{\"className\":\"com.example.Other\",\"methodName\":\"run\"}]}");
        Thread.sleep(600L);
        assertEquals("edits after stop() must not trigger the callback",
                countAfterStop, reloadCount.get());
    }

    private void writeFile(String content) throws IOException {
        try (FileWriter writer = new FileWriter(tempConfigFile)) {
            writer.write(content);
        }
    }
}
