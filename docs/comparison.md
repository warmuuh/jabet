# jabet compared to LangGraph and Embabel

This document compares three ways to build LLM agents: **LangGraph** (graph / state machine),
**Embabel** (goal-oriented planning) and **jabet** (behavior trees). It covers how each one models
an agent, how it deals with state, failures, humans and several machines, and when jabet is the
better fit.

Sources: the [Embabel guide 1.5.5-SNAPSHOT](https://docs.embabel.com/embabel-agent/guide/1.5.5-SNAPSHOT/),
the LangGraph documentation (Python library, 1.x) and this repository. All three projects move
fast, so recheck details before you rely on them.

## Three models in one sentence each

- **LangGraph**: you draw a *graph*. Nodes are functions that return updates to a shared state,
  edges (fixed or conditional) decide which node runs next, and a checkpointer saves the state
  after every step.
- **Embabel**: you declare *actions, goals and conditions* on a typed domain model, and a planner
  (GOAP with A* by default) works out which actions to run and in what order. It plans again after
  every action.
- **jabet**: you compose a *behavior tree*. It is evaluated from the root on every tick, and every
  node returns `SUCCESS`, `FAILURE` or `RUNNING`. Control flow comes from composites and decorators
  (`sequence`, `selector`, `retry`, `timeout`, `parallel`, reactive guards). The whole run state is
  data that is persisted after every tick and can move to another pod.

## The same agent three times

An incident copilot: propose a root cause, gather evidence, let an LLM judge it, try again (up to 4
times) if it is disproven, and ask a human to confirm the result.

**LangGraph** (Python): control flow is the edges. The loop is a conditional edge back to
`propose`.

```python
class Investigation(TypedDict):
    incident: Incident
    hypotheses: Annotated[list[Hypothesis], operator.add]   # reducer: appends
    evidence: list[Evidence]
    verdict: Verdict | None
    attempts: int

def propose(s):  return {"hypotheses": [llm.invoke(propose_prompt(s))], "attempts": s["attempts"] + 1}
def gather(s):   return {"evidence": tools.gather(s["hypotheses"][-1])}
def judge(s):    return {"verdict": judge_llm.invoke(judge_prompt(s))}
def confirm(s):  return {"confirmed": interrupt({"question": f"Root cause {s['hypotheses'][-1]}?"})}

g = StateGraph(Investigation)
for n in (propose, gather, judge, confirm): g.add_node(n)
g.add_edge(START, "propose"); g.add_edge("propose", "gather"); g.add_edge("gather", "judge")
g.add_conditional_edges("judge", lambda s: "confirm" if s["verdict"].holds
                                  else "propose" if s["attempts"] < 4 else END)
g.add_edge("confirm", END)
app = g.compile(checkpointer=PostgresSaver(conn))

app.invoke({"incident": inc, "attempts": 0}, {"configurable": {"thread_id": inc.id}})
app.invoke(Command(resume=True), {"configurable": {"thread_id": inc.id}})   # later, the human's answer
```

**Embabel** (Java): the order is not written down. The planner infers it from the parameter and
return types. The goal is the action annotated with `@AchievesGoal`.

```java
@Agent(description = "Investigate an incident")
class IncidentAgent {
  @Action Hypothesis propose(Incident incident, OperationContext ctx) {
    return ctx.ai().withDefaultLlm().createObject("Propose a root cause for " + incident, Hypothesis.class);
  }
  @Action Evidence gather(Hypothesis hypothesis) { return tools.gather(hypothesis); }
  @Action Verdict judge(Hypothesis h, Evidence e, OperationContext ctx) { /* LLM as judge */ }
  @Action Confirmation confirm(Verdict verdict) {
    return WaitFor.formSubmission("Root cause " + verdict + "?", Confirmation.class);
  }
  @AchievesGoal(description = "Root cause confirmed by a human")
  @Action RootCause conclude(Verdict verdict, Confirmation confirmation) { /* ... */ }
}
```

The "try again if disproven" loop isn't data flow (a plan has no cycles), so in Embabel it needs
`@Condition`s on the verdict or the state pattern (`@State`, looping states).

**jabet** (Java): the order and the loop are the tree. Resilience comes from decorators around
any node.

```java
Jabet.<Investigation>tree(services, root -> root
    .sequence(investigate -> investigate
        .retry(4, attempt -> attempt.sequence(cycle -> cycle
            .subtree(llm.call(Prompts::proposeHypothesis).thenApply(Investigation::setHypothesis))
            .asyncAction(Investigation::getHypothesis, tools::gather, Investigation::addEvidence)
            .subtree(llm.condition(Prompts::evaluate, Investigation::recordVerdict))))
        .subtree(Human.approval(humans, "confirm-root-cause", Prompts::confirmation, Investigation::confirm))));

runtime.start("incident-investigation", investigation);
runtime.signal(runId, HumanResponse.approve(request, "alice"));   // later, from any pod
```

The full versions are the [incident agent](../README.md#at-a-glance-an-incident-copilot) and the
port of Embabel's BookWriter
([`BookWriterAgent`](../jabet-examples/src/main/java/com/github/warmuuh/jabet/examples/bookwriter/BookWriterAgent.java)).

## Overview

| | LangGraph | Embabel | jabet |
|---|---|---|---|
| Model | directed graph / state machine (Pregel-style super-steps) | goal-oriented action planning (GOAP; Utility, Hybrid, LLM Supervisor planners) | behavior tree (ticked from the root) |
| Who decides the order | the developer (edges); an LLM via conditional edges / tool-calling | the planner, from types, conditions and goals; replans after every action | the developer (tree structure); an LLM via `llm.selector` / `choose` |
| Language / platform | Python, JS/TS (Java only via the community port LangGraph4j) | JVM (Kotlin, Java), Spring Boot | JVM (Java 25), framework-independent core, optional Spring Boot starter |
| State | typed state dict with per-key reducers | type-indexed blackboard of immutable objects (append, latest wins) | your own blackboard class + per-node `TreeState` |
| Persistence | checkpoint after every super-step (configurable durability) | snapshot when a process is `WAITING` and when it finishes | `TreeState` + blackboard saved after every tick |
| Several machines | library: you serialize access per thread yourself; platform (LangGraph Server / LangSmith Deployment): task queue, horizontal scaling | restore a `WAITING` process on another pod (optimistic locking); actions run in the process's JVM | built in: leases, takeover after a crash, tasks run on any pod, events delivered across pods |
| Human-in-the-loop | `interrupt()` + `Command(resume=...)`; the node runs again from its start on resume | `WaitFor.formSubmission(...)`, process goes `WAITING` | `Human.approval` / `Human.input` on `requestReply` (correlation ids, exactly-once events); combinable with `timeout`, `retry`, guards |
| Retries / errors | `RetryPolicy` per node; errors otherwise end the run | retry policy per action (transient vs. permanent exceptions), `ReplanRequestedException`, `StuckHandler` | `retry` with backoff and `retryOn`, `onFailure` with the `Failure`, `ensure` / `resource` cleanups, `selector` fallbacks, `timeout`; any node, any level |
| Parallelism | parallel branches per super-step, `Send` for dynamic map-reduce | `ConcurrentAgentProcess` runs all achievable actions at once; `parallelMap` | `parallel` (`REQUIRE_ALL` / `REQUIRE_ONE`), loser branches cancelled; dynamic fan-out still open (#22) |
| Preemption of running work | not built into the graph model (the platform has "double-texting" strategies per thread) | kill / early termination of a whole process; `trigger` actions react to new input between actions | reactive composites re-check guards every tick and cancel running subtrees (interrupting their tasks) |
| Time | per-step timeout; scheduling (crons) in the platform | timeouts on LLM / HTTP clients, delays to avoid rate limits | `timeout`, `cooldown`, `delay`, backoff as persisted deadlines; the run sleeps without a thread |
| Ecosystem | very large: LangChain integrations, LangSmith tracing, Studio, streaming | Spring AI models, MCP, tool groups, RAG, chatbots, shell, mixing LLMs | small: `LlmClient` with a Spring AI adapter, `@Tool` objects, in-memory `HumanChannel` |
| Maturity | widely used in production | 1.x, active, Spring ecosystem | early prototype, API will change |

## The dimensions in detail

### Who decides what happens next

**LangGraph** puts control flow on the edges. It is explicit and easy to draw, but resilience is
also edges: a retry loop, a fallback, a "give up after 4 attempts" each becomes extra nodes,
counters in the state and conditional edges. The larger the agent, the more routing functions read
and write state that only exists for routing.

**Embabel** doesn't make you write the order at all. Actions declare what they need and produce,
and the planner finds a path to the goal and plans again after every action (an OODA loop). New
actions can extend an agent without editing a flow, and the planner can parallelize independent
actions. The cost: the order of a run is a result, not something you can read in the code; loops
and "try again" require conditions or states; and a missing type or condition shows up as a
`STUCK` process at runtime.

**jabet** makes the order explicit like LangGraph, but loops, fallbacks, timeouts and parallelism
are nodes (`retry`, `selector`, `timeout`, `parallel`) that wrap any subtree, the way `try` / `catch`
wraps a statement. Nodes don't know their neighbours, so a subtree is reusable anywhere (a
`Fragment<BB>`). There is no planner: jabet doesn't find new paths to a goal by itself. An LLM can
pick a branch (`llm.selector`, `choose`), and LLM-generated subtrees are an open idea (#4).
For processes that are naturally phases with transitions, `jabet-fsm` declares a state machine
as data (checked when the tree is built, renderable as Mermaid) and compiles it into a fragment,
so LangGraph-style edges and behavior tree nodes can be mixed in one agent.

### State

- **LangGraph**: a typed state (`TypedDict` / Pydantic) with a reducer per key that merges updates of
  parallel nodes. Simple and serializable; it holds both domain data and the data only used for
  routing (attempt counters, flags).
- **Embabel**: a blackboard of immutable domain objects, indexed by type (`last(Person.class)`).
  Action results are added automatically, and the planner reasons over what is there. Very little
  plumbing, but it is a bag of types rather than one domain object, and several values of the same
  type need bindings by name.
- **jabet**: two separate things. The blackboard is your own class (the incident, hypotheses,
  evidence). The control state (which child runs, the retry count, pending task ids, deadlines) lives
  in `TreeState`, one small record per node, which the developer never touches. So the blackboard
  stays free of control-flow fields, and one immutable tree instance can serve any number of runs.

### Durability and crash recovery

- **LangGraph** checkpoints after every super-step (durability modes `exit`, `async`, `sync`). After
  a crash a thread resumes from the last checkpoint; work inside a node that didn't finish runs
  again. Checkpoints also give time travel (replay or fork from any checkpoint).
- **Embabel** persists at lifecycle boundaries: when a process calls `waitFor` (`WAITING`) and when
  it finishes. That covers human-in-the-loop, but the guide lists the limitations: one pending
  awaitable per waiting process, the snapshot and runtime-repository writes aren't transactional,
  and a process that dies *between* waits (in the middle of a series of LLM calls) has no checkpoint
  to resume from.
- **jabet** saves `TreeState` and blackboard after every tick, including running tasks, pending
  deadlines and the event inbox. A crash at any point resumes from the last tick: finished tasks
  aren't repeated, a task in flight is picked up by another worker (at least once), and a waiting
  timeout keeps its deadline. Each external event is deleted in the same transaction that saves the
  state that consumed it, so it is processed exactly once.

### Running on several machines

This is the biggest difference.

- **LangGraph** (the open-source library) runs a graph inside the process that calls `invoke`. The
  checkpointer makes a thread resumable from another process, but making sure only one process
  advances a thread at a time, distributing work and recovering crashed runs is up to you. The
  commercial LangGraph platform (LangGraph Server / LangSmith Deployment) adds that: task queue,
  workers, Postgres + Redis, background runs, double-texting strategies.
- **Embabel** runs a process in one JVM. With a snapshot store, a `WAITING` process can be restored
  on another pod (e.g. the HTTP request with the human's answer lands elsewhere), and optimistic
  locking rejects a conflicting write. Actions and their LLM calls run on the pod that drives the
  process; there is no lease or takeover of a running process.
- **jabet** is built for it. Every run is owned by one pod through a lease on its row in the
  `RunStore`; if the pod dies another takes over once the lease expires, and on a graceful shutdown
  runs are handed over immediately. LLM and tool calls are *tasks* (data: run, tree, node id, input)
  that any pod's workers can claim, and results come back as values. Events are signalled from any
  pod. All of it works with the bundled Postgres backend; no separate platform or service is needed.
  See [runtime-and-distribution.md](runtime-and-distribution.md).

### Humans in the loop

- **LangGraph**: `interrupt(value)` pauses the graph; `Command(resume=...)` resumes it. On resume
  the interrupted node runs again from its start, so code before the `interrupt` must be idempotent.
- **Embabel**: an action returns `WaitFor.formSubmission(prompt, Type.class)`; the process goes
  `WAITING`, a form is derived from the type, and the submitted object lands on the blackboard.
- **jabet**: `Human.approval` / `Human.input` are fragments made of core nodes. Each question has a
  correlation id, so a late answer or a second click on an earlier question is discarded. Because a
  question is a node, it combines with the rest: `timeout(4h, Human.approval(...))` with an
  escalation fallback in a `selector`, or a reactive guard that aborts the wait when the incident is
  resolved. Waiting costs a row in the database, no thread. The blackboard names the run's
  `HumanConversation` (e.g. a Slack thread), so one tree talks over different transports in
  different runs. Only an in-memory `HumanChannel` ships; Slack or web UI channels are up to the
  application.

### Errors and retries

- **LangGraph**: a `RetryPolicy` per node (attempts, backoff, which exceptions). Anything beyond that
  (fallback to another model, compensation) is extra nodes and conditional edges on error flags
  that the node has to write into the state.
- **Embabel**: actions are retried by a retry policy that sorts exceptions into transient and
  permanent (`ActionException.Transient` / `.Permanent`, marker interfaces). An action can ask for a
  new plan (`ReplanRequestedException`), and the planner may find another path to the goal, which is
  a strong form of recovery when alternative actions exist. `EarlyTerminationPolicy` caps actions or
  budget.
- **jabet**: an exception fails its node *and* is recorded as a `Failure` (node, kind, type, message)
  that survives pod changes. `retry` (with backoff and `retryOn(Failure::isTransient)`), `selector`
  fallbacks, `timeout` and `onFailure` (handler sees the failure) can wrap any subtree at any level,
  e.g. "retry the LLM call 5 times on rate limits, fall back to a smaller model, and if the whole
  investigation fails, tell the channel". See [error-handling.md](error-handling.md).

### Preemption and cancellation

Agents that run for minutes or hours need to react while they work: the engineer says "false
alarm", the budget runs out, the incident is resolved.

- **LangGraph**: no built-in way for a condition to interrupt a running node within a run. The
  platform's double-texting strategies (`interrupt`, `rollback`, `enqueue`, `reject`) decide what a
  new input does to a running thread, as a whole.
- **Embabel**: the planner reacts to new blackboard content *between* actions (`trigger`,
  replanning); a whole process can be killed or terminated early.
- **jabet**: reactive composites re-check guards on every tick and cancel the running subtree below
  them, which also cancels its tasks (interrupting the thread or the worker on another pod). This is
  standard behavior tree semantics and works at any depth: `Llm.budget` is such a guard.

### Ecosystem and tooling

LangGraph is far ahead: integrations for every model and vector store, LangSmith tracing and
evaluation, LangGraph Studio for visual debugging, streaming of tokens and intermediate state,
prebuilt agents. Embabel brings the Spring world: Spring AI models, MCP tools, tool groups, RAG,
chatbot support, mixing local and hosted LLMs, an interactive shell and test support. jabet has an
`LlmClient` SPI with a Spring AI adapter, Spring AI `@Tool` objects, a Spring Boot starter and a
text renderer for trees (`JabetTrees.render`) and Micrometer metrics with a health indicator;
tracing and a live tree view are open (#10).

## jabet: strengths and weaknesses

### Strengths

- **Durable, distributed runs without extra infrastructure.** Leases, takeover, tasks on any pod,
  exactly-once events and retention work with a Postgres database you probably already have. A run
  survives deployments and crashed pods at any point, not only while waiting.
- **Composable resilience.** `retry`, `timeout`, fallbacks, `onFailure`, `ensure`, `parallel` and `cooldown`
  are nodes that wrap any subtree, including LLM calls and human questions, at any depth. The
  control flow for the unhappy path stays readable.
- **Preemption.** Reactive guards supervise running work every tick and cancel it, including tasks
  on other pods. Rare in agent frameworks, standard in behavior trees.
- **Predictable and inspectable.** The order is the tree: no planner surprises, no `STUCK` runs. A
  tree can be rendered, and every run's state is small, explicit data (inspect, persist, later
  visualize or replay).
- **Clean separation of control flow and data.** The blackboard is your domain object; control
  state never leaks into it.
- **Cheap waiting and scale.** An immutable tree serves any number of runs; a run that waits for a
  human or a deadline holds no thread, only a row.
- **Plain JVM library.** The core has no runtime dependencies; Spring Boot, Jackson, Postgres and
  Spring AI are optional modules. Easy to test with fakes (`ManualTaskExecutor`, `MutableClock`).

### Weaknesses

- **Early prototype.** Small API surface, API changes, no production track record, small community.
- **No planner.** Unlike Embabel, jabet doesn't find a path to a goal or extend itself when you add
  actions. Open-ended agents ("use whatever tools until you're done") are a single `llm.withTools`
  node, not a tree.
- **Tree changes need a new version.** Node ids come from the structure, so a run in progress
  can't continue with a changed tree: the old version stays registered until its runs are done
  (versions side by side, guarded by a structure fingerprint; no migration of running runs).
  LangGraph (state keyed by node name) and Embabel (snapshots of domain objects) are more forgiving
  here.
- **Gaps:** no dynamic parallel fan-out over a list (#22, `forEach` is sequential), no streaming of
  tokens, no tracing or live view yet (#10), no ready-made Slack / web UI `HumanChannel`, Postgres as the only distributed backend (#7).
- **Behavior tree semantics to learn.** `RUNNING`, reactive re-ticking and `once` for side effects in
  reactive branches are unfamiliar to most developers, and the builder of a large tree gets dense.
- **At-least-once tasks.** Task work must be idempotent, and everything a task needs must be in its
  input (it may run on another pod). That discipline is the price of distribution.
- **JVM only.** Most of the agent ecosystem (and most examples, evals and prebuilt agents) is Python.

## When jabet is the better choice

Choose jabet when several of these hold:

- **The agent runs long and must not lose progress**: it waits hours for a human, runs through
  deployments, and a crashed pod must not restart a 20-minute investigation or ask the same question
  twice.
- **You run several pods and don't want a separate agent platform**: runs should move between pods
  and LLM / tool calls should spread over workers, using your existing Postgres.
- **The process is known, but the unhappy path is complex**: retries with backoff per error kind,
  fallbacks, time limits per step and for the whole run, escalation when a human doesn't answer.
- **It must react while it works**: an abort message, a budget, a changed external condition must
  cancel running work immediately, not after the current step.
- **You need to explain and audit what the agent does**: the tree is the documentation, the run
  state is explicit data, failures are recorded with their node.
- **It is a JVM service** and should be a library inside it, not a framework you build around.

Typical fits: operational copilots (incident investigation, deployment checks), approval workflows
with LLM steps, back-office processes that mix LLM calls, tools and people over hours or days.

### When to use something else

- **LangGraph** if your team and stack are Python / TypeScript, you want the large ecosystem,
  LangSmith tracing and Studio, token streaming for chat UIs, or you are fine with (or want) the
  managed LangGraph platform for durable distributed execution.
- **Embabel** if you are on Spring and the domain has many actions that can be combined in different
  orders: let the planner find the path, extend the agent by adding actions, and use its RAG, MCP and
  chatbot support. It is also the better fit for short, request-scoped agents, where persistence
  only matters while waiting for a human.
- **A plain LLM call or a tool loop** if the "agent" is one call with tools: no framework needed.
