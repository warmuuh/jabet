# Changelog

## [0.3.0](https://github.com/warmuuh/jabet/compare/v0.2.0...v0.3.0) (2026-12-07)


### ⚠ BREAKING CHANGES

* RunStore has new permit methods that custom stores must implement.

### Features

* add a semaphore node that limits concurrent runs per key ([#71](https://github.com/warmuuh/jabet/issues/71)) ([109baf1](https://github.com/warmuuh/jabet/commit/109baf165d9e491011a04dbe07f06df168a6662f)), closes [#69](https://github.com/warmuuh/jabet/issues/69)


### Bug Fixes

* semaphore body never runs without its slot after a takeover (fixes [#72](https://github.com/warmuuh/jabet/issues/72)) ([#74](https://github.com/warmuuh/jabet/issues/74)) ([d868df6](https://github.com/warmuuh/jabet/commit/d868df6a7e6e976bf0b45580397ad34648f2e651))

## [0.2.0](https://github.com/warmuuh/jabet/compare/v0.1.1...v0.2.0) (2026-12-06)


### ⚠ BREAKING CHANGES

* RunStore has new methods heartbeat, removePod and livePods; RuntimeHealth has two new components.
* separate retention for run history and task results ([#61](https://github.com/warmuuh/jabet/issues/61))
* JabetRun is a final class; result(), update(change) and wakeUp() are removed (use awaitResult() and signal + awaitEvent instead), runtime.find(runId) is replaced by runtime.run(runId) / isLoaded(runId).
* RunStore has new methods park and findParkedRuns, parked runs are no takeover candidates. JabetRun handles of unloaded runs stop working (cancelling them is not possible yet, #51).
* Human.approval / Human.input require a blackboard implementing HumanConversing, HumanChannel gains notify and returns the conversation, HumanRequest has a conversation component.

### Features

* add a delay node that waits for a duration ([#45](https://github.com/warmuuh/jabet/issues/45)) ([3b288e6](https://github.com/warmuuh/jabet/commit/3b288e6667334e2d2985353782f23f8e330f11b4)), closes [#44](https://github.com/warmuuh/jabet/issues/44)
* add a fire-and-forget node for best-effort side effects ([#46](https://github.com/warmuuh/jabet/issues/46)) ([81f40cd](https://github.com/warmuuh/jabet/commit/81f40cdc510efb827aa98ea0691f0137f242891c)), closes [#43](https://github.com/warmuuh/jabet/issues/43)
* add ensure / resource nodes that release on every path ([#55](https://github.com/warmuuh/jabet/issues/55)) ([6eaa727](https://github.com/warmuuh/jabet/commit/6eaa727bbbb187153b18b02cf831c902cc4cde44)), closes [#48](https://github.com/warmuuh/jabet/issues/48)
* add withLocal for subtree-scoped values and an iteration count for repeatWhile ([#56](https://github.com/warmuuh/jabet/issues/56)) ([9994600](https://github.com/warmuuh/jabet/commit/9994600bed58ed5a2def703a62b4e07ee37d6e61)), closes [#50](https://github.com/warmuuh/jabet/issues/50)
* detect orphaned runs and tasks through a pod registry in the RunStore ([#67](https://github.com/warmuuh/jabet/issues/67)) ([773fade](https://github.com/warmuuh/jabet/commit/773fadebe9b80b25a6c86c1af24b906f674eac13))
* make JabetRun handles stateless so they work for unloaded and moved runs ([#58](https://github.com/warmuuh/jabet/issues/58)) ([9889531](https://github.com/warmuuh/jabet/commit/98895319b86615417dc2fde0d0518d8d2f8032ee))
* report Micrometer metrics and runtime health ([#40](https://github.com/warmuuh/jabet/issues/40)) ([37e1fe6](https://github.com/warmuuh/jabet/commit/37e1fe6ffb8a367d6b7a521731fe33a2e9919091)), closes [#37](https://github.com/warmuuh/jabet/issues/37)
* route human interactions through a per-run conversation ([#47](https://github.com/warmuuh/jabet/issues/47)) ([d55b5bb](https://github.com/warmuuh/jabet/commit/d55b5bbdd5ca69b440c8306a235fdde514753e9e)), closes [#5](https://github.com/warmuuh/jabet/issues/5)
* separate retention for run history and task results ([#61](https://github.com/warmuuh/jabet/issues/61)) ([7d4d927](https://github.com/warmuuh/jabet/commit/7d4d9278a6468cb642f8666c509938c9f70b2f02)), closes [#53](https://github.com/warmuuh/jabet/issues/53)
* unload waiting runs and park them in the store ([#52](https://github.com/warmuuh/jabet/issues/52)) ([67693fd](https://github.com/warmuuh/jabet/commit/67693fd3c3e1fe188f86b929d4e1388b153fa3ae)), closes [#15](https://github.com/warmuuh/jabet/issues/15)


### Bug Fixes

* fail awaitResult right away once the runtime is closed ([#60](https://github.com/warmuuh/jabet/issues/60)) ([5ad3517](https://github.com/warmuuh/jabet/commit/5ad35175448d56f0759518f35cfea96230f19588)), closes [#59](https://github.com/warmuuh/jabet/issues/59)
* wake up runs when a cooldown expires ([#42](https://github.com/warmuuh/jabet/issues/42)) ([7f4ffaf](https://github.com/warmuuh/jabet/commit/7f4ffaf2f27a0bc8729e328ed6739ba23b69ca89))

## [0.1.1](https://github.com/warmuuh/jabet/compare/v0.1.0...v0.1.1) (2026-12-03)


### Bug Fixes

* declare a project name in every module pom ([f680a9d](https://github.com/warmuuh/jabet/commit/f680a9d49406de0b8c985ba396b615586495b198))

## 0.1.0 (2026-12-03)


### Features

* add async actions, parallel and timeout ([593516c](https://github.com/warmuuh/jabet/commit/593516cec7b805becf9e0c395d371cbc456f8cce))
* add book writer example ported from Embabel ([9b7971d](https://github.com/warmuuh/jabet/commit/9b7971d102018a54109f0605c0ad66867f4e03b4))
* add condition, selector and blackboard-aware actions ([6d9c4af](https://github.com/warmuuh/jabet/commit/6d9c4afe761b9fadc12edf0f24f380dec6a4b421))
* add declarative state machine module jabet-fsm ([#33](https://github.com/warmuuh/jabet/issues/33)) ([5dac19f](https://github.com/warmuuh/jabet/commit/5dac19f1178bf58e0f0b7256e37ac9d40ca2450c)), closes [#29](https://github.com/warmuuh/jabet/issues/29)
* add decorators inverter, force, once, retry and repeat ([5b1a08f](https://github.com/warmuuh/jabet/commit/5b1a08f4ff6f96c20e7a023d1065b1ce698b69fc))
* add event-driven runtime and cooldown decorator ([1c7ab04](https://github.com/warmuuh/jabet/commit/1c7ab04672ce0a92097d4c2952b309625913dacc))
* add incident investigation agent as end-to-end example ([ec73ca6](https://github.com/warmuuh/jabet/commit/ec73ca62aa57edcba1a9e07697b4c14f08eeedce))
* add jabet-agentic module with LLM and human-in-the-loop fragments ([c876d4a](https://github.com/warmuuh/jabet/commit/c876d4a0045bae830c5b8cc6d5e3ca513f0916b2))
* add jabet-jackson module with JSON codec ([8b738a1](https://github.com/warmuuh/jabet/commit/8b738a1c95cf261b7f25a5b0018bd2bec1291ddb))
* add jabet-postgres module with run store and distributed executor ([9ed1441](https://github.com/warmuuh/jabet/commit/9ed144157608ea862c48a042635e31e7b00ec0de))
* add LLM selector and tool-calling agent fragments ([1f9b38a](https://github.com/warmuuh/jabet/commit/1f9b38abe5e7713308374f604e1bd1f23e8360bc))
* add node labels and a choose composite ([8b91b13](https://github.com/warmuuh/jabet/commit/8b91b13a9d6d647ff62cc3618444626d6b0b26d0))
* add non-blocking pollEvent for event-driven guards ([4aa3848](https://github.com/warmuuh/jabet/commit/4aa384867d4fc747d636a3e385ad1f091a40f4f7))
* add onFailure to handle failures with their context ([2169b38](https://github.com/warmuuh/jabet/commit/2169b388a5088a382b6b850872bf2e854e819466)), closes [#28](https://github.com/warmuuh/jabet/issues/28)
* add reactive sequence and selector for preemption ([a0dd071](https://github.com/warmuuh/jabet/commit/a0dd071afb2104f132be8431657287f4a0553ff6))
* add repeatWhile and sequential forEach ([7959d59](https://github.com/warmuuh/jabet/commit/7959d592b6cd1688f002968e9e0155974c58236a))
* add runnable incident demo and tree rendering ([cd0d2c8](https://github.com/warmuuh/jabet/commit/cd0d2c805586818ac54d347668f27d12ff7206d2))
* add Spring Boot starter ([#21](https://github.com/warmuuh/jabet/issues/21)) ([a361e41](https://github.com/warmuuh/jabet/commit/a361e417589defd0cdf3e29ad6516cbe3ea3e655)), closes [#20](https://github.com/warmuuh/jabet/issues/20)
* allow checked exceptions in async work ([fd63b6e](https://github.com/warmuuh/jabet/commit/fd63b6e20c4b932f398ea9e7e134e1dcea2154a5))
* await the result of a run from any pod ([8b0a6bb](https://github.com/warmuuh/jabet/commit/8b0a6bb1b620f497613475ff8107f74c62702364)), closes [#19](https://github.com/warmuuh/jabet/issues/19)
* delete finished runs and tasks after a retention ([3fb23c4](https://github.com/warmuuh/jabet/commit/3fb23c4bef8fa9d8c176ea5e814584b1f575ee7e)), closes [#2](https://github.com/warmuuh/jabet/issues/2)
* deliver external events to runs across pods ([8fc221b](https://github.com/warmuuh/jabet/commit/8fc221b38af4803ee5d677947fed894946b207a2))
* expire events nobody consumes ([cafbb76](https://github.com/warmuuh/jabet/commit/cafbb76739928e62ba117923883f2cdd71fd2f97)), closes [#9](https://github.com/warmuuh/jabet/issues/9)
* give up Postgres tasks after maxAttempts expired claims ([5ee3486](https://github.com/warmuuh/jabet/commit/5ee348631241685282623ff6f0f50c071112067c)), closes [#27](https://github.com/warmuuh/jabet/issues/27)
* keep the cause and kind of failures instead of swallowing them ([15edc58](https://github.com/warmuuh/jabet/commit/15edc580ac347df53c412924e4395c7665454b94))
* keep types of generic values in JSON codec ([c46f35b](https://github.com/warmuuh/jabet/commit/c46f35b5fb187b3c72902a650ec5ae2031c15b4b)), closes [#8](https://github.com/warmuuh/jabet/issues/8)
* let pollEvent take only matching events ([53a0bff](https://github.com/warmuuh/jabet/commit/53a0bff9c9e7d50df2df7725b70eb44be39f6b26)), closes [#14](https://github.com/warmuuh/jabet/issues/14)
* match runs and tasks to trees by structure fingerprint ([1c70f2b](https://github.com/warmuuh/jabet/commit/1c70f2b432b38176c3fc8aa49d8ab51b68930fd6))
* measure run leases with the store's time ([a5e5f41](https://github.com/warmuuh/jabet/commit/a5e5f41c6b89d1992ddb272b8a7f1d08ce3d4047)), closes [#18](https://github.com/warmuuh/jabet/issues/18)
* persist runs with leases and describe tasks by data ([fef8f2a](https://github.com/warmuuh/jabet/commit/fef8f2a8599fac375e75e19edbbd71c3da51edfe))
* register tree versions side by side ([1f66cb4](https://github.com/warmuuh/jabet/commit/1f66cb4b04845d4b7309a62dccb3f5e16af25086)), closes [#6](https://github.com/warmuuh/jabet/issues/6)
* reject blackboards whose fields can't be restored ([5b59522](https://github.com/warmuuh/jabet/commit/5b59522369056e05743d45596b62fa6f0beeff80)), closes [#11](https://github.com/warmuuh/jabet/issues/11)
* retry with backoff and a retryOn predicate ([6f94fd5](https://github.com/warmuuh/jabet/commit/6f94fd58b6ddc8b747f4451d74d0fb6b8c4e5169)), closes [#25](https://github.com/warmuuh/jabet/issues/25)
* run the incident demo against Claude ([8b9ea72](https://github.com/warmuuh/jabet/commit/8b9ea72e002fe53290d596b619c05bd434c9f0e1)), closes [#12](https://github.com/warmuuh/jabet/issues/12)
* take over released runs right away ([f3f5a16](https://github.com/warmuuh/jabet/commit/f3f5a169fec15d2bbd2dcf5e3628a162c785e050)), closes [#17](https://github.com/warmuuh/jabet/issues/17)
* track llm token usage and add Llm.budget ([59d296b](https://github.com/warmuuh/jabet/commit/59d296b565e93c1e145df5963f9e29931adecb42)), closes [#1](https://github.com/warmuuh/jabet/issues/1)


### Bug Fixes

* cancel tasks of ticks that were lost before their save ([263f6b8](https://github.com/warmuuh/jabet/commit/263f6b8f6813e100600265f2857448bd767a9e86)), closes [#16](https://github.com/warmuuh/jabet/issues/16)
* keep outcomes of finished runs for awaitResult without persistence ([#35](https://github.com/warmuuh/jabet/issues/35)) ([77021bb](https://github.com/warmuuh/jabet/commit/77021bb31d4fac5729937873f8a2bb4d185932f4))
* match human answers by request id instead of question name ([4568c2f](https://github.com/warmuuh/jabet/commit/4568c2f78b8829e8bf5ca84344e2352580f52893)), closes [#13](https://github.com/warmuuh/jabet/issues/13)
* retry saves while the run store is briefly unavailable ([a589022](https://github.com/warmuuh/jabet/commit/a5890221264cc07ae9773f21bb6c79fd3b6de17e)), closes [#26](https://github.com/warmuuh/jabet/issues/26)
