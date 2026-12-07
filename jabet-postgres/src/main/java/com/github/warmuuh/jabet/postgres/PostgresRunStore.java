package com.github.warmuuh.jabet.postgres;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.exception.RunConflictException;
import com.github.warmuuh.jabet.spi.LivePod;
import com.github.warmuuh.jabet.spi.ParkedRun;
import com.github.warmuuh.jabet.spi.PermitAcquisition;
import com.github.warmuuh.jabet.spi.PermitCount;
import com.github.warmuuh.jabet.spi.PermitHolder;
import com.github.warmuuh.jabet.spi.PermitStatus;
import com.github.warmuuh.jabet.spi.RunEventListener;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.StoredEvent;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.spi.TaskId;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;

/**
 * {@link RunStore} on the {@code jabet_run} table; the lease is stored on the run row and measured
 * with database time ({@code now()}), like task claims. Events are
 * queued in {@code jabet_run_event}; listeners on all pods are notified of new events, released
 * leases and finished runs via {@code LISTEN/NOTIFY}
 * (the listening connection is opened with the first listener; {@link #close()} it on shutdown).
 * Notifications missed during a reconnect are caught up by the runtime, which rechecks pending
 * events of idle runs from time to time and looks for parked runs that are due.
 *
 * <p>The pod registry lives in {@code jabet_pod} (owner, last heartbeat in database time) and
 * {@code jabet_pod_tree} (its registered trees).
 *
 * <p>Semaphore slots: {@code jabet_permit} has a counter row per {@code (name, key)} with the current
 * limit, which every acquire and release of the key locks; {@code jabet_permit_holder} and
 * {@code jabet_permit_waiter} (FIFO by {@code waiter_id}) reference the run and are deleted with it.
 */
public final class PostgresRunStore implements RunStore {

  private static final String CHANNEL_EVENT = "jabet_run_event";
  private static final String CHANNEL_RELEASED = "jabet_run_released";
  private static final String CHANNEL_FINISHED = "jabet_run_finished";
  private static final Duration LISTEN_POLL = Duration.ofMillis(500);

  private final DataSource dataSource;
  private final Jdbc jdbc;
  private final List<RunEventListener> listeners = new CopyOnWriteArrayList<>();
  private final CountDownLatch listening = new CountDownLatch(1);
  private Thread listenerThread;
  private volatile boolean closed;

  public PostgresRunStore(DataSource dataSource) {
    this.dataSource = dataSource;
    this.jdbc = new Jdbc(dataSource);
  }

  @Override
  public void create(StoredRun run, String owner, Duration lease) {
    jdbc.update("""
        insert into jabet_run (run_id, tree_name, tree_version, tree_fingerprint, state, blackboard,
                               version, status, lease_owner, lease_until)
        values (?, ?, ?, ?, ?, ?, ?, ?, ?, now() + (? * interval '1 millisecond'))""",
        run.runId().id(), run.tree().name(), run.tree().version(), run.tree().fingerprint(), run.state(), run.blackboard(), run.version(),
        run.status().name(), owner, lease.toMillis());
  }

  @Override
  public Optional<StoredRun> load(RunId runId) {
    return jdbc.queryOne("""
        select run_id, tree_name, tree_version, tree_fingerprint, state, blackboard, version, status
          from jabet_run where run_id = ?""",
        row -> new StoredRun(new RunId(row.getString("run_id")), TreeRefs.read(row),
            row.getString("state"), row.getString("blackboard"), row.getLong("version"),
            RunStatus.valueOf(row.getString("status"))),
        runId.id());
  }

  @Override
  public long save(RunId runId, long expectedVersion, String owner, String state, String blackboard,
      RunStatus status, Duration lease, Collection<Long> consumedEventIds) {
    boolean active = status == RunStatus.ACTIVE;
    return jdbc.inTransaction(connection -> {
      int updated = Jdbc.update(connection, """
        update jabet_run
           set state = ?, blackboard = ?, status = ?, version = version + 1,
               lease_owner = ?,
               lease_until = case when ? then now() + (? * interval '1 millisecond') end,
               updated_at = now()
         where run_id = ? and version = ? and lease_owner = ?""",
          state, blackboard, status.name(), active ? owner : null, active, lease.toMillis(),
          runId.id(), expectedVersion, owner);
      if (updated == 0) {
        throw new RunConflictException("run " + runId + " was changed or taken over");
      }
      if (!consumedEventIds.isEmpty()) {
        Jdbc.update(connection, "delete from jabet_run_event where run_id = ? and event_id = any(?)",
            runId.id(), connection.createArrayOf("bigint", consumedEventIds.toArray()));
      }
      if (!active) {
        releaseAllPermits(connection, runId);
        Jdbc.query(connection, "select pg_notify(?, ?)", row -> null, CHANNEL_FINISHED, runId.id());
      }
      return expectedVersion + 1;
    });
  }

