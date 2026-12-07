package com.github.warmuuh.jabet.spi;

/** Held and waiting slots of a semaphore over all its keys, see {@link RunStore#countPermits}. */
public record PermitCount(long held, long waiting) {}
