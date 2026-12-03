package com.github.warmuuh.jabet.spi;

import java.time.Duration;

/**
 * Open tasks of one tree version in a distributed executor, see {@link TaskExecutor#queueStats}.
 *
 * @param pending tasks waiting for a worker
 * @param running tasks claimed by a worker
 * @param oldestPending how long the oldest pending task waits already; {@link Duration#ZERO} if none
 */
public record TaskQueueStats(long pending, long running, Duration oldestPending) {}
