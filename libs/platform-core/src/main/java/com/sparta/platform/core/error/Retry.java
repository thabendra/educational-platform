package com.sparta.platform.core.error;

/** What a client may do after an error (the catalogue's retry value, CON-03). */
public enum Retry {

    /** Change something first; the same request fails again. */
    NO,

    /** The same request may succeed after a wait (details.retryAfterSec, when given). */
    LATER,

    /** Refresh the access token and repeat the request once. */
    REFRESH
}
