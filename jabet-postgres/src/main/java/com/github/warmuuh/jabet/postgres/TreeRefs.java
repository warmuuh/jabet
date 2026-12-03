package com.github.warmuuh.jabet.postgres;

import com.github.warmuuh.jabet.core.TreeRef;
import java.sql.Array;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collection;

/**
 * Tree refs as two parallel arrays, for matching {@code (tree_name, tree_fingerprint)} with
 * {@code in (select * from unnest(?::text[], ?::text[]))}. Pass the same collection to both, so
 * the order matches.
 */
final class TreeRefs {

  private TreeRefs() {
  }

  static Array names(Connection connection, Collection<TreeRef> trees) throws SQLException {
    return connection.createArrayOf("text", trees.stream().map(TreeRef::name).toArray());
  }

  static Array fingerprints(Connection connection, Collection<TreeRef> trees) throws SQLException {
    return connection.createArrayOf("text", trees.stream().map(TreeRef::fingerprint).toArray());
  }
}
