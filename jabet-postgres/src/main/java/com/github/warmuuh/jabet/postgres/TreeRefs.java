package com.github.warmuuh.jabet.postgres;

import com.github.warmuuh.jabet.core.TreeRef;
import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;

/**
 * Tree refs in SQL: matched with {@link #MATCH}, which takes the refs as three parallel arrays
 * ({@link #names}, {@link #versions}, {@link #fingerprints}; pass the same collection to all three,
 * so the order matches).
 */
final class TreeRefs {

  static final String MATCH = "(tree_name, tree_version, tree_fingerprint)"
      + " in (select * from unnest(?::text[], ?::int[], ?::text[]))";

  private TreeRefs() {
  }

  static TreeRef read(ResultSet row) throws SQLException {
    return new TreeRef(row.getString("tree_name"), row.getInt("tree_version"), row.getString("tree_fingerprint"));
  }

  static Array names(Connection connection, Collection<TreeRef> trees) throws SQLException {
    return connection.createArrayOf("text", trees.stream().map(TreeRef::name).toArray());
  }

  static Array versions(Connection connection, Collection<TreeRef> trees) throws SQLException {
    return connection.createArrayOf("int4", trees.stream().map(TreeRef::version).toArray());
  }

  static Array fingerprints(Connection connection, Collection<TreeRef> trees) throws SQLException {
    return connection.createArrayOf("text", trees.stream().map(TreeRef::fingerprint).toArray());
  }
}
