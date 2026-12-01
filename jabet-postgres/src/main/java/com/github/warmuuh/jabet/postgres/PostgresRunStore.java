package com.github.warmuuh.jabet.postgres;

import static com.github.warmuuh.jabet.postgres.Jdbc.timestamp;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.exception.RunConflictException;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.StoredRun;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/** {@link RunStore} on the {@code jabet_run} table; the lease is stored on the run row. */
public final class PostgresRunStore implements RunStore {

  private final Jdbc jdbc;

  public PostgresRunStore(DataSource dataSource) {
    this.jdbc = new Jdbc(dataSource);
  }

  @Override
  public void create(StoredRun run, String owner, Instant leaseUntil) {
    jdbc.update("""
        insert into jabet_run (run_id, tree_name, state, blackboard, version, status, lease_owner, lease_until)
        values (?, ?, ?, ?, ?, ?, ?, ?)""",
        run.runId().id(), run.treeName(), run.state(), run.blackboard(), run.version(),
        run.status().name(), owner, timestamp(leaseUntil));
  }

  @Override
  public Optional<StoredRun> load(RunId runId) {
    return jdbc.queryOne("""
        select run_id, tree_name, state, blackboard, version, status from jabet_run where run_id = ?""",
        row -> new StoredRun(new RunId(row.getString("run_id")), row.getString("tree_name"),
            row.getString("state"), row.getString("blackboard"), row.getLong("version"),
            RunStatus.valueOf(row.getString("status"))),
        runId.id());
  }

  @Override
  public long save(RunId runId, long expectedVersion, String owner, String state, String blackboard,
      RunStatus status, Instant leaseUntil) {
    boolean active = status == RunStatus.ACTIVE;
    int updated = jdbc.update("""
        update jabet_run
           set state = ?, blackboard = ?, status = ?, version = version + 1,
               lease_owner = ?, lease_until = ?, updated_at = now()
         where run_id = ? and version = ? and lease_owner = ?""",
        state, blackboard, status.name(), active ? owner : null, active ? timestamp(leaseUntil) : null,
        runId.id(), expectedVersion, owner);
    if (updated == 0) {
      throw new RunConflictException("run " + runId + " was changed or taken over");
    }
    return expectedVersion + 1;
  }

  @Override
  public boolean tryAcquire(RunId runId, String owner, Instant now, Instant leaseUntil) {
    return jdbc.update("""
        update jabet_run set lease_owner = ?, lease_until = ?
         where run_id = ? and status = 'ACTIVE'
           and (lease_owner is null or lease_until is null or lease_until <= ? or lease_owner = ?)""",
        owner, timestamp(leaseUntil), runId.id(), timestamp(now), owner) == 1;
  }

  @Override
  public void release(RunId runId, String owner) {
    jdbc.update("""
        update jabet_run set lease_owner = null, lease_until = null where run_id = ? and lease_owner = ?""",
        runId.id(), owner);
  }

  @Override
  public List<RunId> findTakeoverCandidates(Instant now, int limit) {
    return jdbc.query("""
        select run_id from jabet_run
         where status = 'ACTIVE' and (lease_owner is null or lease_until is null or lease_until <= ?)
         order by lease_until nulls first
         limit ?""",
        row -> new RunId(row.getString("run_id")), timestamp(now), limit);
  }
}