  @Override
  public boolean tryAcquire(RunId runId, String owner, Duration lease) {
    return jdbc.update("""
        update jabet_run set lease_owner = ?, lease_until = now() + (? * interval '1 millisecond'),
                             parked = false
         where run_id = ? and status = 'ACTIVE'
           and (lease_owner is null or lease_until is null or lease_until <= now() or lease_owner = ?)""",
        owner, lease.toMillis(), runId.id(), owner) == 1;
  }

  @Override
  public void release(RunId runId, String owner) {
    jdbc.inTransaction(connection -> {
      int released = Jdbc.update(connection, """
          update jabet_run set lease_owner = null, lease_until = null where run_id = ? and lease_owner = ?""",
          runId.id(), owner);
      if (released > 0) {
        Jdbc.query(connection, "select pg_notify(?, ?)", row -> null, CHANNEL_RELEASED, runId.id());
      }
      return null;
    });
  }

  @Override
  public boolean park(RunId runId, String owner, Instant wakeAt, Set<TaskId> waitingTasks) {
    return jdbc.inTransaction(connection -> Jdbc.update(connection, """
        update jabet_run
           set lease_owner = null, lease_until = null, parked = true, wake_at = ?, waiting_tasks = ?
         where run_id = ? and status = 'ACTIVE' and lease_owner = ? and lease_until > now()""",
        Jdbc.timestamp(wakeAt),
        connection.createArrayOf("text", waitingTasks.stream().map(TaskId::id).toArray()),
        runId.id(), owner) == 1);
  }

  @Override
  public List<ParkedRun> findParkedRuns(Collection<TreeRef> trees, int limit) {
    if (trees.isEmpty()) {
      return List.of();
    }
    return jdbc.inTransaction(connection -> Jdbc.query(connection, """
        select run_id, waiting_tasks, due from (
          select run_id, waiting_tasks,
                 coalesce(wake_at <= now(), false)
                   or exists (select 1 from jabet_run_event e where e.run_id = jabet_run.run_id) as due
            from jabet_run
           where status = 'ACTIVE' and parked and """ + TreeRefs.MATCH + """
        ) parked_runs
         where due or cardinality(waiting_tasks) > 0
         order by due desc
         limit ?""",
        row -> new ParkedRun(new RunId(row.getString("run_id")), row.getBoolean("due"),
            Arrays.stream((String[]) row.getArray("waiting_tasks").getArray())
                .map(TaskId::new).collect(Collectors.toSet())),
        TreeRefs.names(connection, trees), TreeRefs.versions(connection, trees),
        TreeRefs.fingerprints(connection, trees), limit));
  }

  @Override
  public List<RunId> findTakeoverCandidates(Collection<TreeRef> trees, int limit) {
    if (trees.isEmpty()) {
      return List.of();
    }
    return jdbc.inTransaction(connection -> Jdbc.query(connection, """
        select run_id from jabet_run
         where status = 'ACTIVE' and not parked
           and (lease_owner is null or lease_until is null or lease_until <= now())
           and """ + TreeRefs.MATCH + """
         order by lease_until nulls first
         limit ?""",
        row -> new RunId(row.getString("run_id")),
        TreeRefs.names(connection, trees), TreeRefs.versions(connection, trees),
        TreeRefs.fingerprints(connection, trees), limit));
  }

  @Override
  public Map<TreeRef, Long> countActiveRuns() {
    Map<TreeRef, Long> counts = new HashMap<>();
    jdbc.query("""
        select tree_name, tree_version, tree_fingerprint, count(*) as runs from jabet_run
         where status = 'ACTIVE' group by tree_name, tree_version, tree_fingerprint""",
        row -> counts.put(TreeRefs.read(row), row.getLong("runs")));
    return counts;
  }

