package com.anlandnext.awl.plugin;

/**
 * Protocol statuses of Activity features. The Activity router answers no_impl and error_runtime,
 * the forwarding layer error_not_ready, error_invalid_param and error_timeout; plugins define their
 * own from CUSTOM on. Whatever a plugin answers travels unchanged.
 */
public final class Status {
    public static final int SUCCESS=0, NO_IMPL=1, BUSY=2, ERROR_GENERIC=3, ERROR_RUNTIME=4, ERROR_NOT_READY=5,
        ERROR_INVALID_PARAM=6, ERROR_TIMEOUT=7;
    /** First status plugins may define for themselves. */
    public static final int CUSTOM=8;
    private Status(){}
    /** A status a handler answers with: it travels unchanged and no shorter id is tried. */
    public static final class Failure extends Exception {
        public final int status;
        public Failure(int status){super("status "+status);this.status=status;}
    }
}
