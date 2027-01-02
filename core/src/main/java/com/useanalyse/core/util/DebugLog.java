package com.useanalyse.core.util;

import com.useanalyse.core.model.AnalyseConfig;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * The platform's logger plus {@code log-level}. With {@code DEBUG}, FINE
 * messages are passed on as INFO, because server consoles hide FINE and some
 * platform loggers ignore {@link Logger#setLevel}. The API key is removed from
 * every message and stack trace.
 */
public final class DebugLog extends Logger {
    private final Logger target;
    /** Every key used since start: a request with the old key can still fail after a change. */
    private final List<String> keys = new CopyOnWriteArrayList<>();
    private volatile boolean debug;

    public DebugLog(Logger target) {
        super(null, null);
        this.target = target;
    }

    /** Applies the level and key of a (re)loaded config. */
    public void configure(AnalyseConfig cfg) {
        String key = cfg.getApiKey();
        if (key != null && !key.isBlank() && !keys.contains(key)) keys.add(key);
        String level = cfg.getLogLevel();
        debug = level != null && level.trim().equalsIgnoreCase("DEBUG");
    }

    @Override
    public boolean isLoggable(Level level) {
        return level.intValue() >= Level.INFO.intValue()
                ? target.isLoggable(level)
                : debug && level.intValue() >= Level.FINE.intValue();
    }

    @Override
    public void log(LogRecord record) {
        Level level = record.getLevel();
        if (!isLoggable(level)) return;
        boolean detail = level.intValue() < Level.INFO.intValue();
        StringBuilder text = new StringBuilder();
        if (detail) text.append("Debug: ");
        text.append(record.getMessage());
        if (record.getThrown() != null) {
            StringWriter trace = new StringWriter();
            record.getThrown().printStackTrace(new PrintWriter(trace, true));
            text.append(System.lineSeparator()).append(trace);
        }
        target.log(detail ? Level.INFO : level, redact(text.toString()));
    }

    private String redact(String text) {
        for (String key : keys) text = text.replace(key, "[api-key]");
        return text;
    }
}
