package com.github.warmuuh.jabet.postgres;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.exception.RunConflictException;
import com.github.warmuuh.jabet.spi.LivePod;
import com.github.warmuuh.jabet.spi.ParkedRun;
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
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
    return jdbc.query("""
        delete from jabet_run
         where status <> 'ACTIVE' and updated_at <= now() - (? * interval '1 millisecond')
        returning run_id""",
        row -> new RunId(row.getString("run_id")),
        retention.toMillis()); // events are deleted by the foreign key cascade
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