  @Override
  public Map<TreeRef, Long> countUnownedRuns() {
    Map<TreeRef, Long> counts = new HashMap<>();
    jdbc.query("""
        select tree_name, tree_version, tree_fingerprint, count(*) as runs from jabet_run
         where status = 'ACTIVE' and not parked
           and (lease_owner is null or lease_until is null or lease_until <= now())
         group by tree_name, tree_version, tree_fingerprint""",
        row -> counts.put(TreeRefs.read(row), row.getLong("runs")));
    return counts;
  }

  @Override
  public boolean appendEvent(RunId runId, String encodedEvent) {
    return jdbc.inTransaction(connection -> {
      int inserted = Jdbc.update(connection, """
          insert into jabet_run_event (run_id, event)
          select run_id, ? from jabet_run where run_id = ? and status = 'ACTIVE'""",
          encodedEvent, runId.id());
      if (inserted > 0) {
        Jdbc.query(connection, "select pg_notify(?, ?)", row -> null, CHANNEL_EVENT, runId.id());
      }
      return inserted > 0;
    });
  }

  @Override
  public List<StoredEvent> pendingEvents(RunId runId) {
    return jdbc.query("select event_id, event from jabet_run_event where run_id = ? order by event_id",
        row -> new StoredEvent(row.getLong("event_id"), row.getString("event")), runId.id());
  }

  @Override
  public List<RunId> deleteFinishedRuns(Duration retention) {
    return jdbc.inTransaction(connection -> {
      // normally released by the terminal save already; hand over what is left after the delete
      List<PermitKey> keys = Jdbc.query(connection, """
          select distinct p.name, p.key from (
            select name, key, run_id from jabet_permit_holder
            union all select name, key, run_id from jabet_permit_waiter) p
            join jabet_run r on r.run_id = p.run_id
           where r.status <> 'ACTIVE' and r.updated_at <= now() - (? * interval '1 millisecond')
           order by p.name, p.key""",
          PostgresRunStore::permitKey, retention.toMillis());
      List<RunId> deleted = Jdbc.query(connection, """
          delete from jabet_run
           where status <> 'ACTIVE' and updated_at <= now() - (? * interval '1 millisecond')
          returning run_id""",
          row -> new RunId(row.getString("run_id")),
          retention.toMillis()); // events and permit rows are deleted by the foreign key cascade
      for (PermitKey key : keys) {
        Integer limit = lockPermit(connection, key.name(), key.key());
        if (limit != null) {
          promote(connection, key.name(), key.key(), limit, null, null);
          deletePermitIfUnused(connection, key.name(), key.key());
        }
      }
      return deleted;
    });
  }

  // --- semaphores

  private record PermitKey(String name, String key) {}

  private static PermitKey permitKey(java.sql.ResultSet row) throws SQLException {
    return new PermitKey(row.getString("name"), row.getString("key"));
  }

  @Override
  public PermitAcquisition acquirePermit(String name, String key, int limit, RunId runId, NodeId nodeId) {
    return jdbc.inTransaction(connection -> {
      // locks the counter row of the key, so acquires and releases of a key are serialized
      Jdbc.update(connection, """
          insert into jabet_permit (name, key, permit_limit) values (?, ?, ?)
          on conflict (name, key) do update set permit_limit = excluded.permit_limit""",
          name, key, limit);
      promote(connection, name, key, limit, runId, nodeId);
      if (isHolder(connection, name, key, runId, nodeId)) {
        return PermitAcquisition.granted();
      }
      Integer position = waiterPosition(connection, name, key, runId, nodeId);
      if (position != null) {
        return PermitAcquisition.waiting(position);
      }
      boolean queued = !Jdbc.query(connection,
          "select 1 from jabet_permit_waiter where name = ? and key = ? limit 1",
          row -> true, name, key).isEmpty();
      if (!queued && countHolders(connection, name, key) < limit) {
        Jdbc.update(connection,
            "insert into jabet_permit_holder (name, key, run_id, node_id) values (?, ?, ?, ?)",
            name, key, runId.id(), nodeId.id());
        return PermitAcquisition.granted();
      }
      Jdbc.update(connection,
          "insert into jabet_permit_waiter (name, key, run_id, node_id) values (?, ?, ?, ?)",
          name, key, runId.id(), nodeId.id());
      return PermitAcquisition.waiting(waiterPosition(connection, name, key, runId, nodeId));
    });
  }

