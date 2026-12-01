package com.github.warmuuh.jabet.postgres;

import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** One Postgres container for all tests of this module, with the jabet schema. */
final class PostgresTestDatabase {

  private static final PostgreSQLContainer CONTAINER = new PostgreSQLContainer("postgres:17-alpine");
  private static DataSource dataSource;

  private PostgresTestDatabase() {
  }

  static synchronized DataSource dataSource() {
    if (dataSource == null) {
      CONTAINER.start();
      PGSimpleDataSource pg = new PGSimpleDataSource();
      pg.setUrl(CONTAINER.getJdbcUrl());
      pg.setUser(CONTAINER.getUsername());
      pg.setPassword(CONTAINER.getPassword());
      JabetPostgresSchema.createIfMissing(pg);
      dataSource = pg;
    }
    return dataSource;
  }
}
