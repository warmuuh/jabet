package com.github.warmuuh.jabet.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.support.AbstractRunStoreTest;
import com.github.warmuuh.jabet.support.MutableClock;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class InMemoryRunStoreTest extends AbstractRunStoreTest {

  @Override
  protected RunStore createStore() {
    return new InMemoryRunStore();
  }

  @Test
  void measuresLeasesWithItsOwnClock() {
    // given
    MutableClock clock = new MutableClock();
    InMemoryRunStore store = new InMemoryRunStore(clock);
    RunId runId = RunId.random();
    store.create(new StoredRun(runId, new TreeRef("investigation", 1, "0123456789abcdef"), "state", "bb", 0, RunStatus.ACTIVE),
        "pod-a", Duration.ofSeconds(30));

    // when
    boolean beforeExpiry = store.tryAcquire(runId, "pod-b", Duration.ofSeconds(30));
    clock.advance(Duration.ofSeconds(31));
    boolean afterExpiry = store.tryAcquire(runId, "pod-b", Duration.ofSeconds(30));

    // then
    assertThat(beforeExpiry).isFalse();
    assertThat(afterExpiry).isTrue();
  }
}
