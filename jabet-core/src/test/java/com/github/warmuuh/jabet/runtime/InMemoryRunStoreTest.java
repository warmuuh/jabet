package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.support.AbstractRunStoreTest;

class InMemoryRunStoreTest extends AbstractRunStoreTest {

  @Override
  protected RunStore createStore() {
    return new InMemoryRunStore();
  }
}
