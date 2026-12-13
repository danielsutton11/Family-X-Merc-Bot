package com.familyx.mercbot.torn;

/**
 * An error returned by the Torn API, or a transport failure (code -1).
 * Codes: https://www.torn.com/api.html (Errors section).
 */
public class TornApiException extends Exception {

    /** Incorrect key. */
    public static final int INCORRECT_KEY = 2;
    /** Too many requests on this key. */
    public static final int TOO_MANY_REQUESTS = 5;
    /** The key owner isn't allowed this faction data. */
    public static final int NOT_ALLOWED = 7;
    /** Key owner is in federal jail: the key can't be used for now. */
    public static final int OWNER_IN_JAIL = 10;
    /** Torn couldn't read the key from its database (transient). */
    public static final int KEY_READ_ERROR = 12;
    /** Key disabled because the owner has been inactive. */
    public static final int KEY_OWNER_INACTIVE = 13;
    /** Key access level too low for this selection. */
    public static final int ACCESS_TOO_LOW = 16;
    /** The key owner has pulled too many records today. */
    public static final int DAILY_LIMIT = 14;
    /** Torn backend error: try again. */
    public static final int BACKEND_ERROR = 17;
    /** Key paused by its owner. */
    public static final int KEY_PAUSED = 18;

    private final int code;

    public TornApiException(int code, String message) {
        super(message);
        this.code = code;
    }

    public int code() {
        return code;
    }

    /** The key itself is unusable and should be marked unhealthy. */
    public boolean keyIsDead() {
        return code == INCORRECT_KEY || code == KEY_OWNER_INACTIVE || code == KEY_PAUSED;
    }

    /** This key can't be used for a while (jail, daily limit), but isn't broken: use another. */
    public boolean keyResting() {
        return code == OWNER_IN_JAIL || code == DAILY_LIMIT;
    }

    /** A passing Torn glitch: worth trying again. */
    public boolean transientError() {
        return code == KEY_READ_ERROR || code == BACKEND_ERROR;
    }

    /** The key works but can't see faction data. */
    public boolean lacksFactionAccess() {
        return code == ACCESS_TOO_LOW || code == NOT_ALLOWED;
    }
}