  @Override
  public void releasePermit(String name, String key, RunId runId, NodeId nodeId) {
    jdbc.inTransaction(connection -> {
      Integer limit = lockPermit(connection, name, key);
      if (limit == null) {
        return null; // nobody holds or waits for the key
      }
      Jdbc.update(connection,
          "delete from jabet_permit_holder where name = ? and key = ? and run_id = ? and node_id = ?",
          name, key, runId.id(), nodeId.id());
      Jdbc.update(connection,
          "delete from jabet_permit_waiter where name = ? and key = ? and run_id = ? and node_id = ?",
          name, key, runId.id(), nodeId.id());
      promote(connection, name, key, limit, null, null);
      deletePermitIfUnused(connection, name, key);
      return null;
    });
  }

  @Override
  public List<PermitStatus> permitStatus(String name) {
    record Row(String key, PermitHolder holder) {}
    return jdbc.inTransaction(connection -> {
      Map<String, Integer> limits = new HashMap<>();
      Jdbc.query(connection, "select key, permit_limit from jabet_permit where name = ?",
          row -> limits.put(row.getString("key"), row.getInt("permit_limit")), name);
      Map<String, List<PermitHolder>> holders = new TreeMap<>();
      Map<String, List<PermitHolder>> waiters = new TreeMap<>();
      Jdbc.query(connection, """
          select key, run_id, node_id, acquired_at as since from jabet_permit_holder
           where name = ? order by key, acquired_at""",
          row -> holders.computeIfAbsent(row.getString("key"), k -> new ArrayList<>()).add(holder(row)),
          name);
      Jdbc.query(connection, """
          select key, run_id, node_id, waiting_since as since from jabet_permit_waiter
           where name = ? order by key, waiter_id""",
          row -> waiters.computeIfAbsent(row.getString("key"), k -> new ArrayList<>()).add(holder(row)),
          name);
      Set<String> keys = new TreeSet<>(holders.keySet());
      keys.addAll(waiters.keySet());
      return keys.stream()
          .map(key -> new PermitStatus(name, key, limits.getOrDefault(key, 0),
              holders.getOrDefault(key, List.of()), waiters.getOrDefault(key, List.of())))
          .toList();
    });
  }

  private static PermitHolder holder(java.sql.ResultSet row) throws SQLException {
    return new PermitHolder(new RunId(row.getString("run_id")), new NodeId(row.getString("node_id")),
        Jdbc.instant(row.getTimestamp("since")));
  }

  @Override
  public Map<String, PermitCount> countPermits() {
    Map<String, PermitCount> counts = new HashMap<>();
    jdbc.query("""
        select name, sum(held) as held, sum(waiting) as waiting from (
          select name, count(*) as held, 0 as waiting from jabet_permit_holder group by name
          union all
          select name, 0, count(*) from jabet_permit_waiter group by name) c
         group by name""",
        row -> counts.put(row.getString("name"),
            new PermitCount(row.getLong("held"), row.getLong("waiting"))));
    return counts;
  }

  /** Releases everything the run holds or waits for; keys locked in a fixed order (no deadlocks). */
  private void releaseAllPermits(Connection connection, RunId runId) throws SQLException {
    List<PermitKey> keys = Jdbc.query(connection, """
        select name, key from jabet_permit_holder where run_id = ?
        union
        select name, key from jabet_permit_waiter where run_id = ?
        order by name, key""",
        PostgresRunStore::permitKey, runId.id(), runId.id());
    for (PermitKey key : keys) {
      Integer limit = lockPermit(connection, key.name(), key.key());
      Jdbc.update(connection, "delete from jabet_permit_holder where name = ? and key = ? and run_id = ?",
          key.name(), key.key(), runId.id());
      Jdbc.update(connection, "delete from jabet_permit_waiter where name = ? and key = ? and run_id = ?",
          key.name(), key.key(), runId.id());
      if (limit != null) {
        promote(connection, key.name(), key.key(), limit, null, null);
        deletePermitIfUnused(connection, key.name(), key.key());
      }
    }
  }

