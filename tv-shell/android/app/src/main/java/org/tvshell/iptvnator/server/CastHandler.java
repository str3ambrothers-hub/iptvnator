package org.tvshell.iptvnator.server;

/** Answers the page's {@code /api/cast/...} calls. Only the phone build has one; the TV build has none. */
public interface CastHandler {
    /** @return the JSON answer body for {@code /api/cast/<action>}; never throws. */
    String handle(String action, String body);
}
