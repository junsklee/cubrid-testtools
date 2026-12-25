package com.navercorp.cubridqa.builder.logging;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.logging.*;

/**
 * Central logging manager that handles request-scoped and system-level logging.
 * Provides structured logging with automatic organization by request ID.
 */
public class RequestLogManager {
    private static RequestLogManager instance;
    private final LogConfig config;
    private final Logger systemLogger;
    // Request loggers with an open file, keyed "<requestId>.<component>". Strong references keep
    // java.util.logging from collecting a logger (and leaking its handler) while it is attached.
    private final Map<String, Logger> requestLoggers = new HashMap<>();
    private final Map<String, Path> attachedLogPaths = new HashMap<>();
    
    private RequestLogManager(LogConfig config) throws IOException {
        this.config = config;
        this.systemLogger = Logger.getLogger("System");
        initializeDirectories();
        setupSystemLogger();
    }
    
    /**
     * Initialize the RequestLogManager with configuration
     */
    public static synchronized void initialize(LogConfig config) throws IOException {
        if (instance == null) {
            instance = new RequestLogManager(config);
        }
    }
    
    /**
     * Get the singleton instance
     */
    public static RequestLogManager getInstance() {
        if (instance == null) {
            throw new IllegalStateException("RequestLogManager not initialized. Call initialize() first.");
        }
        return instance;
    }
    
    /**
     * Initialize directory structure
     */
    private void initializeDirectories() throws IOException {
        Files.createDirectories(Paths.get(config.getRequestsDir()));
        Files.createDirectories(Paths.get(config.getSystemDir()));
    }
    
    /**
     * Setup system-level logger
     */
    private void setupSystemLogger() throws IOException {
        systemLogger.setUseParentHandlers(false);
        
        // Console handler
        systemLogger.addHandler(BackgroundLog.console(new SimpleFormatter(), consoleLevel()));
    }

    /**
     * Level of the console copies of the logs: INFO, or the builder_tester.console_level system
     * property (the consumer runner keeps the QA consumer's output to warnings).
     */
    private static Level consoleLevel() {
        try {
            return Level.parse(System.getProperty("builder_tester.console_level", "INFO"));
        } catch (IllegalArgumentException e) {
            return Level.INFO;
        }
    }
    
    /**
     * Get a logger for a specific component within a request context.
     * This creates a logger that writes ONLY to request-specific logs. Repeated calls for the same
     * request reuse the attached file handler; {@link #closeRequestLoggers} releases it.
     */
    public synchronized Logger getRequestLogger(String requestId, String component) throws IOException {
        if (!config.isRequestGroupingEnabled()) {
            return systemLogger;
        }

        Path requestDir = getRequestLogDirectory(requestId);
        Path logPath = requestDir.resolve(component + ".log");
        String key = requestId + "." + component;
        Logger logger = Logger.getLogger(key);
        Path attachedPath = attachedLogPaths.get(key);
        if (logPath.equals(attachedPath) && Files.exists(logPath)) {
            return logger;
        }

        Files.createDirectories(requestDir);
        logger.setUseParentHandlers(false);
        // The log was never attached here, or its directory was deleted (cancel): start fresh.
        close(detach(logger));

        // The request's own log (no rotation)
        logger.addHandler(new BackgroundLog(new FileOutputStream(logPath.toFile(), true), new RequestLogFormatter(requestId), Level.ALL));

        // Console handler for debugging
        logger.addHandler(BackgroundLog.console(new RequestLogFormatter(requestId), consoleLevel()));

        logger.setLevel(Level.ALL);
        attachedLogPaths.put(key, logPath);
        requestLoggers.put(key, logger);
        return logger;
    }

    /**
     * Close the files of every component logger of a request (end of request, cancel, finalize).
     * All lines are in them when this returns, unless the disk hangs: then they follow later.
     * A later {@link #getRequestLogger} call reopens the log in append mode.
     */
    public void closeRequestLoggers(String requestId) {
        if (requestId == null) {
            return;
        }
        String prefix = requestId + ".";
        List<Handler> handlers = new ArrayList<>();
        synchronized (this) {
            Iterator<Map.Entry<String, Logger>> it = requestLoggers.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Logger> entry = it.next();
                if (entry.getKey().startsWith(prefix)) {
                    handlers.addAll(detach(entry.getValue()));
                    attachedLogPaths.remove(entry.getKey());
                    it.remove();
                }
            }
        }
        close(handlers);  // without the lock: other requests' tests need it to start
    }

    /** Takes the logger's handlers off it. */
    private static List<Handler> detach(Logger logger) {
        List<Handler> handlers = Arrays.asList(logger.getHandlers());
        for (Handler h : handlers) {
            logger.removeHandler(h);
        }
        return handlers;
    }

    private static void close(List<Handler> handlers) {
        for (Handler h : handlers) {
            h.close();
        }
    }
    
    /**
     * Create a subdirectory for specific log types within a request
     */
    public String createRequestSubdir(String requestId, String subdir) throws IOException {
        Path path = getRequestLogDirectory(requestId).resolve(subdir);
        Files.createDirectories(path);
        return path.toString();
    }
    
    /**
     * Get the system logger
     */
    public Logger getSystemLogger() {
        return systemLogger;
    }
    
    /**
     * Get the requests directory path
     */
    public String getRequestsDir() {
        return config.getRequestsDir();
    }
    
    /**
     * Get the system directory path
     */
    public String getSystemDir() {
        return config.getSystemDir();
    }
    
    /**
     * Get the request log directory path for a specific request ID
     */
    public Path getRequestLogDirectory(String requestId) {
        return RequestIds.resolveUnder(Paths.get(config.getRequestsDir()), requestId);
    }
    
    /**
     * Check if request grouping is enabled
     */
    public boolean isRequestGroupingEnabled() {
        return config.isRequestGroupingEnabled();
    }
    
    /**
     * Custom formatter that includes request ID
     */
    private static class RequestLogFormatter extends Formatter {
        private final String requestId;
        private final SimpleFormatter delegate = new SimpleFormatter();
        
        public RequestLogFormatter(String requestId) {
            this.requestId = requestId;
        }
        
        @Override
        public String format(LogRecord record) {
            String original = delegate.format(record);
            return "[" + requestId + "] " + original;
        }
    }
}