  /** Locks the counter row of the key; null if there is none. */
  private static Integer lockPermit(Connection connection, String name, String key) throws SQLException {
    return Jdbc.query(connection,
        "select permit_limit from jabet_permit where name = ? and key = ? for update",
        row -> row.getInt("permit_limit"), name, key).stream().findFirst().orElse(null);
  }

  /**
   * Frees the slots of runs that aren't active anymore, then hands free slots to the oldest waiters
   * and appends {@link #PERMIT_GRANTED} to their runs. The caller (if any) isn't woken: it learns
   * it from its own acquire. Call with the counter row locked.
   */
  private static void promote(Connection connection, String name, String key, int limit,
      RunId callerRun, NodeId callerNode) throws SQLException {
    for (String table : List.of("jabet_permit_holder", "jabet_permit_waiter")) {
      Jdbc.update(connection, "delete from " + table + " " + """
           p using jabet_run r
           where p.run_id = r.run_id and r.status <> 'ACTIVE' and p.name = ? and p.key = ?""",
          name, key);
    }
    long free = limit - countHolders(connection, name, key);
    if (free <= 0) {
      return;
    }
    record Promoted(String runId, String nodeId) {}
    List<Promoted> promoted = Jdbc.query(connection, """
        delete from jabet_permit_waiter where waiter_id in (
          select waiter_id from jabet_permit_waiter where name = ? and key = ?
           order by waiter_id limit ?)
        returning run_id, node_id""",
        row -> new Promoted(row.getString("run_id"), row.getString("node_id")), name, key, free);
    for (Promoted next : promoted) {
      Jdbc.update(connection,
          "insert into jabet_permit_holder (name, key, run_id, node_id) values (?, ?, ?, ?)",
          name, key, next.runId(), next.nodeId());
      boolean caller = callerRun != null && callerRun.id().equals(next.runId())
          && callerNode.id().equals(next.nodeId());
      if (!caller) {
        int appended = Jdbc.update(connection, """
            insert into jabet_run_event (run_id, event)
            select run_id, ? from jabet_run where run_id = ? and status = 'ACTIVE'""",
            PERMIT_GRANTED, next.runId());
        if (appended > 0) {
          Jdbc.query(connection, "select pg_notify(?, ?)", row -> null, CHANNEL_EVENT, next.runId());
        }
      }
    }
  }

  private static long countHolders(Connection connection, String name, String key) throws SQLException {
    return Jdbc.query(connection,
        "select count(*) as held from jabet_permit_holder where name = ? and key = ?",
        row -> row.getLong("held"), name, key).getFirst();
  }

  private static boolean isHolder(Connection connection, String name, String key, RunId runId,
      NodeId nodeId) throws SQLException {
    return !Jdbc.query(connection, """
        select 1 from jabet_permit_holder where name = ? and key = ? and run_id = ? and node_id = ?""",
        row -> true, name, key, runId.id(), nodeId.id()).isEmpty();
  }

  /** 1-based place of the waiter in the key's queue, or null if it doesn't wait. */
  private static Integer waiterPosition(Connection connection, String name, String key, RunId runId,
      NodeId nodeId) throws SQLException {
    return Jdbc.query(connection, """
        select (select count(*) from jabet_permit_waiter o
                 where o.name = w.name and o.key = w.key and o.waiter_id <= w.waiter_id) as position
          from jabet_permit_waiter w
         where w.name = ? and w.key = ? and w.run_id = ? and w.node_id = ?""",
        row -> row.getInt("position"), name, key, runId.id(), nodeId.id())
        .stream().findFirst().orElse(null);
  }

  /** Keeps the counter table small when keys are unbounded (e.g. one per repository). */
  private static void deletePermitIfUnused(Connection connection, String name, String key)
      throws SQLException {
    Jdbc.update(connection, """
        delete from jabet_permit p where p.name = ? and p.key = ?
           and not exists (select 1 from jabet_permit_holder h where h.name = p.name and h.key = p.key)
           and not exists (select 1 from jabet_permit_waiter w where w.name = p.name and w.key = p.key)""",
        name, key);
  }

