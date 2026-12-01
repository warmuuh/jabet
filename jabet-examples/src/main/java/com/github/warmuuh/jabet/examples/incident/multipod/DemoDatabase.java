package com.github.warmuuh.jabet.examples.incident.multipod;

import com.github.warmuuh.jabet.postgres.JabetPostgresSchema;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The database the pods share: a Postgres container (needs Docker) with the jabet schema. */
public final class DemoDatabase implements AutoCloseable {

  private final PostgreSQLContainer container = new PostgreSQLContainer("postgres:17-alpine");
  private final DataSource dataSource;

  public DemoDatabase() {
    container.start();
    PGSimpleDataSource pg = new PGSimpleDataSource();
    pg.setUrl(container.getJdbcUrl());
    pg.setUser(container.getUsername());
    pg.setPassword(container.getPassword());
    JabetPostgresSchema.createIfMissing(pg);
    this.dataSource = pg;
  }

  public DataSource dataSource() {
    return dataSource;
  }

  @Override
  public void close() {
    container.stop();
  }
}
