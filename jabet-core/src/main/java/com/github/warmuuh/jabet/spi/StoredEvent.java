package com.github.warmuuh.jabet.spi;

/** An event signalled to a run that the run has not consumed yet; {@code event} is encoded. */
public record StoredEvent(long id, String event) {
}
