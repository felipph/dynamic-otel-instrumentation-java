package com.otel.dynamic.config;

import com.otel.dynamic.util.Logger;

import java.io.File;

/**
 * Monitors the instrumentation configuration file for changes.
 *
 * Uses lightweight polling of {@link File#lastModified()} and {@link File#length()}
 * so reloads are detected promptly on macOS, where the default {@code WatchService}
 * can delay events by several seconds. Debouncing avoids multiple reload triggers
 * from a single file edit.
 *
 * HIST-02: Watchdog & Retransformation - File monitoring component
 */
public class ConfigurationWatcher implements Runnable {

    public static final long DEFAULT_DEBOUNCE_MS = 500L;
    public static final long DEFAULT_POLL_INTERVAL_MS = 1000L;

    private final String configFilePath;
    private final Runnable reloadAction;
    private final long debounceMs;
    private final long pollIntervalMs;

    private volatile boolean running = false;
    private volatile Thread watchThread;

    private long lastObservedModified = Long.MIN_VALUE;
    private long lastObservedLength = Long.MIN_VALUE;
    private long lastChangeDetectedAt = 0L;
    private boolean pendingReload = false;

    /**
     * Create a watcher that reloads through the given action.
     * Debounce defaults to 500ms and the poll interval defaults to 1000ms.
     *
     * @param configFilePath full path to the configuration file
     * @param reloadAction   callback invoked after a debounced file change
     */
    public ConfigurationWatcher(String configFilePath, Runnable reloadAction) {
        this(configFilePath, reloadAction, DEFAULT_DEBOUNCE_MS, DEFAULT_POLL_INTERVAL_MS);
    }

    /**
     * Create a watcher with a custom debounce delay and the default poll interval.
     *
     * @param configFilePath full path to the configuration file
     * @param reloadAction   callback invoked after a debounced file change
     * @param debounceMs     quiet period after the last detected change before reloading
     */
    public ConfigurationWatcher(String configFilePath, Runnable reloadAction, long debounceMs) {
        this(configFilePath, reloadAction, debounceMs, DEFAULT_POLL_INTERVAL_MS);
    }

    /**
     * Create a watcher with custom debounce and poll intervals.
     * Tests can pass a short {@code pollIntervalMs} (for example 100ms) so callbacks
     * fire well under two seconds.
     *
     * @param configFilePath full path to the configuration file
     * @param reloadAction   callback invoked after a debounced file change
     * @param debounceMs     quiet period after the last detected change before reloading
     * @param pollIntervalMs how often the file metadata is inspected
     */
    public ConfigurationWatcher(String configFilePath, Runnable reloadAction, long debounceMs, long pollIntervalMs) {
        this.configFilePath = configFilePath;
        this.reloadAction = reloadAction;
        this.debounceMs = debounceMs > 0 ? debounceMs : DEFAULT_DEBOUNCE_MS;
        this.pollIntervalMs = pollIntervalMs > 0 ? pollIntervalMs : DEFAULT_POLL_INTERVAL_MS;
        Logger.info("ConfigurationWatcher initialized for: " + configFilePath
                + " (debounceMs=" + this.debounceMs + ", pollIntervalMs=" + this.pollIntervalMs + ")");
    }

    /**
     * Start watching for configuration file changes
     */
    public synchronized void start() {
        if (running) {
            Logger.warn("ConfigurationWatcher is already running");
            return;
        }

        snapshotFileState();
        pendingReload = false;
        running = true;

        Thread thread = new Thread(this, "ConfigWatcher");
        thread.setDaemon(true);
        watchThread = thread;
        thread.start();

        Logger.info("ConfigurationWatcher started");
    }

    /**
     * Stop watching for configuration file changes. Safe to call from any thread.
     */
    public synchronized void stop() {
        running = false;

        Thread thread = watchThread;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(Math.max(2000L, pollIntervalMs + debounceMs + 500L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            watchThread = null;
        }

        pendingReload = false;
        Logger.info("ConfigurationWatcher stopped");
    }

    @Override
    public void run() {
        Logger.info("ConfigurationWatcher thread started, monitoring: " + configFilePath);

        try {
            while (running) {
                try {
                    pollOnce();
                } catch (Exception e) {
                    Logger.error("Unexpected error while polling configuration file", e);
                }

                try {
                    Thread.sleep(pollIntervalMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            Logger.info("ConfigurationWatcher thread exiting");
        }
    }

    private void snapshotFileState() {
        File file = new File(configFilePath);
        if (file.exists() && file.isFile()) {
            lastObservedModified = file.lastModified();
            lastObservedLength = file.length();
        } else {
            lastObservedModified = -1L;
            lastObservedLength = -1L;
        }
    }

    private void pollOnce() {
        if (!running) {
            return;
        }

        File file = new File(configFilePath);
        long modified;
        long length;
        if (file.exists() && file.isFile()) {
            modified = file.lastModified();
            length = file.length();
        } else {
            modified = -1L;
            length = -1L;
        }

        if (modified != lastObservedModified || length != lastObservedLength) {
            lastObservedModified = modified;
            lastObservedLength = length;
            lastChangeDetectedAt = System.currentTimeMillis();
            pendingReload = true;
            Logger.debug("Configuration file metadata changed: " + configFilePath);
        }

        if (pendingReload && running
                && (System.currentTimeMillis() - lastChangeDetectedAt) >= debounceMs) {
            pendingReload = false;
            if (!running) {
                return;
            }
            Logger.info("Configuration file changed, triggering reload");
            notifyReload();
        }
    }

    private void notifyReload() {
        if (!running || reloadAction == null) {
            return;
        }
        try {
            reloadAction.run();
        } catch (Exception e) {
            Logger.error("Error notifying configuration reload action", e);
        }
    }

    /**
     * Check if the watcher is currently running
     */
    public boolean isRunning() {
        return running;
    }
}
