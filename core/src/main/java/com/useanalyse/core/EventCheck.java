package com.useanalyse.core;

import com.useanalyse.core.model.CustomEvent;
import com.useanalyse.core.model.IngestEvent;
import com.useanalyse.core.model.StatEvent;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * The ingest API's limits (app/api/v1/ingest/route.ts) for the values other
 * plugins and commands supply. The server silently skips invalid events, so
 * they are dropped here with a warning, on the caller's thread.
 */
final class EventCheck {
    private static final int MAX_NAME = 128;
    private static final int MAX_PLAYER = 64;
    private static final int MAX_PROPS = 100;
    private static final int MAX_PROP_KEY = 128;
    private static final int MAX_PROP_TEXT = 2048;
    private static final int MAX_REMEMBERED = 500;

    private final Logger log;
    /** A plugin may send the same bad value every tick: say it once. */
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    EventCheck(Logger log) {
        this.log = log;
    }

    /** False when the event can't be sent at all. May remove a custom event's bad value or props. */
    boolean accept(IngestEvent event) {
        if (event instanceof StatEvent s) {
            String label = "Stat " + quote(s.statName);
            if (!nameOk(label, s.statName) || !playerOk(label, s.player)) return false;
            if (s.value == null || !Double.isFinite(s.value)) {
                warn(label + " not sent. The value is not a number.");
                return false;
            }
        } else if (event instanceof CustomEvent c) {
            String label = "Event " + quote(c.eventName);
            if (!nameOk(label, c.eventName) || !playerOk(label, c.player)) return false;
            if (c.value != null && !Double.isFinite(c.value)) {
                warn(label + ": value left out. It is not a number.");
                c.value = null;
            }
            if (c.props != null) checkProps(label, c.props);
        }
        return true;
    }

    private void checkProps(String label, Map<String, Object> props) {
        int kept = 0;
        for (Iterator<Map.Entry<String, Object>> it = props.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Object> e = it.next();
            String why = propProblem(e.getKey(), e.getValue());
            if (why == null && kept == MAX_PROPS) why = "Only " + MAX_PROPS + " props are allowed.";
            if (why == null) {
                kept++;
            } else {
                warn(label + ": prop " + quote(e.getKey()) + " not sent. " + why);
                it.remove();
            }
        }
    }

    private static String propProblem(String key, Object v) {
        if (key == null) return "It has no name.";
        if (key.length() > MAX_PROP_KEY) return "The name is over " + MAX_PROP_KEY + " characters.";
        if (v == null || v instanceof Boolean) return null;
        if (v instanceof String s) return s.length() > MAX_PROP_TEXT ? "The text is over " + MAX_PROP_TEXT + " characters." : null;
        if (v instanceof Number n) return Double.isFinite(n.doubleValue()) ? null : "The value is not a number.";
        return "Maps and lists are not allowed.";
    }

    private boolean nameOk(String label, String name) {
        if (name != null && !name.isEmpty() && name.length() <= MAX_NAME) return true;
        warn(label + " not sent. The name must be 1 to " + MAX_NAME + " characters.");
        return false;
    }

    private boolean playerOk(String label, IngestEvent.Player p) {
        if (p != null && fits(p.uuid) && fits(p.name)) return true;
        warn(label + " not sent. The player name and UUID must be 1 to " + MAX_PLAYER + " characters.");
        return false;
    }

    private static boolean fits(String s) {
        return s != null && !s.isEmpty() && s.length() <= MAX_PLAYER;
    }

    /** Short and on one line, so a huge name can't flood the console. */
    private static String quote(String s) {
        if (s == null) return "(no name)";
        String t = s.length() > 40 ? s.substring(0, 40) + "..." : s;
        return '"' + t.replaceAll("\\p{Cntrl}", " ") + '"';
    }

    private void warn(String message) {
        if (warned.size() >= MAX_REMEMBERED) warned.clear();
        if (warned.add(message)) log.warning(message);
    }
}
