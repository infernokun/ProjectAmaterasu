package com.infernokun.amaterasu.services.accounts;

/** A copy started or resumed; its players' logins are brought in line with what is stored. */
public record CopyStartedEvent(String trackerId) {
}
