package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import java.time.Instant;

/**
 * A semaphore node of a run that holds or waits for a slot, see {@link PermitStatus}.
 *
 * @param since when it took the slot, or when it started to wait (store time)
 */
public record PermitHolder(RunId runId, NodeId nodeId, Instant since) {}
