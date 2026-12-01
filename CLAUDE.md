# CLAUDE.md

## Project

**jabet** (Java Behavior Trees) is a library for running LLM agents as behavior trees on the JVM.
It is early-stage and design-driven. The goals that shape every change:

- **Stateless trees.** Node instances are immutable blueprints. All execution state lives in a
  per-run `TreeState` (map of `NodeId` → `NodeMemory`), so one tree can serve many concurrent runs
  and the state can be serialized between ticks (persistence, crash recovery, time-travel debugging).
- **Separation of control flow and data.** The tree only returns `TickResult`
  (`SUCCESS` / `FAILURE` / `RUNNING`). Domain data lives in the blackboard (`BB`), never in nodes.
- **Async leaves and preemption (planned).** Slow leaves (LLM / tool calls) run on virtual threads
  and return `RUNNING`; reactive composites re-evaluate guards each tick and `cancel` running subtrees.

## Build

Java 25 via SDKMAN, Maven. SDKMAN must be initialized in every shell command:

```bash
source ~/.sdkman/bin/sdkman-init.sh && sdk use java 25-tem && mvn test
```

- Dependencies resolve through the corporate Artifactory mirror, which needs a VPN connection
  (otherwise 403). Without the VPN, `mvn -o test` still works if everything is in `~/.m2`.
- Lombok is used (`@Getter`, `@RequiredArgsConstructor`, `@StandardException`) and is wired as an
  annotation processor in `maven-compiler-plugin`.

## Layout

`src/main/java/com/github/warmuuh/jabet/`

- `Jabet` – entry point: `Jabet.tree(root -> root.sequence(seq -> seq.action(...)))`.
- `builder/` – fluent lambda builder. `NodeBuilder` (sealed) holds one factory method per node type;
  `TreeBuilder` takes exactly one root, `CompositeBuilder` collects children. The builder assigns
  path-based `NodeId`s (`root`, `root/0`, `root/1/0`) and validates (no root, several roots,
  empty composites).
- `core/` – engine: `JabetNode` (contract), `JabetAbstractNode` (holds `NodeId` + initial memory and
  `getMemory`/`setMemory`/`resetMemory` helpers), `TreeState`, `NodeMemory`, `TickResult`, and the
  node implementations (`JabetSequence`, `JabetAction`).
- `agentic/` – `Prompt` is an old experiment; ignore it and don't build on it.
- `exception/` – `JabetException` (runtime) and subtypes.

## Conventions for node implementations

- The node hierarchy is sealed: `JabetNode` permits `JabetAbstractNode`, which permits the concrete
  `final` node classes. Every new node type must be added to the `permits` clause of
  `JabetAbstractNode` and live in `core/`. Users extend via leaf lambdas, never by subclassing.
- Every new node type needs a factory method in `NodeBuilder`; composites get a
  `Consumer<CompositeBuilder<BB>>` and must reject having no children.
- Every node implements the lifecycle: `getChildren()`, `cancel(TreeState)` (stop running work in the
  subtree, clear its memory; no-op if not running) and `reset(TreeState)` (clear memory of the whole
  subtree, no side effects).
- Never keep mutable per-run fields on a node. Define a nested `record XxxMemory(...) implements
  NodeMemory` and read/write it through `JabetAbstractNode` helpers.
- Leaves are stateless by default (`JabetAction` re-runs on every tick). Result caching for
  side effects belongs in a `Once` decorator, and `Parallel` tracks its finished children in its own memory.
- Reset a node's memory (`resetMemory`) when it reaches a terminal result, so the next run starts fresh.
- Composites pass the same `blackboard` and `treeState` down to children.
- Memory records must stay serializable (`NodeMemory extends Serializable`): store IDs/handles, not
  live objects like `CompletableFuture`.
- `NodeMemory` stays an open interface so users can write stateful custom leaves.
- Distribution goes through SPIs in the core (`RunStore`, `TaskExecutor`, `RunLease`, `EventBus`),
  with in-memory defaults. Nodes must only use these interfaces, never a concrete backend.
  Backends (Postgres first, more later) are separate Maven modules.
- Agentic primitives (HITL, LLM calls, ...) are not new node classes: they are builder methods that
  compose generic core nodes (`AsyncAction`, `AwaitEvent`, decorators) and attach a node `kind`
  so tooling can still tell them apart. This keeps the sealed hierarchy closed and lets the agentic
  layer live in its own module.
- Code style: 2-space indent, Java 25 features (records, sealed types, `ScopedValue`) welcome.

## Tests

JUnit Jupiter 6 + AssertJ, in `src/test/java`. Assert on results; don't just print.

## Commits

Semantic commit messages (`feat:`, `fix:`, `refactor:`, `docs:` ...).
