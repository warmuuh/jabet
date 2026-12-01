package com.github.warmuuh.jabet.postgres;

import com.github.warmuuh.jabet.exception.JabetException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;

/** Creates the jabet tables ({@code schema.sql} next to this class) if they don't exist. */
public final class JabetPostgresSchema {

  private JabetPostgresSchema() {
  }

  public static void createIfMissing(DataSource dataSource) {
    try (Connection connection = dataSource.getConnection();
         Statement statement = connection.createStatement()) {
      statement.execute(sql());
    } catch (SQLException e) {
      throw new JabetException("cannot create jabet schema", e);
    }
  }

  /** The DDL, e.g. to copy into a migration. */
  public static String sql() {
    try (InputStream in = JabetPostgresSchema.class.getResourceAsStream("schema.sql")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new JabetException("cannot read schema.sql", e);
    }
  }
}
