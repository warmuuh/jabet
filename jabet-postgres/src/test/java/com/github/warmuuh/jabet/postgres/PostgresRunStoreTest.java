package com.github.warmuuh.jabet.postgres;

import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.support.AbstractRunStoreTest;

class PostgresRunStoreTest extends AbstractRunStoreTest {

  @Override
  protected RunStore createStore() {
    return new PostgresRunStore(PostgresTestDatabase.dataSource());
  }
}
