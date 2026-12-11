package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.exceptions.TooManyAttemptsException;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Locale;

/**
 * Slows down password guessing and signup or refresh floods. Failed logins are counted per username and client
 * address together, and per address, over a window; past either limit that address is refused until the window
 * ends. Failures from anywhere against one username only slow its sign ins down, so nobody can lock someone else
 * out from another address.
 */
@Service
public class LoginAttemptService {
    static final int MAX_PER_USERNAME_AND_ADDRESS = 5;
    // A classroom often shares one address, so the address limit is generous
    static final int MAX_PER_ADDRESS = 50;
    static final int SLOW_AFTER_PER_USERNAME = 20;
    static final Duration SLOW_DOWN = Duration.ofSeconds(2);
    static final Duration WINDOW = Duration.ofMinutes(15);

    private final AttemptCounter counter;

    public LoginAttemptService(AttemptCounter counter) {
        this.counter = counter;
    }

    /** Refuses an address that failed too often; otherwise how long to wait before checking the password. */
    public Duration checkAllowed(String username, String address) {
        if (counter.count(pairKey(username, address)) >= MAX_PER_USERNAME_AND_ADDRESS
                || counter.count(addressKey(address)) >= MAX_PER_ADDRESS) {
            throw new TooManyAttemptsException("Too many failed logins, try again in " + WINDOW.toMinutes() + " minutes");
        }
        return counter.count(userKey(username)) >= SLOW_AFTER_PER_USERNAME ? SLOW_DOWN : Duration.ZERO;
    }

    public void recordFailure(String username, String address) {
        counter.increment(pairKey(username, address), WINDOW);
        counter.increment(addressKey(address), WINDOW);
        counter.increment(userKey(username), WINDOW);
    }

    public void recordSuccess(String username, String address) {
        counter.reset(pairKey(username, address));
        counter.reset(userKey(username));
    }

    /** Counts every call, successful or not, and refuses once an address passes the limit for an action. */
    public void throttle(String action, String address, int limit, Duration window) {
        if (counter.increment("rate:" + action + ":" + address, window) > limit) {
            throw new TooManyAttemptsException("Too many requests, try again later");
        }
    }

    private static String name(String username) {
        return username == null ? "" : username.toLowerCase(Locale.ROOT);
    }

    private static String userKey(String username) {
        return "user:" + name(username);
    }

    private static String pairKey(String username, String address) {
        return "user-addr:" + name(username) + "|" + address;
    }

    private static String addressKey(String address) {
        return "addr:" + address;
    }
}