  @Override
  public void heartbeat(String owner, Set<TreeRef> trees, Duration podTimeout) {
    jdbc.inTransaction(connection -> {
      Jdbc.update(connection, """
          insert into jabet_pod (owner, last_seen) values (?, now())
          on conflict (owner) do update set last_seen = now()""", owner);
      Jdbc.update(connection, "delete from jabet_pod_tree where owner = ?", owner);
      if (!trees.isEmpty()) {
        Jdbc.update(connection, """
            insert into jabet_pod_tree (owner, tree_name, tree_version, tree_fingerprint)
            select ?, * from unnest(?::text[], ?::int[], ?::text[])""",
            owner, TreeRefs.names(connection, trees), TreeRefs.versions(connection, trees),
            TreeRefs.fingerprints(connection, trees));
      }
      return null;
    });
    // separately and skipping locked rows, so that pods cleaning up at the same time never wait for
    // each other (e.g. after an outage that let all entries expire)
    jdbc.update("""
        delete from jabet_pod where owner in (
          select owner from jabet_pod
           where last_seen <= now() - (? * interval '1 millisecond') and owner <> ?
           for update skip locked)""", podTimeout.toMillis(), owner);
  }

  @Override
  public void removePod(String owner) {
    jdbc.update("delete from jabet_pod where owner = ?", owner);
  }

  @Override
  public List<LivePod> livePods(Duration podTimeout) {
    record Row(String owner, Instant lastSeen, TreeRef tree) {}
    List<Row> rows = jdbc.query("""
        select p.owner, p.last_seen, t.tree_name, t.tree_version, t.tree_fingerprint
          from jabet_pod p left join jabet_pod_tree t on t.owner = p.owner
         where p.last_seen > now() - (? * interval '1 millisecond')
         order by p.owner""",
        row -> new Row(row.getString("owner"), Jdbc.instant(row.getTimestamp("last_seen")),
            row.getString("tree_name") == null ? null : TreeRefs.read(row)),
        podTimeout.toMillis());
    Map<String, Set<TreeRef>> trees = new LinkedHashMap<>();
    Map<String, Instant> lastSeen = new HashMap<>();
    rows.forEach(row -> {
      lastSeen.put(row.owner(), row.lastSeen());
      Set<TreeRef> podTrees = trees.computeIfAbsent(row.owner(), owner -> new HashSet<>());
      if (row.tree() != null) {
        podTrees.add(row.tree());
      }
    });
    return trees.entrySet().stream()
        .map(entry -> new LivePod(entry.getKey(), entry.getValue(), lastSeen.get(entry.getKey())))
        .toList();
  }

  /** Returns once notifications are being received (or after 10 seconds if the database is down). */
  @Override
  public void addEventListener(RunEventListener listener) {
    listeners.add(listener);
    synchronized (this) {
      if (listenerThread == null && !closed) {
        listenerThread = Thread.ofVirtual().name("jabet-pg-run-events").start(this::listen);
      }
    }
    try {
      listening.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void removeEventListener(RunEventListener listener) {
    listeners.remove(listener);
  }

  @Override
  public synchronized void close() {
    closed = true;
    if (listenerThread != null) {
      listenerThread.interrupt();
    }
  }

  private void listen() {
    while (!closed) {
      try (Connection connection = dataSource.getConnection();
           Statement statement = connection.createStatement()) {
        statement.execute("listen " + CHANNEL_EVENT + "; listen " + CHANNEL_RELEASED
            + "; listen " + CHANNEL_FINISHED);
        PGConnection pgConnection = connection.unwrap(PGConnection.class);
        listening.countDown();
        while (!closed) {
          PGNotification[] notifications = pgConnection.getNotifications((int) LISTEN_POLL.toMillis());
          if (notifications != null) {
            for (PGNotification notification : notifications) {
              RunId runId = new RunId(notification.getParameter());
              switch (notification.getName()) {
                case CHANNEL_RELEASED -> listeners.forEach(listener -> listener.leaseReleased(runId));
                case CHANNEL_FINISHED -> listeners.forEach(listener -> listener.runFinished(runId));
                default -> listeners.forEach(listener -> listener.eventAppended(runId));
              }
            }
          }
        }
      } catch (SQLException e) {
        if (!closed) {
          try {
            Thread.sleep(LISTEN_POLL);
          } catch (InterruptedException interrupted) {
            return;
          }
        }
      }
    }
  }
}
